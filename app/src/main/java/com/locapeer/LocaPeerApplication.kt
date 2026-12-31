package com.locapeer

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.WorkManager
import com.locapeer.beacon.HeartbeatService
import com.locapeer.invite.TrackResponseSender
import com.locapeer.messaging.MediaCache
import com.locapeer.settings.AppLockManager
import com.locapeer.settings.AppPreferences
import com.locapeer.subscriber.HeartbeatReceiver
import com.locapeer.subscriber.MissedHeartbeatWorker
import com.locapeer.subscriber.RetentionEnforcementWorker
import com.locapeer.support.TipJar
import com.locapeer.supervised.SupervisionApprovalManager
import com.locapeer.supervised.SupervisionEndedSender
import com.locapeer.supervised.SupervisionInviteResponder
import com.locapeer.supervised.SupervisionInviteSender
import com.locapeer.supervised.SupervisionResponseSender
import com.locapeer.util.AppLocale
import com.locapeer.util.AppNotifications
import com.locapeer.util.DisplayFormat
import com.locapeer.util.NotificationCancelToken
import com.locapeer.util.backgroundScope
import com.locapeer.util.retryOnFailure
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Provider

private const val TAG = "LocaPeerApplication"

@HiltAndroidApp
class LocaPeerApplication : Application(), Configuration.Provider {

    @Inject lateinit var workerFactoryProvider: Provider<HiltWorkerFactory>
    @Inject lateinit var heartbeatReceiverProvider: Provider<HeartbeatReceiver>
    @Inject lateinit var appPreferencesProvider: Provider<AppPreferences>
    @Inject lateinit var sharingConfigDaoProvider: Provider<com.locapeer.data.dao.PeerSharingConfigDao>
    @Inject lateinit var outdatedContactsProvider: Provider<com.locapeer.peer.OutdatedContacts>
    @Inject lateinit var appLockManagerProvider: Provider<AppLockManager>
    @Inject lateinit var tipJarProvider: Provider<TipJar>
    // Injected (not used here) so the singleton is constructed at app start and retries any
    // register answer whose publish failed or was interrupted by a process death.
    @Inject lateinit var supervisionResponseSender: Provider<SupervisionResponseSender>
    // Injected so the singleton exists from start: it replays a supervisor answer that a
    // crash or a failed publish left unsent, as soon as a relay is reachable.
    @Inject lateinit var supervisionApprovalManager: Provider<SupervisionApprovalManager>
    // Injected so the singleton exists from start: it replays an invite answer that a crash
    // or a failed publish left unsent, as soon as a relay is reachable.
    @Inject lateinit var supervisionInviteResponder: Provider<SupervisionInviteResponder>
    // Injected so the singleton exists from start: it replays a supervision-ended notice
    // that a crash or a failed publish left unsent, as soon as a relay is reachable.
    @Inject lateinit var supervisionEndedSender: Provider<SupervisionEndedSender>
    // Injected so the singleton exists from start: it replays a TRACK_ACCEPT that a crash or
    // a failed publish left unsent, as soon as a relay is reachable.
    @Inject lateinit var trackResponseSender: Provider<TrackResponseSender>
    // Injected so the singleton exists from start: it replays a supervision invite that a
    // crash or a failed publish left unsent, as soon as a relay is reachable.
    @Inject lateinit var supervisionInviteSender: Provider<SupervisionInviteSender>

    private val appScope = backgroundScope(TAG, Dispatchers.Default)
    // Kept open for the lifetime of the normal process, to prevent recovery deleting live data.
    private var eraseAppProcessLock: java.nio.channels.FileLock? = null
    internal var eraseRecoveryMode = false
        private set

    /**
     * Resolve resources in the app's chosen language from the start of the process. On
     * Android 8-12 AppCompat's per-app locale only reaches Activity contexts, so without
     * this the notification text, the foreground-service channel and the display
     * formatters would use the system language while the UI is in the app language.
     * See [AppLocale].
     */
    override fun attachBaseContext(base: Context) {
        // Recovery must not read or initialize normal app state before the erase gate.
        if (com.locapeer.settings.IdentityErase.pending(base) || processName() != base.packageName) {
            super.attachBaseContext(base)
        } else {
            AppLocale.attach(base)
            super.attachBaseContext(AppLocale.wrap(base))
        }
    }

    /** /proc works on API 26–27 too, without relying on ActivityManager's process list. */
    private fun processName(): String? = runCatching {
        File("/proc/self/cmdline").inputStream().use { input ->
            val bytes = ByteArray(256)
            val count = input.read(bytes)
            if (count <= 0) null else String(bytes, 0, count, Charsets.UTF_8).substringBefore('\u0000').takeIf { it.isNotBlank() }
        }
    }.getOrNull() ?: if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName() else null

    /**
     * On Android 8-12 the base context keeps the language the process started with, so a language
     * picked later would only reach notifications, workers and receivers after a restart.
     * [AppLocale.resourcesOverride] follows the current choice (null on API 33+).
     */
    override fun getResources(): android.content.res.Resources =
        AppLocale.resourcesOverride() ?: super.getResources()

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().apply {
            // Never create injected workers while a partial erase is pending.
            if (!eraseRecoveryMode && processName() == packageName &&
                !com.locapeer.settings.IdentityErase.pending(this@LocaPeerApplication)) {
                setWorkerFactory(workerFactoryProvider.get())
            }
        }.build()

