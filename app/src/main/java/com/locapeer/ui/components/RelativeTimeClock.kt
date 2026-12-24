package com.locapeer.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** How often a relative-time label is refreshed: well inside the one-minute steps it shows. */
private const val RELATIVE_TIME_REFRESH_MS = 30_000L

/**
 * The current time, refreshed every [RELATIVE_TIME_REFRESH_MS] while the caller is
 * on screen, and at once when it comes back.
 *
 * A "Last seen just now" label is otherwise computed once and redrawn only when something else
 * changes, so for a contact who has gone quiet it kept claiming "just now" for as long as the
 * screen stayed open. Reading this state ties the label to the clock. One clock per screen is
 * enough; pass its value down rather than creating one per row.
 */
@Composable
fun rememberRelativeTimeClock(): State<Long> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(System.currentTimeMillis(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(RELATIVE_TIME_REFRESH_MS)
            }
        }
    }
}
