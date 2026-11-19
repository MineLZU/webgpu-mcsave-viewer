package com.nts.viewer.gateway

import com.nts.viewer.protocol.BlockDelta
import com.nts.viewer.protocol.BridgeCodec
import com.nts.viewer.protocol.BridgeMessage
import com.nts.viewer.protocol.ChunkLifecycle
import com.nts.viewer.protocol.ChunkState
import com.nts.viewer.protocol.Dimension
import com.nts.viewer.protocol.LightUpdate
import com.nts.viewer.protocol.Message
import com.nts.viewer.protocol.Paletted
import com.nts.viewer.protocol.ProtocolCodec
import com.nts.viewer.protocol.ProtocolException
import com.nts.viewer.protocol.SectionPos
import com.nts.viewer.protocol.SectionSnapshot
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One connection of the capture mod. The gateway only ever writes to it and closes it; the transport details stay
 * in [Server], so the hub itself can be tested without a socket.
 */
class BridgeLink(
    val name: String,
    private val write: suspend (ByteArray) -> Unit,
    private val closeTransport: suspend (String) -> Unit,
) {
    suspend fun send(message: BridgeMessage) = write(BridgeCodec.encode(message))

    suspend fun close(reason: String) = closeTransport(reason)
}

/**
 * The live world, fed by the Fabric capture mod over `/bridge`. Until a mod connects, and whenever it goes away,
 * the gateway serves [synthetic] so the browser always has something to draw.
 *
 * The hub holds no Section contents. It forwards what the mod sends to the sessions that asked for that Section
 * and asks the mod again whenever a browser needs a Section the mod has not sent yet. A bridge connection replaces
 * any earlier one and restarts every browser session: a snapshot of one source must never be mixed with the
 * revisions of another.
 */
class BridgeHub(private val synthetic: SyntheticWorld, private val content: ReleaseContent) : WorldSource {
    override val dimensions: List<Dimension> get() = synthetic.dimensions

    override val sectionYs: IntRange get() = synthetic.sectionYs

    private data class Section(val x: Int, val y: Int, val z: Int) {
        val column: Long get() = BridgeMessage.packColumn(x, z)
    }

    private class Interest(val dimension: Int, val columns: MutableSet<Long>) {
        val held = HashSet<Section>()
        val waiting = HashSet<Section>()
    }

    private val mutex = Mutex()
    private var link: BridgeLink? = null

    /** Mod registry raw ID to display-dictionary biome index, from the Hello of the current connection. */
    private var biomeMap: IntArray? = null

    private val interests = LinkedHashMap<ViewerSink, Interest>()

    /** Every open browser session, served by [synthetic] or not: a source switch has to end all of them. */
    private val viewers = LinkedHashSet<ViewerSink>()
    private var watchedColumns: Set<Long> = emptySet()
    private var watchGeneration = 0

    /** Returns why the Hello cannot be served, or `null` when the connection is now the live source. */
    suspend fun attach(link: BridgeLink, hello: BridgeMessage.Hello): String? {
        if (hello.blockStateCount != content.blockStateCount.toLong()) {
            return "the mod has ${hello.blockStateCount} block states, the release dictionary has ${content.blockStateCount}"
        }
        if (hello.minY != synthetic.minY || hello.height != synthetic.height) {
            return "the mod world is Y ${hello.minY}..${hello.minY + hello.height}, the release assumes ${synthetic.minY}..${synthetic.minY + synthetic.height}"
        }
        if (hello.dimensionId != synthetic.dimensions.first().id) {
            return "the mod captures ${hello.dimensionId}, the release serves ${synthetic.dimensions.first().id}"
        }
        val byRawId = IntArray(hello.biomeIds.size)
        for (raw in hello.biomeIds.indices) {
            val index = content.biomeIds.indexOf(hello.biomeIds[raw])
            if (index < 0) return "biome ${hello.biomeIds[raw]} is not in the release dictionary"
            byRawId[raw] = index
        }

        var previous: BridgeLink? = null
        var stale: List<ViewerSink> = emptyList()
        mutex.withLock {
            previous = this.link
            this.link = link
            biomeMap = byRawId
            watchedColumns = emptySet()
            watchGeneration = 0
            stale = viewers.toList()
            viewers.clear()
            interests.clear()
        }
        stale.forEach { it.close("the capture mod connected; reload the page") }
        previous?.close("replaced by a newer capture connection")
        return null
    }

    /** Forgets [link] if it is still the current one, ending the sessions that were viewing its world. */
    suspend fun detach(link: BridgeLink) {
        var stale: List<ViewerSink> = emptyList()
        mutex.withLock {
            if (this.link !== link) return@withLock
            this.link = null
            biomeMap = null
            watchedColumns = emptySet()
            watchGeneration = 0
            stale = viewers.toList()
            viewers.clear()
            interests.clear()
        }
        stale.forEach { it.close("the capture mod disconnected") }
    }

    /** Applies one message from the connected mod; a [ProtocolException] means the connection is unusable. */
    suspend fun onMessage(message: BridgeMessage) {
        mutex.withLock {
            val biomeMap = biomeMap ?: throw ProtocolException.Invalid("the mod sent ${message::class.simpleName} before Hello")
            when (message) {
                is BridgeMessage.Snapshot -> snapshot(message, biomeMap)
                is BridgeMessage.Delta -> delta(message)
                is BridgeMessage.Light -> light(message)
                is BridgeMessage.Lifecycle -> lifecycle(message)
                else -> throw ProtocolException.Invalid("the mod sends only Snapshot, Delta, Light and Lifecycle")
            }
        }
    }

