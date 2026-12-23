package com.locapeer.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async

/**
 * Work that must finish once before anything else may run, started in [scope] at construction. If it
 * fails (a settings read hit an I/O error), whoever is waiting gets the error, and the next [await]
 * runs [block] again: a plain `async` would keep the failure, and hand it out until the app restarts.
 */
class RetryingInit(private val scope: CoroutineScope, private val block: suspend () -> Unit) {
    private val lock = Any()
    private var run = scope.async { block() }

    suspend fun await() {
        val current = synchronized(lock) {
            // A deferred that failed counts as cancelled.
            if (run.isCancelled) run = scope.async { block() }
            run
        }
        current.await()
    }
}
