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
import androidx.work.WorkManager
import com.locapeer.beacon.BackstopReceiver
import com.locapeer.data.DatabaseEncryption
import com.locapeer.di.DatabaseModule
import com.locapeer.util.AppLocale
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

    /** Disable app entry points while the marker exists, including after a process restart. */
    fun blockEntryPoints(context: Context) = setEntryPoints(context, false)

    /** Also repairs a crash after cleanup completed but before the components were re-enabled. */
    fun unblockEntryPoints(context: Context) = setEntryPoints(context, true)

    private fun setEntryPoints(context: Context, enabled: Boolean) {
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val recoveryLauncher = ComponentName(context, context.packageName + ".EraseRecoveryLauncher")
        if (!enabled) {
            context.packageManager.setComponentEnabledSetting(
                recoveryLauncher, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
            )
        }
        val names = listOf(
            "com.locapeer.MainActivity", "com.locapeer.beacon.HeartbeatService",
            "com.locapeer.beacon.BackstopReceiver", "com.locapeer.beacon.BootReceiver",
            "com.locapeer.invite.TrackRequestReceiver", "com.locapeer.messaging.MessageActionReceiver",
            "com.locapeer.supervised.SupervisedRegisterReceiver", "com.locapeer.supervised.SupervisedInviteReceiver"
        )
        names.forEach { name ->
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, name), state, PackageManager.DONT_KILL_APP
            )
        }
        if (enabled) {
            context.packageManager.setComponentEnabledSetting(
                recoveryLauncher, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP
            )
        }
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
        blockEntryPoints(context)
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

        attempt("database") { DatabaseEncryption.eraseAll(context, DatabaseModule.DB_NAME) }
        attempt("identity keys") {
            val store = KeyStore.getInstance("AndroidKeyStore").also { it.load(null) }
            for (alias in listOf("locapeer_private_key", "locapeer_applock_key_v2", "locapeer_applock_key")) {
                store.deleteEntry(alias)
                check(!store.containsAlias(alias)) { "A key remains" }
            }
        }
        attempt("preference files") {
            val names = listOf("locapeer_keys", "locapeer_settings", "locapeer_proximity_state", "map_prefs")
            names.forEach { name -> deleteFileChecked(File(context.filesDir, "datastore/$name.preferences_pb")) }
        }
        attempt("shared preferences") {
            val names = listOf("map_warnings", "seen_arrivals", "sos_alerts", "sos_ends", "sos_alerted_contacts",
                "peer_quiet_periods", "deleted_locations", "missed_heartbeat_alerts", "outdated_contacts",
                "sharing_stopped_notice")
            names.forEach { name ->
                check(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()) {
                    "Could not clear $name"
                }
            }
        }
        attempt("cache") {
            val cache = context.cacheDir
            check(cache.deleteRecursively() || !cache.exists()) { "Cache files remain" }
        }
        attempt("map tiles") { com.locapeer.map.deleteMapTileCache(context) }
        attempt("language") { AppLocale.eraseStored(context) }
        attempt("notifications") { context.getSystemService(NotificationManager::class.java).cancelAll() }
        finish(context, failures) { unblockEntryPoints(context) }
    }

    /** Cleanup has finished before removing the gate; the recovery launcher repairs an interrupted unblock. */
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
