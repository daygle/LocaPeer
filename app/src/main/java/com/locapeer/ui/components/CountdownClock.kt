package com.locapeer.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

/**
 * The current time in epoch seconds, updated each second until [endsAt] has passed. It stands
 * still while nothing is counting down or the caller is off screen, because each tick recomposes it.
 */
@Composable
internal fun rememberCountdownSeconds(endsAt: Long?): Long {
    var nowSec by remember { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(endsAt, lifecycle) {
        if (endsAt == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowSec = System.currentTimeMillis() / 1000L
                if (nowSec >= endsAt) break
                delay(1.seconds)
            }
        }
    }
    return nowSec
}
