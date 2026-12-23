package com.locapeer.invite

import android.app.Application
import com.locapeer.crypto.KeyManager
import com.locapeer.settings.AppPreferences
import com.locapeer.supervised.ContactAddApprovalManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ScanLinkTest {
    private fun viewModel() = ScanViewModel(
        RuntimeEnvironment.getApplication(), mock(KeyManager::class.java),
        mock(AppPreferences::class.java), mock(ContactAddApprovalManager::class.java)
    )

    @Test fun `a bad link does not replace a scanned invite`() {
        val vm = viewModel()
        val key = "ab".repeat(32)
        vm.processQrCode("""{"d":"$key","n":"Alex","r":"wss://relay.example.com","p":"$key"}""")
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
}
