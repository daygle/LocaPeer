package com.locapeer.settings

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.locapeer.sharing.TempShareExpiryWorker
import com.locapeer.util.NotificationCancelToken
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class IdentityEraseTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val marker get() = File(context.noBackupFilesDir, "identity_erase_pending")

    @Before fun reset() {
        marker.delete()
        File(context.noBackupFilesDir, "identity_erase_pending.tmp").delete()
    }

    @After fun cleanup() = reset()

    @Test fun `marker is durable and read from disk on every check`() {
        assertFalse(IdentityErase.pending(context))
        assertTrue(IdentityErase.begin(context))
        assertTrue(marker.exists())
        assertTrue(IdentityErase.pending(context))
        assertTrue(marker.delete())
        assertFalse(IdentityErase.pending(context))
    }

    @Test fun `failed cleanup leaves the durable gate set and does not reopen the app`() {
        assertTrue(IdentityErase.begin(context))
        var reopened = false
        try {
            IdentityErase.finish(context, listOf(IllegalStateException("disk"))) { reopened = true }
            fail("Failed cleanup must not finish")
        } catch (_: IllegalStateException) { }
        assertTrue(IdentityErase.pending(context))
        assertFalse(reopened)
    }

    @Test fun `successful cleanup clears the gate and reopens entry points`() {
        assertTrue(IdentityErase.begin(context))
        var reopened = false
        IdentityErase.finish(context, emptyList()) { reopened = true }
        assertFalse(IdentityErase.pending(context))
        assertTrue(reopened)
    }

    @Test fun `failed unblock leaves cleanup complete for recovery to retry`() {
        assertTrue(IdentityErase.begin(context))
        try {
            IdentityErase.finish(context, emptyList()) { error("package manager unavailable") }
            fail("Failed unblock must be reported")
        } catch (_: IllegalStateException) { }
        assertFalse(IdentityErase.pending(context))
    }

    @Test fun `only an erase that did not finish takes the app icon away`() {
        val packages = context.packageManager
        fun state(name: String) = packages.getComponentEnabledSetting(ComponentName(context, "com.locapeer.$name"))
        IdentityErase.blockBackgroundEntryPoints(context)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, state("beacon.HeartbeatService"))
        // Launchers drop the home screen icon of a disabled activity.
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, state("MainActivity"))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, state("EraseRecoveryLauncher"))

        IdentityErase.blockEntryPoints(context)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, state("MainActivity"))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, state("EraseRecoveryLauncher"))

        IdentityErase.unblockEntryPoints(context)
        for (name in listOf("beacon.HeartbeatService", "MainActivity", "EraseRecoveryLauncher")) {
            assertEquals(name, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, state(name))
        }
    }

    @Test fun `a normal start finishes an unblock that was cut short`() {
        val packages = context.packageManager
        fun states() = listOf("beacon.HeartbeatService", "beacon.BootReceiver", "MainActivity", "EraseRecoveryLauncher")
            .map { packages.getComponentEnabledSetting(ComponentName(context, "com.locapeer.$it")) }
        IdentityErase.blockEntryPoints(context)
        IdentityErase.repairEntryPoints(context)
        assertEquals(List(4) { PackageManager.COMPONENT_ENABLED_STATE_DEFAULT }, states())
    }

    @Test fun `erasing leaves no work that names a contact`() {
        WorkManager.initialize(context, Configuration.Builder().build())
        val work = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<TempShareExpiryWorker>()
            .setInitialDelay(1, TimeUnit.HOURS)
            .setInputData(Data.Builder().putString(TempShareExpiryWorker.INPUT_PEER_DEVICE_ID, "peer").build())
            .build()
        val name = TempShareExpiryWorker.workNameFor("peer")
        val _ = work.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request).result.get(10, TimeUnit.SECONDS)
        val _ = work.cancelAllWork().result.get(10, TimeUnit.SECONDS)
        assertEquals(1, work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).size)
        IdentityErase.forgetWork(context)
        assertEquals(0, work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).size)
    }

    @Test fun `erasing deletes the notification token`() {
        NotificationCancelToken.erase(context) // Nothing to delete is fine.
        val token = File(context.noBackupFilesDir, "notif_cancel_token").apply { writeText("token") }
        NotificationCancelToken.erase(context)
        assertFalse(token.exists())
    }

    @Test fun `recovery lock serializes instances in one process`() {
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val first = thread {
            IdentityErase.withRecoveryLock(context) {
                locked.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        assertTrue(locked.await(5, TimeUnit.SECONDS))
        val second = thread {
            secondStarted.countDown()
            IdentityErase.withRecoveryLock(context) { secondEntered.countDown() }
        }
        try {
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertFalse(secondEntered.await(100, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            first.join(5_000)
            second.join(5_000)
        }
        assertEquals(0L, secondEntered.count)
    }

    @Test fun `missing and incomplete process lists cannot authorize cleanup`() {
        for (list in listOf(null, emptyList<ActivityManager.RunningAppProcessInfo>())) {
            try {
                IdentityErase.otherAppProcesses(list, 10, 1, "com.locapeer")
                fail("A missing process list must be rejected")
            } catch (_: IllegalStateException) { }
        }
    }

    @Test fun `all other app processes are stopped before cleanup`() {
        fun process(name: String, pid: Int, uid: Int) = ActivityManager.RunningAppProcessInfo().apply {
            processName = name
            this.pid = pid
            this.uid = uid
        }
        val processes = listOf(
            process("com.locapeer:erase_recovery", 1, 10),
            process("com.locapeer", 2, 10),
            process("com.locapeer:other", 3, 10),
            process("another.app", 4, 10),
            process("com.locapeer", 5, 11),
        )
        assertEquals(listOf(2, 3), IdentityErase.otherAppProcesses(processes, 10, 1, "com.locapeer"))
    }
}
