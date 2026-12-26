package com.locapeer.util

import android.content.BroadcastReceiver
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-lifetime scope for singletons' background work. A bare
 * `CoroutineScope(SupervisorJob() + ...)` hands any uncaught exception to the thread's default
 * handler, which crashes the whole app - so one malformed relay event, a transient Keystore
 * error or a failed DB write in fire-and-forget work took the process down. This scope logs
 * the failure under [tag] instead; the SupervisorJob keeps sibling coroutines running.
 */
fun backgroundScope(tag: String, dispatcher: CoroutineDispatcher = Dispatchers.IO): CoroutineScope =
    CoroutineScope(
        SupervisorJob() + dispatcher +
            CoroutineExceptionHandler { _, e -> Log.e(tag, "Uncaught background failure", e) }
    )

/**
 * Reads on after a failure, such as a database query that threw. Without this, a singleton that
 * collects a query for the life of the process stops seeing changes until the app is restarted.
 */
fun <T> Flow<T>.retryOnFailure(tag: String, delayMs: Long = 5_000L): Flow<T> = retryWhen { cause, _ ->
    if (cause !is Exception) return@retryWhen false
    Log.w(tag, "Read failed, trying again", cause)
    delay(delayMs)
    true
}

/**
 * Runs [block] off the main thread for the duration of one broadcast, via [BroadcastReceiver.goAsync].
 *
 * The broadcast is finished only after [block] returns, so anything user-visible (a toast) must be
 * awaited inside it with `withContext(Dispatchers.Main)`, never launched as a child: a child still
 * running at `finish()` belongs to a receiver the system may already have torn down. A failure is
 * logged under [tag] rather than crashing the process, and the scope is cancelled afterwards so
 * nothing outlives the broadcast.
 */
fun BroadcastReceiver.launchForBroadcast(tag: String, block: suspend CoroutineScope.() -> Unit) {
    val pendingResult = goAsync()
    val scope = backgroundScope(tag)
    scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Broadcast handling failed", e)
        } finally {
            pendingResult.finish()
            scope.cancel()
        }
    }
}

/**
 * Launches [block] in [viewModelScope] but lets it run to the end even if the ViewModel is
 * cleared meanwhile. Use it for an action whose screen navigates away right after starting it
 * (delete, leave, save): popping the screen clears its ViewModel and cancels [viewModelScope]
 * once the exit transition ends - at once with system animations off - which could stop a
 * deletion or a per-member notice half-way. Only for bounded work: nothing in [block] can be
 * cancelled once it starts.
 *
 * A failure is logged, as in [backgroundScope]: [viewModelScope] has no handler, so a failed
 * database write or a Keystore error in any of these actions crashed the app.
 */
fun ViewModel.launchToCompletion(block: suspend CoroutineScope.() -> Unit): Job =
    viewModelScope.launch {
        try {
            withContext(NonCancellable, block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(this@launchToCompletion.javaClass.simpleName, "Action failed", e)
        }
    }
