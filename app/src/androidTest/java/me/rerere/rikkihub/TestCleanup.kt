package me.rerere.rikkihub

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Keep the first failure and attempt every cleanup, including after a timeout. */
internal suspend fun withTestCleanup(vararg steps: suspend () -> Unit, block: suspend () -> Unit) {
    var failure = runCatching { block() }.exceptionOrNull()
    withContext(NonCancellable) {
        for (step in steps) {
            runCatching { step() }.onFailure { error ->
                failure = failure?.apply { addSuppressed(error) } ?: error
            }
        }
    }
    failure?.let { throw it }
}
