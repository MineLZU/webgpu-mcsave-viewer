package com.nts.viewer.gateway

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/** Frames one connection may queue before it is too far behind to keep a continuous revision. */
const val SEND_QUEUE_FRAMES = 512

/** Bytes one connection may queue; a frame that would cross this is not queued and ends the session. */
const val SEND_QUEUE_BYTES = 8L * 1024 * 1024

/** How long one frame may take to reach the transport before the connection counts as stalled. */
const val SEND_TIMEOUT_MILLIS = 10_000L

/**
 * The frames one connection owes its browser: in order, within a fixed frame and byte budget.
 *
 * [offer] never waits on the transport. It either queues the frame or gives up on the session, so a browser
 * that stops reading costs its own memory and nothing of the world; the producers that fan frames out stay as
 * fast as the world is. Once the queue or the byte budget is exhausted, or a single write stalls, the message
 * sequence can no longer stay continuous - a gap would leave the browser holding a revision the producer has
 * already left behind - so the session ends and the browser is expected to reconnect for a fresh snapshot.
 */
class OutboundQueue(
    frames: Int = SEND_QUEUE_FRAMES,
    private val bytes: Long = SEND_QUEUE_BYTES,
    private val timeoutMillis: Long = SEND_TIMEOUT_MILLIS,
    private val abandon: suspend (reason: String) -> Unit,
) {
    private val queue = Channel<ByteArray>(capacity = frames)
    private val mutex = Mutex()
    private var queuedBytes = 0L

    @Volatile
    var isEnded: Boolean = false
        private set

    /** Queues [frame], or ends the session when it no longer fits. Never suspends on the transport. */
    suspend fun offer(frame: ByteArray) {
        val overflowed = mutex.withLock {
            when {
                isEnded -> return
                queuedBytes + frame.size > bytes || queue.trySend(frame).isFailure -> endLocked()
                else -> {
                    queuedBytes += frame.size
                    false
                }
            }
        }
        if (overflowed) abandon("the browser fell behind; reconnect for a fresh snapshot")
    }

    /** Writes queued frames in order through [write] until the queue ends. */
    suspend fun drain(write: suspend (ByteArray) -> Unit) {
        for (frame in queue) {
            mutex.withLock { queuedBytes -= frame.size }
            val written = withTimeoutOrNull(timeoutMillis) { write(frame) }
            if (written == null) {
                mutex.withLock { endLocked() }
                return abandon("the browser stopped reading; reconnect for a fresh snapshot")
            }
        }
    }

    /** Ends the queue because the session is closing; queued frames are dropped. */
    suspend fun close() {
        mutex.withLock { endLocked() }
    }

    private fun endLocked(): Boolean {
        if (isEnded) return false
        isEnded = true
        queue.close()
        return true
    }
}
