package model

import rust.cleanup
import rust.fetch
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private suspend fun inlineResume(n: Int): Int = suspendCoroutine { continuation -> continuation.resume(n) }

suspend fun load(n: Int): Int {
    try {
        if (n < 0) throw IllegalArgumentException("bad")
        return fetch(inlineResume(n))
    } finally {
        cleanup()
    }
}
