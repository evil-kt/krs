@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, kotlin.uuid.ExperimentalUuidApi::class)

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.io.encoding.Base64
import kotlin.time.DurationUnit
import kotlin.time.TestTimeSource
import kotlin.time.toDuration
import kotlin.uuid.Uuid

fun main() {
    val pending = ArrayDeque<Int>()
    pending.addLast(40)
    pending.addLast(1)
    pending.addLast(2)
    pending.subList(1, 2).clear()
    val first = pending.removeFirst()
    println(first + pending.removeLast())

    val started = AtomicBoolean(false)
    println(started.compareAndSet(false, true))
    println(started.compareAndSet(false, true))

    val clock = TestTimeSource()
    val before = clock.markNow()
    clock += 1500.toDuration(DurationUnit.MILLISECONDS)
    println(before.elapsedNow().inWholeMilliseconds)

    val id = Uuid.parse("00112233-4455-6677-8899-aabbccddeeff")
    val encoded = Base64.encode(id.toByteArray(), 0, 16)
    println(encoded)
    println(Uuid.fromByteArray(Base64.decode(encoded, 0, 24)).toString())
}
