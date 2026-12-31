package com.locapeer

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.locapeer.beacon.HeartbeatService
import com.locapeer.crypto.KeyManager
import com.locapeer.data.DatabaseEncryption
import com.locapeer.geofence.NOTIF_ID_GEOFENCE
import com.locapeer.invite.EXTRA_SENDER_PUBKEY
import com.locapeer.invite.MAX_INVITE_LINK_DATA_CHARS
import com.locapeer.messaging.AttachmentDrafts
import com.locapeer.messaging.sharedDraftOf
import com.locapeer.onboarding.OnboardingScreen
import com.locapeer.onboarding.OnboardingViewModel
import com.locapeer.onboarding.PermissionManager
import com.locapeer.proximity.NOTIF_ID_PROXIMITY
import com.locapeer.settings.AppLockManager
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.ThemeMode
import com.locapeer.subscriber.NOTIF_ID_SUPERVISED_REGISTER
import com.locapeer.subscriber.NOTIF_ID_TRACK_REQUEST
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.ui.LocaPeerNavHost
import com.locapeer.ui.components.AppLockScreen
import com.locapeer.ui.theme.LocaPeerTheme
import com.locapeer.util.AppLocale
import com.locapeer.util.NotificationCancelToken
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

/**
 * Extras for intents launched from notification action buttons. Android never
 * auto-cancels a notification when an action is tapped (setAutoCancel only covers
 * body taps), so intents that open the app carry the tag/id of the notification
 * they came from and MainActivity dismisses it on arrival.
 */
const val EXTRA_CANCEL_NOTIF_TAG = "cancelNotifTag"
const val EXTRA_CANCEL_NOTIF_ID = "cancelNotifId"
/** Proof that the cancel request came from our own notification; see [NotificationCancelToken]. */
const val EXTRA_CANCEL_NOTIF_TOKEN = "cancelNotifToken"

/**
 * Debug-only opt-out of [WindowManager.LayoutParams.FLAG_SECURE] for a single launch, so the
 * store-screenshot harness can capture the real map screens with `adb exec-out screencap`.
 * Release builds ignore it (see [MainActivity.onCreate]); debug builds need it because
 * MapLibre's native renderer cannot be rasterised by the JVM screenshot tests.
 *
 *     adb shell am start -n com.locapeer/.MainActivity --ez allowScreenshots true
 */
const val EXTRA_ALLOW_SCREENSHOTS = "allowScreenshots"

/**
 * The notification ids an intent may ask MainActivity to dismiss. MainActivity is exported,
 * so any installed app can send the cancel extras. The request must also carry the install's
 * [NotificationCancelToken], which only our own notification actions hold;
 * this list is a second guard that keeps other ids (such as a live SOS alert) out of reach
 * even if the token ever leaked.
 */
