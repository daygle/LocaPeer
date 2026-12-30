package com.locapeer.support

import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResponseListener
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryProductDetailsResult
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** [TipJar] against a scripted Play: every answer comes back at once, on the calling thread. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class TipJarTest {

    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("tips-test", Context.MODE_PRIVATE)
    private val clients = mutableListOf<BillingClient>()
    private lateinit var listener: PurchasesUpdatedListener

    private var setupCode = BillingResponseCode.OK
    private var launchCode = BillingResponseCode.OK
    private var consumeCode = BillingResponseCode.OK
    private var queryCode = BillingResponseCode.OK
    private var held = listOf<Purchase>()
    private var offered = listOf(
        product("tip_large", "$10.00", 10_000_000),
        product("tip_small", "$2.00", 2_000_000),
    )
    private val consumed = mutableListOf<String>()

    private val jar = TipJar(prefs, CoroutineScope(Dispatchers.Unconfined)) { purchasesListener ->
        listener = purchasesListener
        fakeClient().also { clients += it }
    }

    private val outstanding get() = prefs.getBoolean("outstanding", false)

    @Test fun `Play is not contacted when nothing is outstanding`() {
        jar.onAppForeground()
        assertTrue(clients.isEmpty())
    }

    @Test fun `opening offers the tips cheapest first`() {
        jar.open()
        assertEquals(
            TipState(tips = listOf(Tip("tip_small", "$2.00"), Tip("tip_large", "$10.00"))),
            jar.state.value,
        )
        verify(clients.single(), never()).endConnection()
    }

    @Test fun `closing disconnects from Play`() {
        jar.open()
        jar.close()
        verify(clients.single()).endConnection()
        assertEquals(TipState(), jar.state.value)
    }

    @Test fun `unreachable Play shows no tips and trying again reconnects`() {
        setupCode = BillingResponseCode.BILLING_UNAVAILABLE
        jar.open()
        assertEquals(TipState(), jar.state.value)
        setupCode = BillingResponseCode.OK
        jar.open()
        assertEquals(2, clients.size)
        assertEquals(2, jar.state.value.tips.size)
    }

    @Test fun `a paid tip is consumed and thanked`() {
        openAndGive()
        assertTrue("must be remembered before the payment sheet opens", outstanding)
        listener.onPurchasesUpdated(result(BillingResponseCode.OK), listOf(purchase("t1")))
        assertEquals(listOf("t1"), consumed)
        assertEquals(TipNotice.THANKS, jar.state.value.notice)
        assertFalse(outstanding)
    }

    @Test fun `a pending tip is not consumed until it is paid`() {
        openAndGive()
        val pending = purchase("t1", Purchase.PurchaseState.PENDING)
        listener.onPurchasesUpdated(result(BillingResponseCode.OK), listOf(pending))
        assertEquals(TipNotice.PENDING, jar.state.value.notice)
        jar.close()
        assertTrue(consumed.isEmpty())
        assertTrue(outstanding)

        held = listOf(purchase("t1"))
        jar.onAppForeground()
        assertEquals(listOf("t1"), consumed)
        assertFalse(outstanding)
        // Connected just for this, so disconnected again.
        verify(clients.last()).endConnection()
    }

    @Test fun `a tip that could not be consumed is retried`() {
        openAndGive()
        consumeCode = BillingResponseCode.NETWORK_ERROR
        listener.onPurchasesUpdated(result(BillingResponseCode.OK), listOf(purchase("t1")))
        assertEquals(TipNotice.THANKS, jar.state.value.notice)
        assertTrue(outstanding)
        consumeCode = BillingResponseCode.OK
        held = listOf(purchase("t1"))
        jar.onAppForeground()
        assertFalse(outstanding)
    }

    @Test fun `cancelling says nothing and leaves nothing outstanding`() {
        openAndGive()
        listener.onPurchasesUpdated(result(BillingResponseCode.USER_CANCELED), null)
        assertNull(jar.state.value.notice)
        assertFalse(outstanding)
    }

    @Test fun `a failed payment is reported`() {
        launchCode = BillingResponseCode.ERROR
        openAndGive()
        assertEquals(TipNotice.FAILED, jar.state.value.notice)
        assertFalse(outstanding)
    }

    @Test fun `a failed payment keeps an earlier tip outstanding`() {
        held = listOf(purchase("t1", Purchase.PurchaseState.PENDING))
        launchCode = BillingResponseCode.ERROR
        openAndGive()
        assertTrue(outstanding)
    }

    @Test fun `an earlier tip Play still holds stays outstanding until it can be read`() {
        launchCode = BillingResponseCode.ITEM_ALREADY_OWNED
        queryCode = BillingResponseCode.NETWORK_ERROR
        openAndGive()
        assertTrue(outstanding)
    }

    @Test fun `an unanswered purchase query keeps the tip outstanding`() {
        prefs.edit().putBoolean("outstanding", true).commit()
        queryCode = BillingResponseCode.NETWORK_ERROR
        jar.onAppForeground()
        assertTrue(outstanding)
    }

    @Test fun `other products are left alone`() {
        held = listOf(purchase("x", product = "something_else"))
        jar.open()
        assertTrue(consumed.isEmpty())
        assertNull(jar.state.value.notice)
    }

    private fun openAndGive() {
        jar.open()
        jar.give(mock(Activity::class.java), jar.state.value.tips.first())
        verify(clients.single(), times(1)).launchBillingFlow(any(), any())
    }

    private fun result(code: Int): BillingResult =
        BillingResult.newBuilder().setResponseCode(code).build()

    private fun purchase(
        token: String,
        state: Int = Purchase.PurchaseState.PURCHASED,
        product: String = "tip_small",
    ): Purchase = mock(Purchase::class.java).also {
        `when`(it.purchaseToken).thenReturn(token)
        `when`(it.purchaseState).thenReturn(state)
        `when`(it.productsList).thenReturn(listOf(Purchase.Product(product, 1)))
    }

    private fun product(id: String, price: String, micros: Long): ProductDetails {
        val offer = mock(ProductDetails.OneTimePurchaseOfferDetails::class.java)
        `when`(offer.formattedPrice).thenReturn(price)
        `when`(offer.priceAmountMicros).thenReturn(micros)
        `when`(offer.offerToken).thenReturn("offer-$id")
        return mock(ProductDetails::class.java).also {
            `when`(it.packageName).thenReturn("com.locapeer")
            `when`(it.productId).thenReturn(id)
            `when`(it.productType).thenReturn(BillingClient.ProductType.INAPP)
            `when`(it.oneTimePurchaseOfferDetails).thenReturn(offer)
        }
    }

    private fun fakeClient(): BillingClient = mock(BillingClient::class.java).also { client ->
        doAnswer {
            it.getArgument<BillingClientStateListener>(0).onBillingSetupFinished(result(setupCode))
        }.`when`(client).startConnection(any())
        doAnswer {
            it.getArgument<ProductDetailsResponseListener>(1).onProductDetailsResponse(
                result(BillingResponseCode.OK),
                QueryProductDetailsResult.create(offered, emptyList()),
            )
        }.`when`(client).queryProductDetailsAsync(
            any(QueryProductDetailsParams::class.java), any(ProductDetailsResponseListener::class.java)
        )
        doAnswer {
            it.getArgument<PurchasesResponseListener>(1)
                .onQueryPurchasesResponse(result(queryCode), held)
        }.`when`(client).queryPurchasesAsync(
            any(QueryPurchasesParams::class.java), any(PurchasesResponseListener::class.java)
        )
        doAnswer {
            val token = it.getArgument<ConsumeParams>(0).purchaseToken
            if (consumeCode == BillingResponseCode.OK) consumed += token
            it.getArgument<ConsumeResponseListener>(1).onConsumeResponse(result(consumeCode), token)
        }.`when`(client).consumeAsync(any(), any())
        `when`(client.launchBillingFlow(any(), any())).thenAnswer { result(launchCode) }
    }
}
