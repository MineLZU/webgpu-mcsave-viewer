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

/** Default world height when no synthetic world exists to take it from: the vanilla overworld. */
private const val DEFAULT_MIN_Y = -64
private const val DEFAULT_HEIGHT = 384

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
 *
 * State and deliveries are separated on purpose. [mutex] guards what each session has been promised and decides
 * who receives what; the messages are then handed to the sessions after it is released, so a session that cannot
 * keep up costs its own queue and never stalls the mod's reader or another session. Deliveries are serialised by
 * [outbox] so that two sessions, or a subscription racing a delta, cannot interleave their frames.
 */
class BridgeHub(private val synthetic: SyntheticWorld?, private val content: ContentStore) : WorldSource {
    private val minY = synthetic?.minY ?: DEFAULT_MIN_Y
    private val height = synthetic?.height ?: DEFAULT_HEIGHT

    override val dimensions: List<Dimension> = synthetic?.dimensions
        ?: listOf(Dimension("minecraft:overworld", DEFAULT_MIN_Y, DEFAULT_HEIGHT.toLong()))

    override val sectionYs: IntRange get() = synthetic?.sectionYs ?: (minY / 16 until (minY + height) / 16)

    private data class Section(val x: Int, val y: Int, val z: Int) {
        val column: Long get() = BridgeMessage.packColumn(x, z)
    }

    private class Interest(val dimension: Int, val columns: MutableSet<Long>) {
        val held = HashSet<Section>()
        val waiting = HashSet<Section>()
    }

    /** What one state change owes, delivered once [mutex] is released. */
    private class Deliveries {
        val messages = ArrayList<Pair<ViewerSink, Message>>(4)
        val bridge = ArrayList<Pair<BridgeLink, BridgeMessage>>(2)

        fun add(sink: ViewerSink, message: Message) {
            messages.add(sink to message)
        }

        fun add(link: BridgeLink, message: BridgeMessage) {
            bridge.add(link to message)
        }

        val isEmpty: Boolean get() = messages.isEmpty() && bridge.isEmpty()
    }

    private val mutex = Mutex()

    /** Serialises delivery so each session sees the frames of one change before those of the next. */
    private val outbox = Mutex()

    private var link: BridgeLink? = null

    /** Mod registry raw ID to display-dictionary biome index, from the Hello of the current connection. */
    private var biomeMap: IntArray? = null

    /** The block state count of the dictionary the current connection installed. */
    private var stateCount: Int = 0

    private val interests = LinkedHashMap<ViewerSink, Interest>()

    /** Every open browser session, served by [synthetic] or not: a source switch has to end all of them. */
    private val viewers = LinkedHashSet<ViewerSink>()
    private var watchedColumns: Set<Long> = emptySet()
    private var watchGeneration = 0

