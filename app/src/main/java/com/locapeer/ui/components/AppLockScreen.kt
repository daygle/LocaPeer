package com.locapeer.ui.components

import android.app.Activity
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.locapeer.R

/**
 * Full-app overlay shown while the process is locked. Two paths to unlock:
 *
 * 1. **Auto-prompt** on first composition: if the device can satisfy the prompt
 *    (biometric enrolled OR device credentials set), BiometricPrompt is launched
 *    immediately so the user does not need to tap a button just to reach the prompt.
 * 2. **Manual retry**: a button that re-launches the prompt for users who
 *    dismissed the auto-prompt or returned from the system PIN sheet.
 *
 * NOTE: the prompt requires a [FragmentActivity] host. The LocaPeer [MainActivity]
 * extends [androidx.appcompat.app.AppCompatActivity] which is a FragmentActivity, so
 * the `LocalContext.current` cast below is safe; a future app-side switch to plain
 * ComponentActivity would also need to convert the host to FragmentActivity.
 */
@Composable
fun AppLockScreen(
    keyManager: com.locapeer.crypto.KeyManager,
    onUnlocked: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    // Deliberately activity-local, not rememberSaveable: prompt() is the only place that
    // registers the BiometricPrompt callback, and AndroidX requires a fresh callback after an
    // activity recreation (a rotation while the prompt is up). Restoring "already attempted"
    // would leave the surviving prompt without a callback, so its success would not unlock.
    var authAttempted by remember { mutableStateOf(false) }
    var lastError by remember { mutableStateOf<String?>(null) }
    // No enrolled biometric AND no device PIN/pattern/password means BiometricPrompt has
    // nothing to check, so the auto-prompt never fires and the unlock button would only
    // error. Detect it up front to show an actionable message instead of a silent
    // dead-end (the user removed their screen lock after enabling app-lock).
    // canAuthenticate() is a binder call: ask once per host activity and again on each resume
    // (the user may just have set a screen lock in the system settings), not on every
    // recomposition (the lock screen recomposes on every biometric error message).
    var canAuth by remember(activity) { mutableStateOf(activity != null && canAuthenticate(activity)) }
    LifecycleResumeEffect(activity) {
        canAuth = activity != null && canAuthenticate(activity)
        onPauseOrDispose {}
    }
    val noCredential = activity != null && !canAuth

    // Auto-attempt once, as soon as the device *can* authenticate - the
    // visible button is only a retry affordance, since most unlocks should be one tap.
    // Keyed on canAuth and guarded inside: keying on authAttempted cancelled and restarted the
    // effect on the very state write it makes, so any suspension before prompt() would have
    // silently dropped the automatic prompt.
    LaunchedEffect(canAuth) {
        if (!authAttempted && canAuth) {
            authAttempted = true
            activity?.let { prompt(it, keyManager, onUnlocked) { msg -> lastError = msg } }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    stringResource(R.string.app_lock_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    stringResource(R.string.app_lock_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                lastError?.let { err ->
                    Text(
                        err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.height(8.dp))

                if (noCredential) {
                    // No screen lock on the device: the prompt can't run. Tell the user how
                    // to recover rather than leaving them on a dead button.
                    Text(
                        stringResource(R.string.app_lock_no_credential),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                } else if (activity != null) {
                    Button(
                        onClick = { prompt(activity, keyManager, onUnlocked) { msg -> lastError = msg } },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Fingerprint, contentDescription = null,
                             modifier = Modifier.size(20.dp))
                        Text(
                            stringResource(R.string.app_lock_unlock),
                            modifier = Modifier.padding(start = 8.dp),
                            fontWeight = FontWeight.Medium
                        )
                    }
                } else {
                    // The host Activity is not a FragmentActivity. Without one the
                    // BiometricPrompt cannot be shown; fall back to tapping into the
                    // flagged error so the user is not stuck on a non-functional
                    // overlay.
                    Text(
                        stringResource(R.string.app_lock_activity_unsupported),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

}

/**
 * Android 11 (API 30) is the first release where a device PIN/pattern/password can authorise
 * a per-use Keystore key, so only there is the unlock bound to a CryptoObject. Earlier
 * releases reject a CryptoObject alongside device credentials (and BIOMETRIC_STRONG plus
 * DEVICE_CREDENTIAL entirely on API 28-29), so they use the plain prompt.
 */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
private val cryptoBoundUnlock = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

private val allowedAuthenticators =
    if (cryptoBoundUnlock) BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    else BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL

/** True when the device can satisfy BiometricPrompt with [allowedAuthenticators]. */
private fun canAuthenticate(activity: Activity): Boolean =
    BiometricManager.from(activity).canAuthenticate(allowedAuthenticators) == BiometricManager.BIOMETRIC_SUCCESS

/** Launch the prompt and dispatch the result to [onUnlocked] / [onError]. */
private fun prompt(
    activity: FragmentActivity,
    keyManager: com.locapeer.crypto.KeyManager,
    onUnlocked: () -> Unit,
    onError: (String) -> Unit
) {
    val executor = ContextCompat.getMainExecutor(activity)
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            if (!cryptoBoundUnlock) {
                onUnlocked()
            } else if (keyManager.verifyAppLockCryptoObject(result.cryptoObject)) {
                // The success callback alone is not proof: unlock only once the Keystore
                // has let us use the key that this authentication was bound to.
                onUnlocked()
            } else {
                onError(activity.getString(R.string.app_lock_crypto_failed))
            }
        }
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            // ERROR_USER_CANCELED / NEGATIVE_BUTTON fire when the user dismisses the
            // prompt; we deliberately do NOT surface those as errors since the retry
            // button on the AppLockScreen covers that case.
            if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                errorCode == BiometricPrompt.ERROR_CANCELED) return
            onError(errString.toString())
        }
        override fun onAuthenticationFailed() {
            // Fingerprint didn't match - leave the prompt up so the user can retry
            // without re-launching it. We don't surface this as an error either; it's
            // a normal flow during the prompt.
        }
    }
    val prompt = BiometricPrompt(activity, executor, callback)
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(activity.getString(R.string.app_lock_prompt_title))
        .setSubtitle(activity.getString(R.string.app_lock_prompt_subtitle))
        .setAllowedAuthenticators(allowedAuthenticators)
        // Require explicit user confirmation (e.g. a button tap) after successful
        // biometric recognition. This prevents accidental unlocks and satisfies
        // security scanners that flag auto-unlocking.
        .setConfirmationRequired(true)
        .build()

    // Spelled out (not cryptoBoundUnlock) so lint's API check sees the guard.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
        prompt.authenticate(info)
        return
    }
    val cryptoObject = keyManager.getAppLockCryptoObject()
    if (cryptoObject != null) {
        prompt.authenticate(info, cryptoObject)
    } else {
        onError(activity.getString(R.string.app_lock_crypto_failed))
    }
}
