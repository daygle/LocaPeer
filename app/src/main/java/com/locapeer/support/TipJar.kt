package com.locapeer.support

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.locapeer.util.backgroundScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TipJar"
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val KEY_OUTSTANDING = "outstanding"

/** The one-time products set up in Play Console. Prices and currencies come from there. */
internal val TIP_PRODUCT_IDS = listOf("tip_small", "tip_medium", "tip_large")

/** A tip as offered to this user: [price] is Play's own text, in the user's currency. */
data class Tip(val productId: String, val price: String)

enum class TipNotice { THANKS, PENDING, FAILED }

data class TipState(
    val loading: Boolean = false,
    /** Empty when not [loading] means Play has no tips to offer right now. */
    val tips: List<Tip> = emptyList(),
    val notice: TipNotice? = null,
)

/**
 * Optional tips through Google Play billing. A tip unlocks nothing: it is consumed as soon as it
 * is paid, which also lets the same tip be given again.
 *
 * Google Play is contacted only while the Support screen is open, or while a tip from this device
 * is still to be finished, so the app makes no billing connection for anyone who never tips. The
 * second case matters because Play refunds a purchase the app hasn't consumed within three days:
 * a slow payment can complete long after the screen was closed. See [onAppForeground].
 *
 * Everything runs on the main thread, one step at a time under [mutex].
 */
