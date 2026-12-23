package com.locapeer.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.crypto.KeyManager
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class OnboardingStep {
    IDENTITY,
    BACKUP,
    PERMISSIONS,
    BACKGROUND_LOCATION,
    BATTERY,
    ALARMS,
    DONE
}

data class OnboardingState(
    val displayName: String = "",
    val publicKeyHex: String = "",
    val step: OnboardingStep = OnboardingStep.IDENTITY,
    val isLoading: Boolean = true,
    val importError: String? = null,
    val showPermissionDeniedError: Boolean = false,
    /** Populated on demand by [revealPrivateKey] so the backup step can show/copy the key. */
    val privateKeyHex: String = "",
    /** True once the user restored an existing key; they already have a backup, so skip BACKUP. */
    val restoredFromBackup: Boolean = false,
    /**
     * How many keys have been imported this session. Bumped on every successful import, so the
     * restore dialog can close again when a user reopens it to try a different key - a sticky
     * "restored" flag changes only on the first import and would leave the second one open.
     */
    val completedImports: Int = 0
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val keyManager: KeyManager,
    private val prefs: AppPreferences,
    private val crypto: com.locapeer.crypto.CryptoUtils,
    private val savedStateHandle: androidx.lifecycle.SavedStateHandle
) : ViewModel() {

    private val KEY_STEP = "onboarding_step"
    private val KEY_NAME = "onboarding_name"
    private val KEY_RESTORED = "onboarding_restored"

    private val _state = MutableStateFlow(OnboardingState(
        step = savedStateHandle.get<OnboardingStep>(KEY_STEP) ?: OnboardingStep.IDENTITY,
        displayName = savedStateHandle.get<String>(KEY_NAME) ?: "",
        // Saved too, or a process death after a restore showed the backup step again for a key
        // the user already holds.
        restoredFromBackup = savedStateHandle.get<Boolean>(KEY_RESTORED) ?: false
    ))
    val state: StateFlow<OnboardingState> = _state

    init {
        loadIdentity()
    }

    fun retryIdentity() {
        if (!_state.value.isLoading && _state.value.publicKeyHex.isBlank()) loadIdentity()
    }

    private fun loadIdentity() {
        _state.update { it.copy(isLoading = true) }
        viewModelScope.launch {
            // A Keystore or DataStore failure must not leave isLoading set forever: the identity
            // step disables every forward control while it is true, which dead-ends onboarding.
            val pubHex = try {
                keyManager.ensureKeypair().second
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.w("OnboardingViewModel", "Keypair unavailable during onboarding", e)
                ""
            }
            if (pubHex.isBlank()) savedStateHandle[KEY_STEP] = OnboardingStep.IDENTITY
            _state.update {
                it.copy(
                    publicKeyHex = pubHex,
                    isLoading = false,
                    step = if (pubHex.isBlank()) OnboardingStep.IDENTITY else it.step
                )
            }
        }
    }

    fun setDisplayName(name: String) {
        // Same bound other devices apply to the name we send them.
        // Preserve spaces between words while typing. complete() trims the final name.
        val cleaned = name.take(MAX_OWN_DISPLAY_NAME_CHARS)
        savedStateHandle[KEY_NAME] = cleaned
        _state.update { it.copy(displayName = cleaned, showPermissionDeniedError = false) }
    }

    fun nextStep() {
        if (_state.value.isLoading || _state.value.publicKeyHex.isBlank()) return
        val current = _state.value.step
        val next = when (current) {
            // A restored user already holds their key, so skip the "back up your identity" step.
            OnboardingStep.IDENTITY ->
                if (_state.value.restoredFromBackup) OnboardingStep.PERMISSIONS else OnboardingStep.BACKUP
            OnboardingStep.BACKUP -> OnboardingStep.PERMISSIONS
            OnboardingStep.PERMISSIONS -> OnboardingStep.BACKGROUND_LOCATION
            OnboardingStep.BACKGROUND_LOCATION -> OnboardingStep.BATTERY
            OnboardingStep.BATTERY ->
                if (PermissionManager.canScheduleExactAlarms(context)) OnboardingStep.DONE else OnboardingStep.ALARMS
            OnboardingStep.ALARMS -> OnboardingStep.DONE
            OnboardingStep.DONE -> OnboardingStep.DONE
        }
        savedStateHandle[KEY_STEP] = next
        // The revealed key is only for the backup step: this ViewModel lives as long as the
        // activity, so it would otherwise stay in memory long after onboarding.
        _state.update { it.copy(step = next, showPermissionDeniedError = false, privateKeyHex = "") }
    }

    fun setPermissionDenied(denied: Boolean) {
        _state.value = _state.value.copy(showPermissionDeniedError = denied)
    }

    fun importPrivateKey(privHex: String) {
        if (_state.value.isLoading) return
        val cleaned = privHex.trim().lowercase()
        if (!cleaned.matches(Regex("^[0-9a-f]{64}$"))) {
            _state.value = _state.value.copy(importError = context.getString(com.locapeer.R.string.onboarding_error_key_length))
            return
        }

        try {
            if (!crypto.isValidPrivateKey(crypto.hexToBytes(cleaned))) {
                _state.value = _state.value.copy(importError = context.getString(com.locapeer.R.string.onboarding_error_key_range))
                return
            }
        } catch (_: Exception) {
            _state.value = _state.value.copy(importError = context.getString(com.locapeer.R.string.onboarding_error_hex))
            return
        }

        _state.value = _state.value.copy(isLoading = true, importError = null)
        viewModelScope.launch {
            try {
                keyManager.importPrivateKey(cleaned)
                val pubHex = checkNotNull(keyManager.getPublicKeyHex()?.takeIf { it.isNotBlank() })
                savedStateHandle[KEY_RESTORED] = true
                _state.update {
                    it.copy(
                        publicKeyHex = pubHex,
                        isLoading = false,
                        restoredFromBackup = true,
                        completedImports = it.completedImports + 1
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Whatever identity is stored now is the one in use: a failed import normally
                // leaves the previous key working, and only a missing one should stop onboarding.
                val storedPubHex = keyManager.getPublicKeyHex().orEmpty()
                _state.value = _state.value.copy(
                    publicKeyHex = storedPubHex,
                    isLoading = false,
                    importError = context.getString(com.locapeer.R.string.onboarding_error_import_failed, e.message ?: "")
                )
            }
        }
    }

    fun clearImportError() {
        _state.value = _state.value.copy(importError = null)
    }

    /** Fetches the private key on demand so the backup step can display and copy it. */
    fun revealPrivateKey() {
        if (_state.value.privateKeyHex.isNotEmpty()) return
        viewModelScope.launch {
            try {
                val key = keyManager.exportPrivateKeyHex()
                // Not when the user has moved on meanwhile (see [nextStep]).
                _state.update { if (it.step == OnboardingStep.BACKUP) it.copy(privateKeyHex = key) else it }
            } catch (_: Exception) {
                // Leave it hidden; the user can still back up later from Settings.
            }
        }
    }

    fun complete(onDone: () -> Unit) {
        if (_state.value.isLoading || _state.value.publicKeyHex.isBlank()) return
        val name = _state.value.displayName.trim()
        if (name.isBlank()) {
            // Never a silent no-op on "Finish": return to the step where the name is entered.
            savedStateHandle[KEY_STEP] = OnboardingStep.IDENTITY
            _state.update { it.copy(step = OnboardingStep.IDENTITY) }
            return
        }
        viewModelScope.launch {
            prefs.updateDisplayName(name)
            prefs.setOnboardingComplete(true)
            onDone()
        }
    }
}

/** Longest display name kept; receivers cap names at the same length. */
internal const val MAX_OWN_DISPLAY_NAME_CHARS = 64
