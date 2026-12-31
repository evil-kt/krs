// JVM reference for the same cooperative cancellation policy, using Kotlin continuations.
package krs.concurrent

import kotlin.coroutines.*
import kotlin.coroutines.cancellation.CancellationException

private var next: Continuation<Unit>? = null

suspend fun yieldNow() = suspendCoroutine<Unit> { next = it }

fun runTask(cancelAfter: Int, block: suspend () -> Unit): Boolean {
    if (cancelAfter == 0) return false
    var done: Result<Unit>? = null
    block.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) { done = result }
    })
    var stops = 0
    while (done == null) {
        val saved = checkNotNull(next)
        next = null
        stops++
        if (cancelAfter in 1..stops) saved.resumeWithException(CancellationException("Cancelled"))
        else saved.resume(Unit)
    }
    val result = checkNotNull(done)
    if (result.exceptionOrNull() is CancellationException) return false
    result.getOrThrow()
    return true
}