@Singleton
class TipJar internal constructor(
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val newClient: (PurchasesUpdatedListener) -> BillingClient,
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        prefs = context.getSharedPreferences("tips", Context.MODE_PRIVATE),
        scope = backgroundScope(TAG, Dispatchers.Main.immediate),
        newClient = { listener ->
            BillingClient.newBuilder(context)
                .setListener(listener)
                .enablePendingPurchases(
                    PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
                )
                .enableAutoServiceReconnection()
                .build()
        },
    )

    private val _state = MutableStateFlow(TipState())
    val state: StateFlow<TipState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var client: BillingClient? = null
    private var screenOpen = false
    private var products: Map<String, ProductDetails> = emptyMap()

    /** True from the moment a payment is started until Play shows nothing left to finish. */
    private var outstanding: Boolean
        get() = prefs.getBoolean(KEY_OUTSTANDING, false)
        set(value) = prefs.edit { putBoolean(KEY_OUTSTANDING, value) }

    /** The Support screen opened, or the user asked to try again. */
    fun open() {
        screenOpen = true
        _state.update { it.copy(loading = true) }
        scope.launch {
            mutex.withLock {
                val billing = connect()
                products = if (billing == null) emptyMap() else {
                    settle(billing)
                    loadProducts(billing)
                }
                val tips = products.values
                    .mapNotNull { details -> details.buyOffer()?.let { details.productId to it } }
                    .sortedBy { (_, offer) -> offer.priceAmountMicros }
                    .map { (id, offer) -> Tip(id, offer.formattedPrice) }
                _state.update { it.copy(loading = false, tips = tips) }
                // A client that couldn't deliver is dropped, so trying again starts afresh.
                if (tips.isEmpty()) release()
                releaseIfUnused()
            }
        }
    }

    /** The Support screen closed. */
    fun close() {
        screenOpen = false
        _state.value = TipState()
        scope.launch { mutex.withLock { releaseIfUnused() } }
    }

    /** Finishes a tip whose payment completed, or whose consumption failed, while away. */
    fun onAppForeground() {
        if (!outstanding) return
        scope.launch {
            mutex.withLock {
                connect()?.let { settle(it) }
                releaseIfUnused()
            }
        }
    }

    /** Opens Play's payment sheet for [tip]. */
    fun give(activity: Activity, tip: Tip) {
        val billing = client
        val details = products[tip.productId]
        val offer = details?.buyOffer()
        if (billing == null || offer == null) {
            _state.update { it.copy(notice = TipNotice.FAILED) }
            return
        }
        val product = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .apply { offer.offerToken?.let(::setOfferToken) }
            .build()
        _state.update { it.copy(notice = null) }
        val wasOutstanding = outstanding
        // Before the sheet opens, so a payment made just before the process dies is still finished.
        outstanding = true
        val result = billing.launchBillingFlow(
            activity,
            BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(product)).build(),
        )
        // Any later outcome arrives in onPurchasesUpdated.
        if (result.responseCode == BillingResponseCode.OK) return
        // The sheet never opened, so there is no payment to look for unless Play says there is one.
        if (result.responseCode != BillingResponseCode.ITEM_ALREADY_OWNED) outstanding = wasOutstanding
        onPurchasesUpdated(result, null)
    }

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
        scope.launch {
            mutex.withLock {
                when (result.responseCode) {
                    BillingResponseCode.OK -> {
                        outstanding = true
                        connect()?.let { finish(it, purchases.orEmpty()) }
                    }
                    // An earlier tip was paid but never consumed: finish it now.
                    BillingResponseCode.ITEM_ALREADY_OWNED,
                    BillingResponseCode.USER_CANCELED -> connect()?.let { settle(it) }
                    else -> {
                        Log.w(TAG, "Tip failed: ${result.responseCode} ${result.debugMessage}")
                        _state.update { it.copy(notice = TipNotice.FAILED) }
                    }
                }
                releaseIfUnused()
            }
        }
    }

    /** Asks Play for the tips it still holds for this user and finishes them. */
    private suspend fun settle(billing: BillingClient) {
        val result = billing.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(ProductType.INAPP).build()
        )
        // Unknown isn't "nothing left": keep the flag and look again next time.
        if (result.billingResult.responseCode != BillingResponseCode.OK) return
        finish(billing, result.purchasesList)
    }

    /** Consumes the paid ones among [purchases] and updates what the screen says about them. */
    private suspend fun finish(billing: BillingClient, purchases: List<Purchase>) {
        val tips = purchases.filter { purchase ->
            purchase.productsList.any { it.productId in TIP_PRODUCT_IDS }
        }
        val (paid, unpaid) = tips.partition { it.purchaseState == Purchase.PurchaseState.PURCHASED }
        val consumed = paid.count { purchase ->
            val result = billing.consumePurchase(
                ConsumeParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
            ).billingResult
            // ITEM_NOT_OWNED: it was already consumed.
            val done = result.responseCode == BillingResponseCode.OK ||
                result.responseCode == BillingResponseCode.ITEM_NOT_OWNED
            if (!done) Log.w(TAG, "Couldn't consume a tip, will retry: ${result.responseCode}")
            done
        }
        outstanding = unpaid.isNotEmpty() || consumed < paid.size
        _state.update { current ->
            current.copy(
                notice = when {
                    // Paid is paid, even if consuming it has to be retried.
                    paid.isNotEmpty() -> TipNotice.THANKS
                    unpaid.isNotEmpty() -> TipNotice.PENDING
                    current.notice == TipNotice.PENDING -> null
                    else -> current.notice
                }
            )
        }
    }

    private suspend fun loadProducts(billing: BillingClient): Map<String, ProductDetails> {
        val result = billing.queryProductDetails(
            QueryProductDetailsParams.newBuilder()
                .setProductList(
                    TIP_PRODUCT_IDS.map {
                        QueryProductDetailsParams.Product.newBuilder()
                            .setProductId(it)
                            .setProductType(ProductType.INAPP)
                            .build()
                    }
                )
                .build()
        )
        if (result.billingResult.responseCode != BillingResponseCode.OK) {
            Log.w(TAG, "Couldn't load tips: ${result.billingResult.responseCode}")
        }
        return result.productDetailsList.orEmpty().associateBy { it.productId }
    }

    /** The connected client, connecting first if needed, or null when Play can't be reached. */
    private suspend fun connect(): BillingClient? {
        client?.let { return it }
        val fresh = newClient(::onPurchasesUpdated)
        val setup = CompletableDeferred<Int>()
        fresh.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                setup.complete(result.responseCode)
            }

            // The client reconnects by itself (enableAutoServiceReconnection).
            override fun onBillingServiceDisconnected() = Unit
        })
        val code = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { setup.await() }
        if (code != BillingResponseCode.OK) {
            Log.w(TAG, "Google Play billing unavailable: $code")
            fresh.endConnection()
            return null
        }
        client = fresh
        return fresh
    }

    private fun releaseIfUnused() {
        if (!screenOpen) release()
    }

    private fun release() {
        client?.endConnection()
        client = null
        products = emptyMap()
    }
}

/** The plain "buy" offer, whether or not it is marked backwards compatible in Play Console. */
private fun ProductDetails.buyOffer(): ProductDetails.OneTimePurchaseOfferDetails? =
    oneTimePurchaseOfferDetails
        ?: oneTimePurchaseOfferDetailsList?.firstOrNull {
            it.rentalDetails == null && it.preorderDetails == null
        }
