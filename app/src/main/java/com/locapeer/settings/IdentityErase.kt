package com.locapeer.settings

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.work.WorkManager
import com.locapeer.MainActivity
import com.locapeer.beacon.BackstopReceiver
import com.locapeer.beacon.BootReceiver
import com.locapeer.beacon.HeartbeatService
import com.locapeer.beacon.SharingStoppedNotice
import com.locapeer.crypto.IDENTITY_KEYSTORE_ALIASES
import com.locapeer.crypto.IDENTITY_STORE
import com.locapeer.data.DatabaseEncryption
import com.locapeer.di.DatabaseModule
import com.locapeer.invite.TrackRequestReceiver
import com.locapeer.map.MAP_STORE
import com.locapeer.map.MapWarning
import com.locapeer.map.deleteMapTileCache
import com.locapeer.messaging.MessageActionReceiver
import com.locapeer.peer.OutdatedContacts
import com.locapeer.proximity.PROXIMITY_STATE_STORE
import com.locapeer.sos.AlertedContacts
import com.locapeer.subscriber.DeletedLocations
import com.locapeer.subscriber.PeerQuietPeriods
import com.locapeer.subscriber.SeenArrivals
import com.locapeer.subscriber.SosAlerts
import com.locapeer.subscriber.SosEnds
import com.locapeer.subscriber.clearAllMissedHeartbeatAlertState
import com.locapeer.supervised.SupervisedInviteReceiver
import com.locapeer.supervised.SupervisedRegisterReceiver
import com.locapeer.util.AppLocale
import com.locapeer.util.NotificationCancelToken
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.util.concurrent.TimeUnit

/** A durable gate, outside every store erased below. Never clear it before all cleanup succeeds. */
internal object IdentityErase {
    private const val MARKER = "identity_erase_pending"
    private const val LOCK = "identity_erase.lock"
    private const val APP_LOCK = "identity_erase_app.lock"
    private const val TAG = "IdentityErase"
    private val localLock = Any()

    private fun marker(context: Context) = File(context.noBackupFilesDir, MARKER)

    /** Read from disk every time. Unknown filesystem state must not permit a normal launch. */
    fun pending(context: Context): Boolean = !Files.notExists(marker(context).toPath())

    /** File locks serialize recovery across processes; the monitor also covers threads in one VM. */
    internal fun <T> withRecoveryLock(context: Context, block: () -> T): T = synchronized(localLock) {
        RandomAccessFile(File(context.noBackupFilesDir, LOCK), "rw").use { file ->
            file.channel.lock().use { block() }
        }
    }

    /** Held by the normal process until it exits. A recovery process needs the exclusive lock. */
    internal fun acquireAppProcessLock(context: Context): java.nio.channels.FileLock {
        val channel = RandomAccessFile(File(context.noBackupFilesDir, APP_LOCK), "rw").channel
        try {
            return checkNotNull(channel.tryLock(0L, Long.MAX_VALUE, true)) { "Erase recovery is active" }
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }

    private fun <T> withStoppedAppLock(context: Context, block: () -> T): T {
        RandomAccessFile(File(context.noBackupFilesDir, APP_LOCK), "rw").use { file ->
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000L
            while (true) {
                val lock = file.channel.tryLock()
                if (lock != null) return lock.use { block() }
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "The app process still holds its writer lock" }
                Thread.sleep(50)
            }
        }
    }