private val CANCELLABLE_NOTIF_IDS = setOf(
    NOTIF_ID_TRACK_REQUEST,
    NOTIF_ID_SUPERVISED_REGISTER,
    NOTIF_ID_GEOFENCE,
    NOTIF_ID_PROXIMITY,
)

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var prefs: AppPreferences
    @Inject lateinit var keyManager: KeyManager
    @Inject lateinit var approvalManager: SupervisionApprovalManager
    @Inject lateinit var appLockManager: AppLockManager
    @Inject lateinit var attachmentDrafts: AttachmentDrafts

    private val pendingNavTarget = mutableStateOf<NavTarget?>(null)

    /** Reads what another app shared; a newer share replaces it. */
    private var shareJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (com.locapeer.settings.IdentityErase.pending(this)) {
            startActivity(Intent(this, com.locapeer.settings.EraseRecoveryActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            ))
            android.os.Process.killProcess(android.os.Process.myPid())
            return
        }
        super.onCreate(savedInstanceState)
        // Adopt a language AppCompat stored for an install that picked one before AppLocale
        // existed: below API 33 AppCompat keeps it in its own store, which is restored by
        // the time an Activity is created.
        AppLocale.adoptStoredAppLocale(this)
        // Screenshot protection stays on everywhere except an explicitly-marked debug launch:
        // the emulator screenshot route needs it off to read the MapLibre-rendered screens.
        val allowScreenshots = BuildConfig.DEBUG &&
            intent.getBooleanExtra(EXTRA_ALLOW_SCREENSHOTS, false)
        if (!allowScreenshots) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        handleIntent(intent)
        enableEdgeToEdge()

        setContent {
            // Theme preferences flow into LocaPeerTheme as plain parameters rather than
            // via AppCompatDelegate so the in-app language switch (AppCompatDelegate.setApplicationLocales)
            // and the dark-mode toggle stay orthogonal: AppCompatDelegate's night-mode call
            // would re-configure resources globally and trigger Activity recreation.
            val settings by prefs.settings.collectAsStateWithLifecycle(initialValue = null)
            val themeMode = settings?.themeMode
                ?.let { runCatching { ThemeMode.valueOf(it) }.getOrDefault(ThemeMode.SYSTEM) }
                ?: ThemeMode.SYSTEM
            val darkTheme = when (themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val useDynamicColor = settings?.useDynamicColor ?: true

            LocaPeerTheme(darkTheme = darkTheme, dynamicColor = useDynamicColor) {
                // App lock: lifted into a single if/else above the existing content so
                // the lock renders OVER everything (including during onboarding and
                // supervised-mode remote approval). The state is observed here so a
                // successful BiometricPrompt unlocks the rest of the tree instantly.
                //
                // `null` = lock preference not yet read from disk on cold start; show a
                // neutral loading placeholder so the user never sees a flash of unlocked
                // content before the lock screen appears.
                val unlocked by appLockManager.unlocked.collectAsState()
                when (unlocked) {
                    null -> { /* loading placeholder - blank frame while DataStore warms */
                        return@LocaPeerTheme
                    }
                    false -> {
                        AppLockScreen(
                            keyManager = keyManager,
                            onUnlocked = { appLockManager.setUnlocked(unlocked = true) }
                        )
                        return@LocaPeerTheme
                    }
                    true -> { /* fall through to app content */ }
                }

                val onboardingComplete by remember(prefs) {
                    prefs.settings.filterNot { it.unreadable }.map { it.onboardingComplete }
                }.collectAsStateWithLifecycle(initialValue = null)

                val navTarget by pendingNavTarget
                val pendingApproval by approvalManager.pending.collectAsState()

                // Capture-by-val doesn't smart-cast a `by`-delegated StateFlow read, so we
                // route the deviceName through a safe call directly into stringResource.
                pendingApproval?.let { req ->
                    val approvalTitle = when (req.type) {
                        SupervisionApprovalManager.RequestType.DISABLE ->
                            R.string.supervision_disable_request_title
                        SupervisionApprovalManager.RequestType.CONTACT_ADD ->
                            R.string.contact_add_request_title
                        else -> R.string.supervision_request_title
                    }
                    val approvalMessage = when (req.type) {
                        SupervisionApprovalManager.RequestType.DISABLE ->
                            R.string.supervision_disable_request_message
                        SupervisionApprovalManager.RequestType.CONTACT_ADD ->
                            R.string.contact_add_request_message
                        else -> R.string.supervision_request_message
                    }
                    AlertDialog(
                        onDismissRequest = { approvalManager.respond(req, approved = false) },
                        title = { Text(stringResource(approvalTitle)) },
                        text = {
                            Text(stringResource(approvalMessage, req.deviceName))
                        },
                        confirmButton = {
                            Button(onClick = { approvalManager.respond(req, approved = true) }) {
                                Text(stringResource(R.string.common_approve))
                            }
                        },
                        dismissButton = {
                            OutlinedButton(onClick = { approvalManager.respond(req, approved = false) }) {
                                Text(stringResource(R.string.common_deny))
                            }
                        },
                    )
                }

                // The one-time database encryption failed and the database is open unencrypted
                // for this launch (it is retried on the next one). Say so once per launch.
                val dbUnencrypted by DatabaseEncryption.unencryptedFallback.collectAsState()
                var dbWarningDismissed by rememberSaveable { mutableStateOf(false) }
                if (dbUnencrypted && !dbWarningDismissed) {
                    AlertDialog(
                        onDismissRequest = { dbWarningDismissed = true },
                        title = { Text(stringResource(R.string.db_unencrypted_title)) },
                        text = { Text(stringResource(R.string.db_unencrypted_message)) },
                        confirmButton = {
                            Button(onClick = { dbWarningDismissed = true }) {
                                Text(stringResource(R.string.common_done))
                            }
                        },
                    )
                }

                Crossfade(
                    targetState = onboardingComplete,
                    animationSpec = tween(durationMillis = 400),
                    label = "root_crossfade"
                ) { state ->
                    when (state) {
                        null -> Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                        false -> OnboardingScreen(
                            vm = hiltViewModel<OnboardingViewModel>(),
                            onComplete = {}
                        )
                        true -> {
                            // Start HeartbeatService when the app is opened, or shown again after the
                            // service stopped, if enabled and permitted.
                            LaunchedEffect(Unit) {
                                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                                    delay(1000.milliseconds) // Stagger service start to reduce CPU spike
                                    startHeartbeatServiceIfWanted()
                                }
                            }
                            LocaPeerNavHost(
                                initialNavTarget = navTarget,
                                onNavTargetConsumed = { pendingNavTarget.value = null },
                                prefs = prefs
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun startHeartbeatServiceIfWanted() {
        if (HeartbeatService.isRunning) return
        val settings = prefs.settings.first()
        // An active SOS needs the service even with sharing switched off.
        if (!settings.heartbeatEnabled && !settings.sosActive) return
        if (!PermissionManager.hasLocationPermission(this)) return
        // Android 12+ refuses a foreground-service start once the app has gone to the
        // background (possible within the delay before this).
        try {
            startForegroundService(Intent(this, HeartbeatService::class.java))
        } catch (e: IllegalStateException) {
            Log.w("MainActivity", "Could not start the heartbeat service", e)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(EXTRA_CANCEL_NOTIF_TAG)?.let { tag ->
            val id = intent.getIntExtra(EXTRA_CANCEL_NOTIF_ID, -1)
            val token = intent.getStringExtra(EXTRA_CANCEL_NOTIF_TOKEN)
            if (id in CANCELLABLE_NOTIF_IDS &&
                com.locapeer.util.NotificationCancelToken.matches(this, token)
            ) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.cancel(tag, id)
            }
            intent.removeExtra(EXTRA_CANCEL_NOTIF_TAG)
            intent.removeExtra(EXTRA_CANCEL_NOTIF_TOKEN)
        }
        val action = intent?.action
        val data = intent?.data
        if (action == Intent.ACTION_VIEW && data != null &&
            data.isHierarchical && data.scheme == "locapeer" && data.host == "invite"
        ) {
            data.getQueryParameter("data")?.let { inviteData ->
                // Cap here, not only in the scan screen: the value becomes a navigation route
                // (Navigation encodes it into the route string) before that screen runs, so an
                // oversized link would already be copied. An empty value shows the same
                // "invalid link" message without holding the payload.
                val accepted = inviteData.length <= MAX_INVITE_LINK_DATA_CHARS
                if (!accepted) Log.w("MainActivity", "Ignoring an oversized invite link")
                pendingNavTarget.value = NavTarget("scan", if (accepted) inviteData else "")
            }
            // Clear the deep-link so it isn't replayed on process-death recreation
            setIntent(Intent(intent).apply { this.data = null; this.action = null })
            return
        }

        if (intent != null && (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE)) {
            // Reopening the app from Recents repeats the old intent; that isn't a new share.
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
                setIntent(Intent(this, MainActivity::class.java))
                return
            }
            // Kept until the share is read, so that turning the phone meanwhile doesn't lose it.
            setIntent(intent)
            shareJob?.cancel()
            shareJob = lifecycleScope.launch {
                val draft = withContext(Dispatchers.IO) {
                    sharedDraftOf(intent, packageName) { uri ->
                        // Asks the sharing app, which can be slow or fail in any way it likes.
                        runCatching { contentResolver.getType(uri) }.getOrNull()
                    }
                }
                if (draft != null) {
                    attachmentDrafts.receiveShared(draft)
                    pendingNavTarget.value = NavTarget("share-to", null)
                }
                setIntent(Intent(this@MainActivity, MainActivity::class.java))
            }
            return
        }

        val navigateTo = intent?.getStringExtra("navigateTo") ?: return
        if (navigateTo == "share-request") {
            // Only the sender's key is taken from the intent: the review screen loads the stored
            // request (name, relay, requested role) by that key, so nothing else here is trusted.
            val pubkey = intent.idExtra(EXTRA_SENDER_PUBKEY) ?: return
            pendingNavTarget.value = NavTarget("share-request", pubkey)
        } else if (navigateTo == "groupchat") {
            // Circle-message notification: peerId carries the circle id so Navigation deep-links
            // into the group chat (groupchat/{circleId}) rather than any 1:1 conversation.
            val circleId = intent.idExtra("openCircle") ?: ""
            if (circleId.isNotEmpty()) {
                pendingNavTarget.value = NavTarget("groupchat", circleId)
            }
        } else {
            val peerId = intent.idExtra("openChat") ?: intent.idExtra("highlightPeer")
            // Exported entry point: a caller cannot supply the identity shown in chat.
            pendingNavTarget.value = NavTarget(navigateTo, peerId)
        }
        // Strip consumed extras so process-death recreation doesn't replay the notification intent
        setIntent(Intent(intent).apply { removeExtra("navigateTo") })
    }
}

/** Longest contact or circle id taken from an intent; real ones are at most 64 characters. */
private const val MAX_ID_EXTRA_CHARS = 128

/** The id in extra [name], or null when missing or too long: any app can start this activity, and
 *  the value becomes part of a navigation route. */
internal fun Intent.idExtra(name: String): String? =
    getStringExtra(name)?.takeIf { it.length <= MAX_ID_EXTRA_CHARS }

data class NavTarget(
    val route: String,
    val peerId: String?,
)
