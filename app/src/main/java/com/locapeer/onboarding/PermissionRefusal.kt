package com.locapeer.onboarding

import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat

/** No one reads and closes a dialog this fast after tapping the button that opens it. */
private const val AUTOMATIC_ANSWER_MS = 600L

/**
 * Tells a refusal by Android from one by the user. Once a permission is refused for good, Android
 * answers for the user without a dialog, and only the app's settings can allow it. It doesn't say
 * so: neither does it ask for a rationale ([needsRationale]) after someone closes the very first
 * dialog. The two differ in how long the answer took.
 */
internal class PermissionRefusal(private val needsRationale: () -> Boolean, private val now: () -> Long) {
    private var rationaleBefore = false
    private var askedAt: Long? = null
    private var unclearBefore = false

    /** Asking again would show no dialog. */
    var isForGood by mutableStateOf(false)
        private set

    /** Call right before each request. */
    fun onAsk() {
        rationaleBefore = needsRationale()
        askedAt = now()
    }

    /** Call when a request was refused. True if the user saw no dialog and needs the settings. */
    fun onRefused(): Boolean {
        val rationaleAfter = needsRationale()
        val unclear = !rationaleBefore && !rationaleAfter
        val fast = askedAt?.let { now() - it < AUTOMATIC_ANSWER_MS } == true
        // On a slow phone Android's own answer may take longer: the second one in a row counts.
        val automatic = unclear && (fast || unclearBefore)
        unclearBefore = unclear
        isForGood = automatic || (rationaleBefore && !rationaleAfter)
        return automatic
    }
}

@Composable
internal fun rememberPermissionRefusal(permission: String): PermissionRefusal {
    val activity = LocalActivity.current
    return remember(activity, permission) {
        PermissionRefusal(
            needsRationale = {
                activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
            },
            now = SystemClock::elapsedRealtime
        )
    }
}