    private fun syncDirectory(directory: File) {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    /** Persist intent atomically before changing any app data. */
    fun begin(context: Context): Boolean = withRecoveryLock(context) {
        if (pending(context)) return@withRecoveryLock true
        val directory = context.noBackupFilesDir
        val target = marker(context)
        val temp = File(directory, "$MARKER.tmp")
        temp.outputStream().use { output ->
            output.write(1)
            output.fd.sync()
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDirectory(directory)
        true
    }

    /** The services and receivers that would start the normal app while the marker exists. */
    private val backgroundEntryPoints = listOf(
        HeartbeatService::class.java, BackstopReceiver::class.java, BootReceiver::class.java,
        TrackRequestReceiver::class.java, MessageActionReceiver::class.java,
        SupervisedRegisterReceiver::class.java, SupervisedInviteReceiver::class.java
    )

    private fun setEnabled(context: Context, component: ComponentName, state: Int) =
        context.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)

    private fun recoveryLauncher(context: Context) = ComponentName(context, "com.locapeer.EraseRecoveryLauncher")

    /** Stop the app starting in the background while the marker exists. */
    fun blockBackgroundEntryPoints(context: Context) = backgroundEntryPoints.forEach {
        setEnabled(context, ComponentName(context, it), PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
    }

    /**
     * [blockBackgroundEntryPoints], and the launcher icon opens recovery instead of the app. Only for
     * an erase that did not finish: launchers remove a disabled activity's icon from the home screen,
     * so an erase that goes well leaves [MainActivity] alone.
     */
    fun blockEntryPoints(context: Context) {
        setEnabled(context, recoveryLauncher(context), PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
        setEnabled(
            context, ComponentName(context, MainActivity::class.java), PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        )
        blockBackgroundEntryPoints(context)
    }

    /** Also repairs a crash after cleanup completed but before the components were re-enabled. */
    fun unblockEntryPoints(context: Context) {
        (backgroundEntryPoints + MainActivity::class.java).forEach {
            setEnabled(context, ComponentName(context, it), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        }
        setEnabled(context, recoveryLauncher(context), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    }

    /**
     * For a normal start, once the marker is known to be gone: finishes an [unblockEntryPoints] that
     * was cut short. The app opens without recovery then, and location sharing could not start.
     */
    fun repairEntryPoints(context: Context) {
        val components = (backgroundEntryPoints + MainActivity::class.java)
            .map { ComponentName(context, it) } + recoveryLauncher(context)
        val changed = components.any {
            context.packageManager.getComponentEnabledSetting(it) != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        if (changed) unblockEntryPoints(context)
    }

    /** Request recovery in a separate process, then end the old process even if launch fails. */
    fun restartIntoRecovery(context: Context) {
        try {
            context.startActivity(Intent(context, EraseRecoveryActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            ))
        } catch (e: Exception) {
            Log.e(TAG, "Could not open erase recovery; it will open on the next launch", e)
        } finally {
            Process.killProcess(Process.myPid())
        }
    }

    /**
     * Called only in the separate recovery process. No app database, identity manager, or
     * DataStore may be opened here: the old process must be gone before files are deleted.
     */
    fun recover(context: Context) = withRecoveryLock(context) {
        // If a previous attempt completed cleanup but crashed while reopening, finish that work.
        if (!pending(context)) {
            // A previous attempt may have unlinked the marker but failed to sync its directory.
            // Do not open the app until that deletion is durable across a power loss.
            syncDirectory(context.noBackupFilesDir)
            unblockEntryPoints(context)
            return@withRecoveryLock
        }
        try {
            blockBackgroundEntryPoints(context)
            stopAndErase(context)
        } catch (e: Exception) {
            // The next tap on the icon must come back here, not to the half-erased app.
            if (pending(context)) runCatching { blockEntryPoints(context) }.onFailure(e::addSuppressed)
            throw e
        }
    }

    private fun stopAndErase(context: Context) {
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        fun activeAppProcesses(): List<Int> = otherAppProcesses(
            manager.runningAppProcesses, Process.myUid(), Process.myPid(), context.packageName
        )
        activeAppProcesses().forEach { Process.killProcess(it) }
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000L
        while (activeAppProcesses().isNotEmpty()) {
            check(android.os.SystemClock.elapsedRealtime() < deadline) { "The app process has not stopped" }
            Thread.sleep(50)
        }

        withStoppedAppLock(context) { eraseStoppedApp(context) }
    }

    private fun eraseStoppedApp(context: Context) {
        val failures = mutableListOf<Throwable>()
        fun attempt(name: String, action: () -> Unit) {
            try { action() } catch (e: Exception) {
                Log.e(TAG, "Erase step failed: $name", e)
                failures += e
            }
        }
        // WorkManager belongs to this process now; cancellation is persisted before any deletion.
        attempt("cancel work") { WorkManager.getInstance(context).cancelAllWork().result.get(10, TimeUnit.SECONDS) }
        attempt("cancel alarm") {
            val alarm = context.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(context, 0, Intent(context, BackstopReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            alarm.cancel(pi)
            pi.cancel()
        }
        // Do not delete while a writer might still be active.
        check(failures.isEmpty()) { "Could not stop background work" }

        attempt("work records") { forgetWork(context) }
        attempt("database") { DatabaseEncryption.eraseAll(context, DatabaseModule.DB_NAME) }
        attempt("identity keys") {
            val store = KeyStore.getInstance("AndroidKeyStore").also { it.load(null) }
            for (alias in IDENTITY_KEYSTORE_ALIASES) {
                store.deleteEntry(alias)
                check(!store.containsAlias(alias)) { "A key remains" }
            }
        }
        attempt("preference files") {
            listOf(IDENTITY_STORE, SETTINGS_STORE, PROXIMITY_STATE_STORE, MAP_STORE).forEach { name ->
                deleteFileChecked(context.preferencesDataStoreFile(name))
            }
        }
        attempt("map warnings") { MapWarning.clearAll(context) }
        attempt("seen arrivals") { SeenArrivals.clearAll(context) }
        attempt("SOS alerts") { SosAlerts.clearAll(context) }
        attempt("SOS ends") { SosEnds.clearAll(context) }
        attempt("SOS contacts") { AlertedContacts.clearAll(context) }
        attempt("quiet periods") { PeerQuietPeriods.clearAll(context) }
        attempt("deleted locations") { DeletedLocations.clearAll(context) }
        attempt("missed updates") { clearAllMissedHeartbeatAlertState(context) }
        attempt("outdated contacts") { OutdatedContacts.clearAll(context) }
        attempt("stopped notice") { SharingStoppedNotice.clearAll(context) }
        attempt("cache") {
            val cache = context.cacheDir
            check(cache.deleteRecursively() || !cache.exists()) { "Cache files remain" }
        }
        attempt("map tiles") { deleteMapTileCache(context) }
        attempt("language") { AppLocale.eraseStored(context) }
        attempt("notification token") { NotificationCancelToken.erase(context) }
        // The "tips" preferences stay. They only say whether a tip is still to be finished with
        // Google Play, which refunds one that isn't; see TipJar.
        attempt("notifications") { context.getSystemService(NotificationManager::class.java).cancelAll() }
        finish(context, failures) { unblockEntryPoints(context) }
    }

    /** Cancelled work stays in WorkManager's own database, and a share's expiry names the contact. */
    internal fun forgetWork(context: Context) {
        val _ = WorkManager.getInstance(context).pruneWork().result.get(10, TimeUnit.SECONDS)
    }

    /**
     * Cleanup has finished before removing the gate. The recovery launcher or the next normal start
     * ([repairEntryPoints]) repairs an interrupted unblock.
     */
    internal fun finish(context: Context, failures: List<Throwable>, unblock: () -> Unit) {
        if (failures.isNotEmpty()) throw IllegalStateException("Erase incomplete", failures.first())
        Files.delete(marker(context).toPath())
        syncDirectory(context.noBackupFilesDir)
        unblock()
    }

    /** A missing or incomplete list cannot prove that normal app writers have stopped. */
    internal fun otherAppProcesses(
        processes: List<ActivityManager.RunningAppProcessInfo>?, uid: Int, selfPid: Int, packageName: String
    ): List<Int> {
        val list = checkNotNull(processes) { "App process list unavailable" }
        check(list.any { it.pid == selfPid && it.uid == uid }) { "App process list is incomplete" }
        return list.filter {
            it.pid != selfPid && it.uid == uid &&
                (it.processName == packageName || it.processName.startsWith(packageName + ":"))
        }.map { it.pid }
    }

    private fun deleteFileChecked(file: File) {
        if (file.exists()) file.delete()
        check(!file.exists()) { "Could not delete ${file.name}" }
        val backup = File(file.path + ".tmp")
        if (backup.exists()) backup.delete()
        check(!backup.exists()) { "Could not delete ${backup.name}" }
    }
}
