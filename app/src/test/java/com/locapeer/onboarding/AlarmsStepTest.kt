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
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AlarmsStepTest {
    private fun atBatteryStep(): OnboardingViewModel {
        val keys = mock(KeyManager::class.java)
        runBlocking { `when`(keys.ensureKeypair()).thenReturn("private" to "public") }
        val vm = OnboardingViewModel(
            RuntimeEnvironment.getApplication(), keys, mock(AppPreferences::class.java),
            mock(CryptoUtils::class.java), SavedStateHandle(mapOf("onboarding_step" to OnboardingStep.BATTERY))
        )
        ShadowLooper.idleMainLooper()
        return vm
    }

    @Test fun `exact alarms are asked for only if they are not allowed yet`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertEquals(OnboardingStep.DONE, atBatteryStep().also { it.nextStep() }.state.value.step)

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val vm = atBatteryStep()
        vm.nextStep()
        assertEquals(OnboardingStep.ALARMS, vm.state.value.step)
        vm.nextStep()
        assertEquals(OnboardingStep.DONE, vm.state.value.step)
    }
}
