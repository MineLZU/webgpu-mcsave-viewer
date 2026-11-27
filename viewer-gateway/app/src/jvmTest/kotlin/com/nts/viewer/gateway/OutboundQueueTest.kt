package com.nts.viewer.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The per-connection backpressure rules: frames keep their order, a slow transport costs only its own queue,
 * and the queue ends the session instead of leaving a gap in the message sequence.
 */
class OutboundQueueTest {
    private val reasons = mutableListOf<String>()

    private fun queue(frames: Int = 4, bytes: Long = 1024, timeoutMillis: Long = 50) =
        OutboundQueue(frames, bytes, timeoutMillis) { reasons.add(it) }

    @Test
    fun framesAreWrittenInTheOrderTheyWereOffered() = runBlocking {
        val queue = queue()
        val written = mutableListOf<String>()
        val drained = launch { queue.drain { written.add(String(it)) } }
        repeat(4) { index -> queue.offer("frame $index".encodeToByteArray()) }
        queue.close()
        drained.join()
        assertEquals(listOf("frame 0", "frame 1", "frame 2", "frame 3"), written)
        assertEquals(emptyList(), reasons)
    }

    @Test
    fun aQueueThatOverflowsEndsTheSessionInsteadOfDroppingOneFrame() = runBlocking {
        val queue = queue(frames = 2)
        queue.offer("one".encodeToByteArray())
        queue.offer("two".encodeToByteArray())
        assertEquals(emptyList(), reasons)
        queue.offer("three".encodeToByteArray())
        assertEquals(listOf("the browser fell behind; reconnect for a fresh snapshot"), reasons)
        assertTrue(queue.isEnded)

        // A session that has ended silently drops later frames: they belong to a revision nobody will see.
        queue.offer("four".encodeToByteArray())
        assertEquals(1, reasons.size)
    }

    @Test
    fun theByteBudgetEndsTheSessionBeforeTheFrameCountWould() = runBlocking {
        val queue = queue(frames = 16, bytes = 12)
        queue.offer(ByteArray(8))
        queue.offer(ByteArray(5))
        assertEquals(listOf("the browser fell behind; reconnect for a fresh snapshot"), reasons)
    }

    @Test
    fun aWriteThatStallsEndsTheSessionWithoutBlockingTheOfferingSide() = runBlocking {
        val queue = queue(frames = 8, timeoutMillis = 20)
        val blocked = CompletableDeferred<Unit>()
        val drained = launch {
            queue.drain {
                blocked.complete(Unit)
                // Long past the timeout, and never finishes on its own: the queue has to give up.
                CompletableDeferred<Unit>().await()
            }
        }
        // Offering does not wait for the transport, so it returns while the write is still stuck.
        withTimeout(1_000) { queue.offer("first".encodeToByteArray()) }
        blocked.await()
        withTimeout(1_000) { drained.join() }
        assertEquals(listOf("the browser stopped reading; reconnect for a fresh snapshot"), reasons)
        assertTrue(queue.isEnded)
    }

    @Test
    fun aClosedQueueReleasesItsWriter() = runBlocking {
        val queue = queue()
        var written = 0
        val drained = launch {
            queue.drain {
                written += 1
            }
        }
        queue.offer(ByteArray(1))
        queue.close()
        withTimeout(1_000) { drained.join() }
        assertEquals(1, written)
        assertTrue(queue.isEnded)
        assertNull(reasons.singleOrNull())
    }

    @Test
    fun anEndedQueueStaysEndedWhenClosedAgain() = runBlocking {
        val queue = queue(frames = 1)
        queue.offer(ByteArray(1))
        queue.offer(ByteArray(1))
        assertEquals(1, reasons.size)
        queue.close()
        queue.close()
        assertEquals(1, reasons.size)
        assertFalse(queue.isEnded.not())
        yield()
    }
}
