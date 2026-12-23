package com.locapeer.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

/**
 * The current time in epoch seconds, updated each second until [endsAt] has passed. It stands
 * still while nothing is counting down, because each tick recomposes the caller.
 */
@Composable
internal fun rememberCountdownSeconds(endsAt: Long?): Long {
    var nowSec by remember { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    LaunchedEffect(endsAt) {
        if (endsAt == null) return@LaunchedEffect
        while (true) {
            nowSec = System.currentTimeMillis() / 1000L
            if (nowSec >= endsAt) break
            delay(1.seconds)
        }
    }
    return nowSec
}
