package com.locapeer.settings

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.ProximityAlertEntity
import com.locapeer.invite.QrCodeGenerator
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.SharingPauseNotifier
import com.locapeer.subscriber.HeartbeatStore
import com.locapeer.supervised.SupervisedModeManager
import com.locapeer.supervised.SupervisionChangeReporter
import com.locapeer.supervised.SupervisionInviteResponder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Contacts' proximity alerts, and the map's style, through a real export file and back. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class BackupRoundTripTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val alex = "a".repeat(64)
    private val sam = "b".repeat(64)
    private val databases = mutableListOf<AppDatabase>()

    @After
    fun tearDown() = databases.forEach { it.close() }

    private fun device(vararg alerts: ProximityAlertEntity): AppDatabase {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        databases += db
        runBlocking { alerts.forEach { db.proximityAlertDao().upsert(it) } }
        return db
    }

    private fun preferences(settings: AppSettings = AppSettings()): AppPreferences =
        mock(AppPreferences::class.java).also { `when`(it.settings).thenReturn(flowOf(settings)) }

    private fun viewModel(
        db: AppDatabase,
        prefs: AppPreferences = preferences(),
        crypto: CryptoUtils = CryptoUtils(),
        reporter: SupervisionChangeReporter = mock(SupervisionChangeReporter::class.java)
    ): SettingsViewModel {
        return SettingsViewModel(
            context, prefs, mock(KeyManager::class.java), crypto,
            db.peerDao(), db.geofenceDao(), db.geofenceAssignmentDao(), db.geofenceAnnouncementDao(),
            db.heartbeatDao(), db.messageDao(), db.messageReactionDao(), db.peerSharingConfigDao(),
            db.proximityAlertDao(), mock(QrCodeGenerator::class.java), mock(SupervisedModeManager::class.java),
            mock(SupervisionInviteResponder::class.java), reporter,
            mock(WorkManager::class.java), db,
            mock(SharingPauseNotifier::class.java), mock(NostrRelayClient::class.java),
            HeartbeatStore(db.heartbeatDao(), prefs)
        )
    }

    private fun export(
        db: AppDatabase,
        prefs: AppPreferences = preferences(),
        section: BackupSection = BackupSection.CONTACTS,
        password: String? = null
    ): File {
        val file = folder.newFile()
        val vm = viewModel(db, prefs)
        vm.exportBackup(Uri.fromFile(file), setOf(section), password)
        awaitTrue { vm.backupResult.value != null }
        assertFalse(vm.backupResult.value!!.isError)
        return file
    }

    private fun restore(file: File, db: AppDatabase): List<ProximityAlertEntity> {
        val vm = viewModel(db)
        vm.loadBackupForRestore(Uri.fromFile(file))
        awaitTrue { vm.pendingRestore.value != null }
        vm.applyRestore(setOf(BackupSection.CONTACTS))
        awaitTrue { vm.backupResult.value != null }
        assertFalse(vm.backupResult.value!!.isError)
        return runBlocking { db.proximityAlertDao().getAll().first() }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(condition())
    }

    @Test
    fun `proximity alerts are restored on a new device`() {
        val alerts = listOf(
            ProximityAlertEntity(alex, radiusMetres = 2000),
            ProximityAlertEntity(sam, radiusMetres = 250, active = false)
        )
        val old = device(*alerts.toTypedArray())
        runBlocking { listOf(alex, sam).forEach { old.peerDao().upsertPeer(PeerEntity(it, "Name", it, "", PeerEntity.ROLE_SEND_RECEIVE)) } }

        assertEquals(alerts.toSet(), restore(export(old), device()).toSet())
    }

    @Test
    fun `a contact without an alert in the backup keeps the one on this device`() {
        val old = device()
        runBlocking { old.peerDao().upsertPeer(PeerEntity(alex, "Alex", alex, "", PeerEntity.ROLE_SEND_RECEIVE)) }
        val existing = ProximityAlertEntity(alex, radiusMetres = 1000)

        assertEquals(listOf(existing), restore(export(old), device(existing)))
    }

    @Test
    fun `the map's style is restored, following the phone included`() {
        for (mapDark in listOf(true, false, null)) {
            val file = export(device(), preferences(AppSettings(mapDark = mapDark)), BackupSection.SETTINGS)
            val prefs = preferences(AppSettings(mapDark = true))
            restoreSettings(file, prefs)
            runBlocking { verify(prefs).setMapDark(mapDark) }
        }
    }

    @Test
    fun `a backup from before the map's style was saved leaves it alone`() {
        val file = export(device(), section = BackupSection.SETTINGS)
        val text = file.readText()
        val older = text.replace(Regex(""","mapStyle":"SYSTEM""""), "")
        assertNotEquals(text, older)
        file.writeText(older)
        val prefs = preferences(AppSettings(mapDark = true))
        restoreSettings(file, prefs)
        runBlocking {
            verify(prefs).setShowGeofencesOnMap(false)
            verify(prefs, never()).setMapDark(any())
        }
    }

    @Test
    fun `the emoji on the pin is restored`() {
        for (emoji in listOf("🐶", "")) {
            val prefs = preferences()
            restoreSettings(export(device(), preferences(AppSettings(pinEmoji = emoji)), BackupSection.SETTINGS), prefs)
            runBlocking { verify(prefs).setPinEmoji(emoji) }
        }
    }

    /** Key derivation that waits for [release], so a test can act while a password is being tried. */
    private class SlowCrypto {
        val release = CountDownLatch(1)
        val started = AtomicInteger()
        val finished = AtomicInteger()
        val utils: CryptoUtils = mock(CryptoUtils::class.java) { call ->
            if (call.method.name == "deriveBackupKey") {
                started.incrementAndGet()
                release.await(10, TimeUnit.SECONDS)
            }
            call.callRealMethod().also { if (call.method.name == "deriveBackupKey") finished.incrementAndGet() }
        }
    }

    private fun unlocking(crypto: SlowCrypto): SettingsViewModel {
        val file = export(device(), section = BackupSection.SETTINGS, password = "secret")
        val vm = viewModel(device(), crypto = crypto.utils)
        vm.loadBackupForRestore(Uri.fromFile(file))
        awaitTrue { vm.pendingRestore.value != null }
        vm.decryptBackupForRestore("secret")
        awaitTrue { crypto.started.get() == 1 }
        assertTrue(vm.backupUnlocking.value)
        return vm
    }

    @Test
    fun `tapping Unlock again tries the password once`() {
        val crypto = SlowCrypto()
        val vm = unlocking(crypto)
        vm.decryptBackupForRestore("secret")
        crypto.release.countDown()
        awaitTrue { vm.pendingRestore.value?.requiresPassword == false }
        awaitTrue { !vm.backupUnlocking.value }
        assertEquals(1, crypto.started.get())
    }

    @Test
    fun `cancelling while the password is tried does not open the restore again`() {
        val crypto = SlowCrypto()
        val vm = unlocking(crypto)
        vm.dismissPendingRestore()
        assertFalse(vm.backupUnlocking.value)
        crypto.release.countDown()
        awaitTrue { crypto.finished.get() == 1 }
        repeat(40) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertNull(vm.pendingRestore.value)
        assertNull(vm.restorePasswordError.value)
    }

    private fun restoreSettings(file: File, prefs: AppPreferences) {
        val vm = viewModel(device(), prefs)
        vm.loadBackupForRestore(Uri.fromFile(file))
        awaitTrue { vm.pendingRestore.value != null }
        vm.applyRestore(setOf(BackupSection.SETTINGS))
        awaitTrue { vm.backupResult.value != null }
    }

    @Test
    fun `a supervisor is told what a restore changed`() {
        val old = device()
        runBlocking {
            old.peerDao().upsertPeer(PeerEntity(alex, "Alex", alex, "", PeerEntity.ROLE_SEND))
            old.peerSharingConfigDao().upsert(PeerSharingConfig(alex, sharingEnabled = false))
        }
        val rules = listOf(ScheduleRule(id = "r", days = 1))
        val source = preferences(AppSettings(globalScheduleRules = rules))
        val file = folder.newFile()
        val sections = setOf(BackupSection.CONTACTS, BackupSection.SETTINGS)
        val exporter = viewModel(old, source)
        exporter.exportBackup(Uri.fromFile(file), sections, null)
        awaitTrue { exporter.backupResult.value != null }

        val new = device()
        runBlocking { new.peerDao().upsertPeer(PeerEntity(alex, "Alex", alex, "", PeerEntity.ROLE_SEND)) }
        val reporter = mock(SupervisionChangeReporter::class.java)
        val vm = viewModel(
            new, preferences(AppSettings(supervisedModeEnabled = true, supervisorPubkey = sam)), reporter = reporter
        )
        vm.loadBackupForRestore(Uri.fromFile(file))
        awaitTrue { vm.pendingRestore.value != null }
        vm.applyRestore(sections)
        awaitTrue { vm.backupResult.value != null }
        verify(reporter).report(SupervisionChangeReporter.Areas.PAUSE, "Alex")
        verify(reporter).report(SupervisionChangeReporter.Areas.GLOBAL_SCHEDULE, null)
        verifyNoMoreInteractions(reporter)
    }
}
