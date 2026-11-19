package com.nts.viewer.gateway

import com.nts.viewer.protocol.Dimension
import com.nts.viewer.protocol.Message
import com.nts.viewer.protocol.SectionPos

/** One chunk column, addressed by its block coordinates divided by 16. */
data class Column(val x: Int, val z: Int)

/** One browser connection as far as a [WorldSource] is concerned: send it a message, or end the session. */
interface ViewerSink {
    suspend fun send(message: Message)

    /** Ends the session; the browser must reconnect and start from a new `Hello`. */
    suspend fun close(reason: String)
}

/**
 * The Sections a gateway serves: [SyntheticWorld] while no capture mod is connected, [BridgeHub] once one is.
 * A source may send from its own coroutines, so sessions are addressed through [ViewerSink], never through the
 * socket directly.
 */
interface WorldSource {
    /** Dimensions in the order the browser addresses them; `Hello.dimensions` copies this. */
    val dimensions: List<Dimension>

    /** Every Section Y of a column, lowest first. */
    val sectionYs: IntRange

    /** Replaces [sink]'s interest and starts sending what it needs; later calls carry a higher [generation]. */
    suspend fun subscribe(sink: ViewerSink, generation: Long, dimension: Int, columns: List<Column>)

    /** Sends a fresh snapshot of [pos] because the browser's copy diverged. */
    suspend fun resyncSection(sink: ViewerSink, pos: SectionPos)

    /** Forgets everything held for a session whose socket closed. */
    suspend fun detach(sink: ViewerSink)
}
