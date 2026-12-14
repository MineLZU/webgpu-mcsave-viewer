package com.nts.viewer.gateway

import com.nts.viewer.protocol.BridgeCodec
import com.nts.viewer.protocol.BridgeMessage
import com.nts.viewer.protocol.ProtocolException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Duration.Companion.seconds

/** What one gateway serves: the release export, the terrain source, its bridge, and optionally the web client. */
class GatewayConfig(
    val content: ContentStore,
    val world: WorldSource,
    val bridge: BridgeHub,
    val webDirectory: Path?,
)

private fun contentTypeOf(name: String): ContentType = when (name.substringAfterLast('.', "").lowercase()) {
    "html" -> ContentType.Text.Html
    "js", "mjs" -> ContentType.Application.JavaScript
    "css" -> ContentType.Text.CSS
    "json" -> ContentType.Application.Json
    "wasm" -> ContentType("application", "wasm")
    "png" -> ContentType.Image.PNG
    "svg" -> ContentType.Image.SVG
    else -> ContentType.Application.OctetStream
}

/**
 * `GET /content/{sha256}` serves the dictionary or asset pack by hash, immutable; `/viewer` is the browser's
 * display-protocol WebSocket; `/bridge` carries the capture mod's sections; every other `GET` is a file of the web
 * client, `/` being `index.html`.
 */
fun Application.gateway(config: GatewayConfig) {
    install(WebSockets) {
        // `pingPeriod: Duration` is a JVM-only extension in Ktor 3; common code sets the millisecond field.
        pingPeriodMillis = 20.seconds.inWholeMilliseconds
        maxFrameSize = 1L shl 20
    }
    routing {
        get("/content/{hash}") {
            val contentFile = config.content.file(call.parameters["hash"] ?: "")
                ?: return@get call.respondBytes(ByteArray(0), status = HttpStatusCode.NotFound)
            call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
            call.respondBytes(contentFile.bytes, ContentType.parse(contentFile.contentType))
        }
        webSocket("/viewer") { ViewerSession(this, config).run() }
        webSocket("/bridge") { bridge(config.bridge) }
        get("/{path...}") {
            val segments = call.parameters.getAll("path").orEmpty().filter { it.isNotEmpty() }
            val webDirectory = config.webDirectory
            // Segments arrive percent-decoded, so `..%2F..%2Fx` is one segment holding separators: reject any
            // separator, drive colon or dot segment inside a segment, not only a segment that is exactly `..`.
            val escapes = segments.any { segment ->
                segment == "." || segment == ".." || segment.any { it == '/' || it == '\\' || it == ':' || it == '\u0000' }
            }
            if (webDirectory == null || escapes) {
                return@get call.respondBytes(ByteArray(0), status = HttpStatusCode.NotFound)
            }
            val file = segments.ifEmpty { listOf("index.html") }.fold(webDirectory) { parent, segment -> Path(parent, segment) }
            val metadata = SystemFileSystem.metadataOrNull(file)
            if (metadata == null || !metadata.isRegularFile) {
                return@get call.respondBytes(ByteArray(0), status = HttpStatusCode.NotFound)
            }
            call.respondBytes(file.readBytes(), contentTypeOf(file.name))
        }
    }
}

/**
 * Reads the capture mod until it disconnects: the first frame is a [BridgeMessage.Hello], every later one a
 * Section update. A protocol error, or a Hello whose world or dictionary does not match the release, closes the
 * connection; the gateway falls back to the synthetic world until a mod connects again.
 */
private suspend fun DefaultWebSocketServerSession.bridge(hub: BridgeHub) {
    val link = BridgeLink(
        name = "capture mod",
        write = { bytes -> send(Frame.Binary(true, bytes)) },
        closeTransport = { reason -> close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason.take(120))) },
    )
    try {
        val chunks = ArrayList<ByteArray>()
        var total = -1L
        var received = 0L
        var hello: BridgeMessage.Hello? = null
        while (hello == null) {
            val frame = incoming.receive()
            if (frame !is Frame.Binary) {
                link.close("bridge frames are binary")
                return
            }
            when (val message = BridgeCodec.decode(frame.readBytes())) {
                is BridgeMessage.DictionaryChunk -> {
                    if (total < 0) {
                        total = message.totalBytes
                    } else if (message.totalBytes != total) {
                        link.close("dictionary chunks disagree on the total size")
                        return
                    }
                    if (message.offset != received) {
                        link.close("dictionary chunk at ${message.offset}, expected $received")
                        return
                    }
                    chunks.add(message.data)
                    received += message.data.size
                }
                is BridgeMessage.Hello -> {
                    if (total < 0 || received != total) {
                        link.close("the mod sent $received of $total dictionary bytes before Hello")
                        return
                    }
                    hello = message
                }
                else -> {
                    link.close("a bridge connection starts with dictionary chunks and Hello")
                    return
                }
            }
        }
        val dictionary = ByteArray(received.toInt()).also { bytes ->
            var at = 0
            for (chunk in chunks) {
                chunk.copyInto(bytes, at)
                at += chunk.size
            }
        }
        hub.attach(link, hello, dictionary)?.let { reason ->
            link.close(reason)
            return
        }
        for (frame in incoming) {
            if (frame !is Frame.Binary) {
                link.close("bridge frames are binary")
                return
            }
            hub.onMessage(BridgeCodec.decode(frame.readBytes()))
        }
    } catch (exception: ProtocolException) {
        link.close("bridge protocol error: ${exception.message}")
    } finally {
        hub.detach(link)
    }
}