    override fun onCreate() {
        super.onCreate()
        val processName = processName()
        // Unknown process names fail closed. Recovery never initializes normal app stores.
        val pendingErase = com.locapeer.settings.IdentityErase.pending(this)
        eraseRecoveryMode = processName != packageName || pendingErase
        if (eraseRecoveryMode) {
            if (processName == null || (processName == packageName && pendingErase)) {
                // A service or receiver can start the main process before the launcher.
                // Do not let it receive injected app singletons with an erase pending.
                if (pendingErase) {
                    try {
                        com.locapeer.settings.IdentityErase.blockEntryPoints(this)
                    } catch (e: Exception) {
                        Log.e(TAG, "Could not block app entry points for erase", e)
                    } finally {
                        com.locapeer.settings.IdentityErase.restartIntoRecovery(this)
                    }
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
            return
        }
        // This shared lock prevents recovery from erasing while the normal process is alive.
        try {
            eraseAppProcessLock = com.locapeer.settings.IdentityErase.acquireAppProcessLock(this)
            // A recovery can have set the gate after the earlier startup check.
            if (com.locapeer.settings.IdentityErase.pending(this)) {
                com.locapeer.settings.IdentityErase.restartIntoRecovery(this)
                return
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not secure the app against erase recovery", e)
            android.os.Process.killProcess(android.os.Process.myPid())
            return
        }
        try {
            com.locapeer.settings.IdentityErase.repairEntryPoints(this)
        } catch (e: Exception) {
            Log.e(TAG, "Could not re-enable the app's components after an erase", e)
        }
        // Instantiate the retry senders only after the erase gate has passed.
        supervisionResponseSender.get()
        supervisionApprovalManager.get()
        supervisionInviteResponder.get()
        supervisionEndedSender.get()
        trackResponseSender.get()
        supervisionInviteSender.get()
        val appLockManager = appLockManagerProvider.get()
        val tipJar = tipJarProvider.get()
        val appPreferences = appPreferencesProvider.get()
        // Re-register the Application itself rather than its base context, so later lookups
        // hold an application-scoped context.
        AppLocale.attach(this)
        // Before anything can post: a worker or receiver running ahead of the background
        // start-up below would otherwise post to a channel that doesn't exist yet, which
        // Android drops silently.
        AppNotifications.ensureChannels(this)
        // Initialise the lock state from the persisted snapshot and start the
        // ProcessLifecycleOwner observer so the foreground/background book-keeping
        // works for BiometricPrompt re-locking. Done synchronously here so the first
        // composition sees the right value.
        appLockManager.onAppStart()
        // A permission granted in system settings is only observed when the app comes back to
        // the foreground. Ask a running heartbeat service to re-check Activity Recognition so
        // a later grant starts AR-fused labels and the arrival fast path without a restart.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) {
                    HeartbeatService.requestActivityRecognitionRefresh(this)
                    // Does nothing unless a tip from this device is still to be finished.
                    tipJar.onAppForeground()
                }
            }
        )
        // Seed display formatting from the device, then keep it in sync with user settings so
        // the app's synchronous time/speed formatters reflect the current preference.
        DisplayFormat.init(this)
        appPreferences.settings
            .onEach {
                DisplayFormat.useImperialSpeed = it.useImperialSpeed
                DisplayFormat.use24HourTime = it.use24HourTime
                DisplayFormat.useImperialElevation = it.useImperialElevation
                DisplayFormat.useImperialDistance = it.useImperialDistance
            }
            .launchIn(appScope)

        // Initialise MapLibre before any screen can create a MapView, and send the app's own
        // User-Agent with tile requests: the OpenStreetMap tile usage policy requires clients
        // to identify themselves, and generic agents can be blocked.
        try {
            org.maplibre.android.MapLibre.getInstance(applicationContext)
            val userAgent = "LocaPeer/${BuildConfig.VERSION_NAME} (https://github.com/daygle/LocaPeer)"
            org.maplibre.android.module.http.HttpRequestUtil.setOkHttpClient(
                okhttp3.OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        chain.proceed(chain.request().newBuilder().header("User-Agent", userAgent).build())
                    }
                    .build()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialise MapLibre", e)
        }

        // Offload the remaining heavy initialization (networking setup and WorkManager) to
        // background so it cannot delay the first UI frame.
        appScope.launch(Dispatchers.IO) {
            // Load (or create) the notification cancel token here, so the file read never
            // runs on the main thread when a notification tap reaches MainActivity.
            NotificationCancelToken.get(this@LocaPeerApplication)
            // Voice recordings orphaned by a process death mid-recording.
            MediaCache.sweepStaleRecordings(this@LocaPeerApplication)
            // One-time cleanup after the move from osmdroid to MapLibre: its tile cache and
            // settings are no longer read. MapLibre keeps its own cache.
            try {
                File(filesDir, "osmdroid").takeIf { it.exists() }?.deleteRecursively()
                deleteSharedPreferences("osmdroid")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove the old osmdroid cache", e)
            }
            try {
                heartbeatReceiverProvider.get().start()

                val workManager = try {
                    WorkManager.getInstance(this@LocaPeerApplication)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to get WorkManager instance", e)
                    null
                }

                workManager?.let { wm ->
                    RetentionEnforcementWorker.schedule(wm)
                    // The missed-heartbeat check runs only while a contact has missed-location
                    // alerts on; the heartbeat service is watched by its own backstop alarm.
                    sharingConfigDaoProvider.get().observeAll().retryOnFailure(TAG).map { configs ->
                        MissedHeartbeatWorker.isNeeded(
                            anyMissedAlertEnabled = configs.any { it.notifyOnMissedHeartbeat },
                        )
                    }.distinctUntilChanged().onEach { needed ->
                        try {
                            MissedHeartbeatWorker.reconcile(wm, needed)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to update the missed-heartbeat check", e)
                        }
                    }.launchIn(appScope)
                }

                // Old-release warnings expire by time even when the contact sends nothing new.
                appScope.launch {
                    while (isActive) {
                        delay(60_000L)
                        outdatedContactsProvider.get().refreshExpired()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Background initialization failure", e)
            }
        }
    }
}