    override suspend fun subscribe(sink: ViewerSink, generation: Long, dimension: Int, columns: List<Column>) {
        val online = mutex.withLock {
            viewers.add(sink)
            link != null
        }
        if (!online) return synthetic.subscribe(sink, generation, dimension, columns)
        var problem: String? = null
        mutex.withLock {
            if (link == null) return@withLock
            val interest = interests.getOrPut(sink) { Interest(dimension, HashSet()) }
            val wanted = columns.mapTo(HashSet()) { BridgeMessage.packColumn(it.x, it.z) }
            interest.columns.retainAll(wanted)
            interest.columns.addAll(wanted)
            interest.held.retainAll { it.column in wanted }
            interest.waiting.retainAll { it.column in wanted }
            val union = interests.values.flatMapTo(HashSet()) { it.columns }
            if (union.size > BridgeCodec.MAX_WATCHED_COLUMNS) {
                problem = "the gateway would watch ${union.size} columns, more than ${BridgeCodec.MAX_WATCHED_COLUMNS}"
                return@withLock
            }
            updateWatches()
            for (column in columns) {
                sink.send(ChunkLifecycle(dimension, column.x, column.z, ChunkState.HOT))
                for (sectionY in sectionYs) {
                    val section = Section(column.x, sectionY, column.z)
                    if (section in interest.held || section in interest.waiting) continue
                    interest.waiting.add(section)
                    link?.send(BridgeMessage.SectionRequest(section.x, section.y, section.z))
                }
            }
        }
        problem?.let { sink.close(it) }
    }

    override suspend fun resyncSection(sink: ViewerSink, pos: SectionPos) {
        if (mutex.withLock { link == null }) return synthetic.resyncSection(sink, pos)
        mutex.withLock {
            val interest = interests[sink] ?: return@withLock
            val section = Section(pos.x, pos.y, pos.z)
            if (section in interest.waiting) return@withLock
            interest.waiting.add(section)
            link?.send(BridgeMessage.SectionRequest(section.x, section.y, section.z))
        }
    }

    override suspend fun detach(sink: ViewerSink) {
        mutex.withLock {
            viewers.remove(sink)
            interests.remove(sink)
            updateWatches()
        }
    }

    /** Tells the mod the union of every session's columns; a smaller set stops the deltas of columns nobody sees. */
    private suspend fun updateWatches() {
        val link = link ?: return
        val union = interests.values.flatMapTo(HashSet()) { it.columns }
        if (union == watchedColumns) return
        watchedColumns = union
        link.send(BridgeMessage.Watches(++watchGeneration, union.sorted()))
    }

    private suspend fun snapshot(message: BridgeMessage.Snapshot, biomeMap: IntArray) {
        if (message.y !in sectionYs) throw ProtocolException.Invalid("Section Y ${message.y} is outside $sectionYs")
        for (state in message.blocks.values) {
            if (state < 0 || state >= content.blockStateCount) {
                throw ProtocolException.Invalid("block state $state is outside the release dictionary")
            }
        }
        val biomes = LongArray(ProtocolCodec.BIOME_CELLS) { cell ->
            val raw = message.biomes[cell].toInt()
            if (raw < 0 || raw >= biomeMap.size) throw ProtocolException.Invalid("biome $raw is outside the mod's Hello")
            biomeMap[raw].toLong()
        }
        val section = Section(message.x, message.y, message.z)
        val snapshot = SectionSnapshot(
            pos = SectionPos(0, message.x, message.y, message.z),
            revision = message.revision,
            lightRevision = message.lightRevision,
            blocks = message.blocks,
            biomes = Paletted.fromCells(biomes),
            skyLight = message.skyLight,
            blockLight = message.blockLight,
        )
        for ((sink, interest) in interests) {
            if (section.column !in interest.columns) continue
            interest.waiting.remove(section)
            interest.held.add(section)
            sink.send(snapshot)
        }
    }

    private suspend fun delta(message: BridgeMessage.Delta) {
        val section = Section(message.x, message.y, message.z)
        val delta = BlockDelta(SectionPos(0, message.x, message.y, message.z), message.baseRevision, message.revision, message.changes)
        for ((sink, interest) in interests) {
            if (section.column in interest.columns && section in interest.held) sink.send(delta)
        }
    }

    private suspend fun light(message: BridgeMessage.Light) {
        val section = Section(message.x, message.y, message.z)
        val update = LightUpdate(SectionPos(0, message.x, message.y, message.z), message.lightRevision, message.skyLight, message.blockLight)
        for ((sink, interest) in interests) {
            if (section.column in interest.columns && section in interest.held) sink.send(update)
        }
    }

    private suspend fun lifecycle(message: BridgeMessage.Lifecycle) {
        val column = BridgeMessage.packColumn(message.x, message.z)
        val lifecycle = ChunkLifecycle(0, message.x, message.z, message.state)
        for ((sink, interest) in interests) {
            if (column !in interest.columns) continue
            interest.held.removeAll { it.column == column }
            interest.waiting.removeAll { it.column == column }
            sink.send(lifecycle)
        }
    }
}
