package com.locapeer.invite

import android.app.Application
import android.os.Looper
import com.locapeer.crypto.KeyManager
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.supervised.ContactAddApprovalManager
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ScanLinkTest {
    private val key = "ab".repeat(32)
    private val invite = """{"d":"$key","n":"Alex","r":"wss://relay.example.com","p":"$key"}"""

    /** What the manager was asked to report to, one entry per request. */
    private val requests = mutableListOf<(ContactAddApprovalManager.AddResult) -> Unit>()

    private fun viewModel(): ScanViewModel {
        val keys = mock(KeyManager::class.java, Answer { call ->
            if (call.method.name == "ensureKeypair") "00" to "11" else RETURNS_DEFAULTS.answer(call)
        })
        val prefs = mock(AppPreferences::class.java, Answer { call ->
            if (call.method.name == "getSettings") {
                flowOf(AppSettings(supervisedModeEnabled = true, supervisorPubkey = "cd"))
            } else RETURNS_DEFAULTS.answer(call)
        })
        val approvals = mock(ContactAddApprovalManager::class.java, Answer { call ->
            if (call.method.name == "requestAdd") {
                @Suppress("UNCHECKED_CAST")
                requests += call.arguments[3] as (ContactAddApprovalManager.AddResult) -> Unit
                Unit
            } else if (call.method.name == "cancelPending") Unit
            else RETURNS_DEFAULTS.answer(call)
        })
        return ScanViewModel(RuntimeEnvironment.getApplication(), keys, prefs, approvals)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitingSupervisor() = viewModel().also { vm ->
        vm.processQrCode(invite)
        vm.confirmAdd()
        vm.confirmAdd() // a second tap
        settle()
        assertEquals(1, requests.size)
        assertTrue(vm.scanState.value.awaitingSupervisor)
    }

    @Test fun `the supervisor's yes adds the contact and ends scanning`() {
        val vm = awaitingSupervisor()
        requests.single()(ContactAddApprovalManager.AddResult.COMPLETED)
        assertEquals("Alex", vm.scanState.value.addedName)
        vm.processQrCode(invite)
        assertTrue(vm.scanState.value.success)
    }

    @Test fun `after a no another invite can be scanned`() {
        val vm = awaitingSupervisor()
        requests.single()(ContactAddApprovalManager.AddResult.DENIED)
        assertNotNull(vm.scanState.value.error)
        vm.processQrCode(invite)
        assertEquals("Alex", vm.scanState.value.pendingName)
    }

    @Test fun `a withdrawn request goes back to the confirmation and can be sent again`() {
        val vm = awaitingSupervisor()
        vm.cancelSupervisorRequest()
        requests.single()(ContactAddApprovalManager.AddResult.DENIED) // the manager dropping it
        settle()
        assertEquals("Alex", vm.scanState.value.pendingName)
        assertNull(vm.scanState.value.error)
        vm.confirmAdd()
        settle()
        assertEquals(2, requests.size)
    }

    @Test fun `an add that completed despite being withdrawn is shown`() {
        val vm = awaitingSupervisor()
        vm.cancelSupervisorRequest()
        requests.single()(ContactAddApprovalManager.AddResult.COMPLETED)
        settle()
        assertTrue(vm.scanState.value.success)
    }

    @Test fun `a result that arrives after a reset is ignored`() {
        val vm = awaitingSupervisor()
        vm.reset()
        requests.single()(ContactAddApprovalManager.AddResult.COMPLETED)
        assertEquals(ScanState(), vm.scanState.value)
    }

    @Test fun `a bad link does not replace a scanned invite`() {
        val vm = viewModel()
        vm.processQrCode(invite)
        assertEquals("Alex", vm.scanState.value.pendingName)

        vm.processInviteLink("locapeer://invite")
        assertEquals("Alex", vm.scanState.value.pendingName)
        assertNull(vm.scanState.value.error)
    }

    @Test fun `a bad link is reported, also a second time`() {
        val vm = viewModel()
        vm.processInviteLink("locapeer://invite")
        assertNotNull(vm.scanState.value.error)
        vm.processInviteLink("locapeer://invite?data=%%")
        assertNotNull(vm.scanState.value.error)
    }

    @Test fun `the link a screen was opened with is read once, so turning the phone does not bring it back`() {
        val vm = viewModel()
        val data = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(invite.toByteArray())
        vm.processOpenedLink(data)
        assertEquals("Alex", vm.scanState.value.pendingName)
        vm.reset()
        vm.processOpenedLink(data)
        assertEquals(ScanState(), vm.scanState.value)
        // Pasting it is a new request.
        vm.processInviteLink(data)
        assertEquals("Alex", vm.scanState.value.pendingName)
    }
}