    /**
     * Validates the mod's dictionary and Hello and makes the connection the live source. Returns why it cannot be
     * served, or `null` when the dictionary is installed and the connection is now the live source.
     */
    suspend fun attach(link: BridgeLink, hello: BridgeMessage.Hello, dictionaryBytes: ByteArray): String? {
        if (hello.protocolVersion != BridgeCodec.PROTOCOL_VERSION) {
            return "the mod speaks bridge protocol ${hello.protocolVersion}, the gateway speaks ${BridgeCodec.PROTOCOL_VERSION}"
        }
        if (hello.gameVersion != content.gameVersion) {
            return "the mod runs ${hello.gameVersion}, the release assets are for ${content.gameVersion}"
        }
        val dictionary = try {
            DictionaryContent(
                ContentFile(dictionaryBytes, sha256Hex(dictionaryBytes), "application/json"),
            )
        } catch (exception: Exception) {
            return "the mod dictionary is invalid: ${exception.message}"
        }
        if (dictionary.gameVersion != hello.gameVersion) {
            return "the mod dictionary is for ${dictionary.gameVersion}, the mod runs ${hello.gameVersion}"
        }
        if (hello.blockStateCount != dictionary.blockStateCount.toLong()) {
            return "the mod Hello has ${hello.blockStateCount} block states, its dictionary has ${dictionary.blockStateCount}"
        }
        if (hello.minY != minY || hello.height != height) {
            return "the mod world is Y ${hello.minY}..${hello.minY + hello.height}, the gateway assumes ${minY}..${minY + height}"
        }
        if (hello.dimensionId != dimensions.first().id) {
            return "the mod captures ${hello.dimensionId}, the release serves ${dimensions.first().id}"
        }
        val byRawId = IntArray(hello.biomeIds.size)
        for (raw in hello.biomeIds.indices) {
            val index = dictionary.biomeIds.indexOf(hello.biomeIds[raw])
            if (index < 0) return "biome ${hello.biomeIds[raw]} is not in the mod dictionary"
            byRawId[raw] = index
        }

        var previous: BridgeLink? = null
        var stale: List<ViewerSink> = emptyList()
        mutex.withLock {
            content.install(dictionary)
            previous = this.link
            this.link = link
            biomeMap = byRawId
            stateCount = dictionary.blockStateCount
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
            stateCount = 0
            content.restoreBase()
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
        val deliveries = Deliveries()
        mutex.withLock {
            val biomeMap = biomeMap ?: throw ProtocolException.Invalid("the mod sent ${message::class.simpleName} before Hello")
            when (message) {
                is BridgeMessage.Snapshot -> snapshot(message, biomeMap, deliveries)
                is BridgeMessage.Delta -> delta(message, deliveries)
                is BridgeMessage.Light -> light(message, deliveries)
                is BridgeMessage.Lifecycle -> lifecycle(message, deliveries)
                else -> throw ProtocolException.Invalid("the mod sends only Snapshot, Delta, Light and Lifecycle")
            }
        }
        deliver(deliveries)
    }

    override suspend fun subscribe(sink: ViewerSink, generation: Long, dimension: Int, columns: List<Column>) {
        val online = mutex.withLock {
            viewers.add(sink)
            link != null
        }
        if (!online) {
            val fallback = synthetic
            if (fallback != null) return fallback.subscribe(sink, generation, dimension, columns)
            sink.close("the gateway has no dictionary until a capture mod connects")
            return
        }
        var problem: String? = null
        val deliveries = Deliveries()
        mutex.withLock {
            val link = link ?: return@withLock
            val interest = interests.getOrPut(sink) { Interest(dimension, HashSet()) }
            val wanted = columns.mapTo(HashSet()) { BridgeMessage.packColumn(it.x, it.z) }
            // A column that leaves the interest is dropped here and nowhere else: the browser owns what it keeps.
            interest.columns.retainAll(wanted)
            interest.columns.addAll(wanted)
            interest.held.retainAll { it.column in wanted }
            interest.waiting.retainAll { it.column in wanted }
            val union = interests.values.flatMapTo(HashSet()) { it.columns }
            if (union.size > BridgeCodec.MAX_WATCHED_COLUMNS) {
                problem = "the gateway would watch ${union.size} columns, more than ${BridgeCodec.MAX_WATCHED_COLUMNS}"
                return@withLock
            }
            updateWatches(deliveries)
            for (column in columns) {
                deliveries.add(sink, ChunkLifecycle(dimension, column.x, column.z, ChunkState.HOT))
                for (sectionY in sectionYs) {
                    val section = Section(column.x, sectionY, column.z)
                    if (section in interest.held || section in interest.waiting) continue
                    interest.waiting.add(section)
                    deliveries.add(link, BridgeMessage.SectionRequest(section.x, section.y, section.z))
                }
            }
        }
        deliver(deliveries)
        problem?.let { sink.close(it) }
    }

    override suspend fun resyncSection(sink: ViewerSink, pos: SectionPos) {
        if (mutex.withLock { link == null }) {
            synthetic?.resyncSection(sink, pos)
            return
        }
        val deliveries = mutex.withLock {
            val interest = interests[sink] ?: return
            val section = Section(pos.x, pos.y, pos.z)
            if (section in interest.waiting) return
            val link = link ?: return
            interest.waiting.add(section)
            Deliveries().also { it.add(link, BridgeMessage.SectionRequest(section.x, section.y, section.z)) }
        }
        deliver(deliveries)
    }

    override suspend fun detach(sink: ViewerSink) {
        val deliveries = Deliveries()
        mutex.withLock {
            viewers.remove(sink)
            interests.remove(sink)
            updateWatches(deliveries)
        }
        deliver(deliveries)
    }

    /** Tells the mod the union of every session's columns; a smaller set stops the deltas of columns nobody sees. */
    private fun updateWatches(deliveries: Deliveries) {
        val link = link ?: return
        val union = interests.values.flatMapTo(HashSet()) { it.columns }
        if (union == watchedColumns) return
        watchedColumns = union
        deliveries.add(link, BridgeMessage.Watches(++watchGeneration, union.sorted()))
    }

    /**
     * Hands everything one change produced to its recipients. The mod is written first: its queue holds what the
     * browser will be asked for next, and only the mod's own reader ever waits on it. Sessions then send in a fixed
     * order, so no session can be starved and none of this runs under [mutex].
     */
    private suspend fun deliver(deliveries: Deliveries) {
        if (deliveries.isEmpty) return
        outbox.withLock {
            for ((link, message) in deliveries.bridge) link.send(message)
            for ((sink, message) in deliveries.messages) sink.send(message)
        }
    }

    private fun snapshot(message: BridgeMessage.Snapshot, biomeMap: IntArray, deliveries: Deliveries) {
        if (message.y !in sectionYs) throw ProtocolException.Invalid("Section Y ${message.y} is outside $sectionYs")
        for (state in message.blocks.values) {
            if (state < 0 || state >= stateCount) {
                throw ProtocolException.Invalid("block state $state is outside the mod dictionary ($stateCount states)")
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
            deliveries.add(sink, snapshot)
        }
    }

    private fun delta(message: BridgeMessage.Delta, deliveries: Deliveries) {
        val section = Section(message.x, message.y, message.z)
        val delta = BlockDelta(SectionPos(0, message.x, message.y, message.z), message.baseRevision, message.revision, message.changes)
        for ((sink, interest) in interests) {
            if (section.column in interest.columns && section in interest.held) deliveries.add(sink, delta)
        }
    }

    private fun light(message: BridgeMessage.Light, deliveries: Deliveries) {
        val section = Section(message.x, message.y, message.z)
        val update = LightUpdate(SectionPos(0, message.x, message.y, message.z), message.lightRevision, message.skyLight, message.blockLight)
        for ((sink, interest) in interests) {
            if (section.column in interest.columns && section in interest.held) deliveries.add(sink, update)
        }
    }

    private fun lifecycle(message: BridgeMessage.Lifecycle, deliveries: Deliveries) {
        val column = BridgeMessage.packColumn(message.x, message.z)
        val lifecycle = ChunkLifecycle(0, message.x, message.z, message.state)
        for ((sink, interest) in interests) {
            if (column !in interest.columns) continue
            interest.held.removeAll { it.column == column }
            interest.waiting.removeAll { it.column == column }
            deliveries.add(sink, lifecycle)
        }
    }
}
