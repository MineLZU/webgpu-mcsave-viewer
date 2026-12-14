package com.nts.viewer.gateway

import com.nts.viewer.protocol.Hello
import com.nts.viewer.protocol.Message
import com.nts.viewer.protocol.ProtocolCodec
import com.nts.viewer.protocol.ProtocolException
import com.nts.viewer.protocol.ResyncRequest
import com.nts.viewer.protocol.SessionBounds
import com.nts.viewer.protocol.Subscribe
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.random.Random

/** The largest number of chunk columns one subscription may cover. */
const val MAX_SUBSCRIBED_COLUMNS = 33 * 33

/**
 * One browser connection: sends `Hello`, then hands each `Subscribe` and `ResyncRequest` to the [WorldSource],
 * which sends the actual Sections. Malformed or out-of-session messages close the connection; a client must
 * reconnect and start from a new `Hello`.
 *
 * Every outgoing message is encoded and queued here, then written by this connection's own writer, so a browser
 * that stops reading fills only its own queue: the [WorldSource] never waits on a socket that is not draining.
 * A queue that overflows, or a write that stalls past [SEND_TIMEOUT_MILLIS], can no longer keep the message
 * sequence continuous, so the connection is closed for a fresh `Hello` rather than left with a gap.
 */
class ViewerSession(private val socket: DefaultWebSocketServerSession, private val config: GatewayConfig) : ViewerSink {
    private var subscription: Subscribe? = null

    private val outbound = OutboundQueue { reason ->
        withTimeoutOrNull(2_000) { closeWith(CloseReason.Codes.GOING_AWAY, reason) }
    }

    override suspend fun send(message: Message) = outbound.offer(ProtocolCodec.encode(message))

    override suspend fun close(reason: String) = closeWith(CloseReason.Codes.GOING_AWAY, reason)

    private suspend fun closeWith(code: CloseReason.Codes, reason: String) =
        socket.close(CloseReason(code, reason.take(120)))

    suspend fun run() {
        val writer = socket.launch { outbound.drain { socket.send(Frame.Binary(true, it)) } }
        try {
            // The dictionary in effect is fixed for this session: the hash sent in Hello names exactly the file
            // whose counts below are used, even if a mod replaces the dictionary a moment later.
            val dictionary = config.content.current()
            if (dictionary == null) {
                return closeWith(CloseReason.Codes.GOING_AWAY, "no dictionary yet; waiting for a capture mod")
            }
            val hello = Hello(
                protocolVersion = ProtocolCodec.PROTOCOL_VERSION,
                sessionId = Random.nextLong(),
                gameVersion = dictionary.gameVersion ?: config.content.gameVersion,
                dictionaryHash = dictionary.file.sha256.hexToByteArray(),
                assetsHash = config.content.assets.sha256.hexToByteArray(),
                blockStateCount = dictionary.blockStateCount.toLong(),
                biomeCount = dictionary.biomeIds.size.toLong(),
                dimensions = config.world.dimensions,
            )
            val bounds = SessionBounds(hello)
            send(hello)
            for (frame in socket.incoming) {
                if (frame !is Frame.Binary) {
                    return closeWith(CloseReason.Codes.CANNOT_ACCEPT, "display protocol frames are binary")
                }
                val message = try {
                    ProtocolCodec.decode(frame.readBytes()).also(bounds::check)
                } catch (exception: ProtocolException) {
                    return closeWith(CloseReason.Codes.PROTOCOL_ERROR, exception.message.orEmpty())
                }
                when (message) {
                    is Subscribe -> subscribe(message)
                    is ResyncRequest.Subscription -> subscription?.takeIf { it.generation == message.generation }
                        ?.let { config.world.subscribe(this, it.generation, it.dimension, columnsOf(it)) }
                    is ResyncRequest.Section -> config.world.resyncSection(this, message.pos)
                    else -> return closeWith(CloseReason.Codes.CANNOT_ACCEPT, "a browser sends only Subscribe and ResyncRequest")
                }
            }
        } finally {
            outbound.close()
            writer.cancel()
            config.world.detach(this)
        }
    }

    /**
     * Replaces the interest. Columns that leave it get no message: the browser owns eviction of what it no longer
     * asks for. A request covering more than [MAX_SUBSCRIBED_COLUMNS] closes the connection.
     */
    private suspend fun subscribe(subscribe: Subscribe) {
        val columns = subscribe.ranges.sumOf { (it.maxX - it.minX + 1).toLong() * (it.maxZ - it.minZ + 1) }
        if (columns > MAX_SUBSCRIBED_COLUMNS) {
            return closeWith(CloseReason.Codes.CANNOT_ACCEPT, "subscription of $columns columns exceeds $MAX_SUBSCRIBED_COLUMNS")
        }
        val previous = subscription
        if (previous != null && subscribe.generation.toUInt() <= previous.generation.toUInt()) return
        subscription = subscribe
        config.world.subscribe(this, subscribe.generation, subscribe.dimension, columnsOf(subscribe))
    }

    /** Every column of [subscribe], nearest to the range centres first, so the view fills from the middle. */
    private fun columnsOf(subscribe: Subscribe): List<Column> = subscribe.ranges.flatMap { range ->
        val centreX = (range.minX + range.maxX) / 2
        val centreZ = (range.minZ + range.maxZ) / 2
        (range.minX..range.maxX).flatMap { x ->
            (range.minZ..range.maxZ).map { z -> Column(x, z) to maxOf(abs(x - centreX), abs(z - centreZ)) }
        }
    }.distinctBy { it.first }.sortedBy { it.second }.map { it.first }
}
