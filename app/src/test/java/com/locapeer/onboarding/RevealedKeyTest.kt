package com.locapeer.onboarding

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RevealedKeyTest {
    @Test fun `the revealed key is dropped when the backup step is left`() {
        val keys = mock(KeyManager::class.java)
        runBlocking {
            `when`(keys.ensureKeypair()).thenReturn("private" to "public")
            `when`(keys.exportPrivateKeyHex()).thenReturn("private")
        }
        val vm = OnboardingViewModel(
            RuntimeEnvironment.getApplication(), keys, mock(AppPreferences::class.java),
            mock(CryptoUtils::class.java), SavedStateHandle()
        )
        ShadowLooper.idleMainLooper()
        vm.nextStep()
        assertEquals(OnboardingStep.BACKUP, vm.state.value.step)
        vm.revealPrivateKey()
        ShadowLooper.idleMainLooper()
        assertEquals("private", vm.state.value.privateKeyHex)

        vm.nextStep()
        assertEquals("", vm.state.value.privateKeyHex)
        vm.revealPrivateKey()
        ShadowLooper.idleMainLooper()
        assertEquals("", vm.state.value.privateKeyHex)
    }
}
