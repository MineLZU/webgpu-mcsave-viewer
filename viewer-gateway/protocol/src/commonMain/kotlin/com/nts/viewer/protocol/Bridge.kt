package com.nts.viewer.protocol

/**
 * One message of the capture bridge: the Fabric mod connects to the gateway and streams what the server
 * actually holds, while the gateway tells it which columns matter. The bridge is internal to this project
 * and never reaches a browser; the browser still sees display-protocol v1 on `/viewer`.
 *
 * Positions are Section or column coordinates without a dimension: the bridge carries one dimension per
 * connection, named by [Hello.dimensionId].
 */
sealed interface BridgeMessage {
    /**
     * One chunk of the capture mod's runtime dictionary JSON. Frames with this tag precede [Hello] on a bridge
     * connection, cover `0 until totalBytes` in order, and all share [totalBytes].
     */
    data class DictionaryChunk(
        val totalBytes: Long,
        val offset: Long,
        val data: ByteArray,
    ) : BridgeMessage

    /** First message of a connection: what this server holds and how to read its identifiers. */
    data class Hello(
        val protocolVersion: Int,
        val gameVersion: String,
        val dimensionId: String,
        val minY: Int,
        val height: Int,
        val blockStateCount: Long,
        /** Biome identifier per registry raw ID, so the gateway can map them to display-dictionary indices. */
        val biomeIds: List<String>,
    ) : BridgeMessage

    /** The authoritative state of one Section at one revision point. */
    data class Snapshot(
        val x: Int,
        val y: Int,
        val z: Int,
        val revision: Long,
        val lightRevision: Long,
        val blocks: Paletted,
        val biomes: Paletted,
        val skyLight: LightLayer,
        val blockLight: LightLayer,
    ) : BridgeMessage

    /** Block changes of one Section since [baseRevision]. */
    data class Delta(
        val x: Int,
        val y: Int,
        val z: Int,
        val baseRevision: Long,
        val revision: Long,
        val changes: List<BlockChange>,
    ) : BridgeMessage

    /** Light of one Section, possibly without any block change. */
    data class Light(
        val x: Int,
        val y: Int,
        val z: Int,
        val lightRevision: Long,
        val skyLight: LightLayer,
        val blockLight: LightLayer,
    ) : BridgeMessage

    /** A watched column became loadable ([ChunkState.HOT]) or went away. */
    data class Lifecycle(val x: Int, val z: Int, val state: ChunkState) : BridgeMessage

    /** Replaces the set of columns the mod tracks; [generation] must increase on every replacement. */
    data class Watches(val generation: Int, val columns: List<Long>) : BridgeMessage

    /** Asks for a fresh [Snapshot] of one Section, for resync or first subscription. */
    data class SectionRequest(val x: Int, val y: Int, val z: Int) : BridgeMessage

    companion object {
        fun packColumn(x: Int, z: Int): Long = (x.toLong() shl 32) or (z.toLong() and 0xffffffffL)
        fun columnX(column: Long): Int = (column shr 32).toInt()
        fun columnZ(column: Long): Int = column.toInt()
    }
}

object BridgeCodec {
    const val PROTOCOL_VERSION: Int = 2
    const val MAX_WATCHED_COLUMNS: Int = 33 * 33
    const val MAX_DICTIONARY_BYTES: Long = 64L * 1024 * 1024

    private const val HELLO = 0x01
    private const val DICTIONARY_CHUNK = 0x02
    private const val SNAPSHOT = 0x03
    private const val DELTA = 0x04
    private const val LIGHT = 0x05
    private const val LIFECYCLE = 0x06
    private const val WATCHES = 0x81
    private const val SECTION_REQUEST = 0x82

    private fun invalid(reason: String): Nothing = throw ProtocolException.Invalid(reason)

    private fun checkDictionaryChunk(totalBytes: Long, offset: Long, size: Int) {
        if (totalBytes < 1 || totalBytes > MAX_DICTIONARY_BYTES) invalid("dictionary size $totalBytes is outside 1..=$MAX_DICTIONARY_BYTES")
        if (offset < 0 || size < 1 || offset + size > totalBytes) invalid("dictionary chunk offset $offset with $size bytes is outside 0..$totalBytes")
    }

    fun encode(message: BridgeMessage): ByteArray {
        val writer = Writer()
        when (message) {
            is BridgeMessage.DictionaryChunk -> {
                checkDictionaryChunk(message.totalBytes, message.offset, message.data.size)
                writer.u8(DICTIONARY_CHUNK)
                writer.u32(message.totalBytes)
                writer.u32(message.offset)
                writer.bytes(message.data)
            }
            is BridgeMessage.Hello -> {
                if (message.protocolVersion != PROTOCOL_VERSION) invalid("bridge version ${message.protocolVersion} is not $PROTOCOL_VERSION")
                if (message.biomeIds.isEmpty() || message.biomeIds.size > 0xffff) invalid("${message.biomeIds.size} biomes is outside 1..=65535")
                writer.u8(HELLO)
                writer.u16(message.protocolVersion)
                writer.string(message.gameVersion)
                writer.string(message.dimensionId)
                writer.i32(message.minY)
                writer.u32(message.height.toLong())
                writer.u32(message.blockStateCount)
                writer.u16(message.biomeIds.size)
                message.biomeIds.forEach(writer::string)
            }
            is BridgeMessage.Snapshot -> {
                writer.u8(SNAPSHOT)
                writer.i32(message.x); writer.i32(message.y); writer.i32(message.z)
                writer.u64(message.revision); writer.u64(message.lightRevision)
                ProtocolCodec.encodePaletted(writer, message.blocks, ProtocolCodec.SECTION_CELLS, "blocks")
                ProtocolCodec.encodePaletted(writer, message.biomes, ProtocolCodec.BIOME_CELLS, "biomes")
                ProtocolCodec.encodeLight(writer, message.skyLight)
                ProtocolCodec.encodeLight(writer, message.blockLight)
            }
            is BridgeMessage.Delta -> {
                val delta = BlockDelta(SectionPos(0, message.x, message.y, message.z), message.baseRevision, message.revision, message.changes)
                ProtocolCodec.checkDelta(delta)
                writer.u8(DELTA)
                writer.i32(message.x); writer.i32(message.y); writer.i32(message.z)
                writer.u64(message.baseRevision); writer.u64(message.revision)
                writer.u16(message.changes.size)
                message.changes.forEach { writer.u16(it.index); writer.u32(it.state) }
            }
            is BridgeMessage.Light -> {
                writer.u8(LIGHT)
                writer.i32(message.x); writer.i32(message.y); writer.i32(message.z)
                writer.u64(message.lightRevision)
                ProtocolCodec.encodeLight(writer, message.skyLight)
                ProtocolCodec.encodeLight(writer, message.blockLight)
            }
            is BridgeMessage.Lifecycle -> {
                writer.u8(LIFECYCLE); writer.i32(message.x); writer.i32(message.z); writer.u8(message.state.ordinal)
            }
            is BridgeMessage.Watches -> {
                if (message.columns.size > MAX_WATCHED_COLUMNS) invalid("${message.columns.size} watched columns is more than $MAX_WATCHED_COLUMNS")
                writer.u8(WATCHES)
                writer.u16(message.generation)
                writer.u32(message.columns.size.toLong())
                message.columns.forEach { writer.i32(BridgeMessage.columnX(it)); writer.i32(BridgeMessage.columnZ(it)) }
            }
            is BridgeMessage.SectionRequest -> {
                writer.u8(SECTION_REQUEST); writer.i32(message.x); writer.i32(message.y); writer.i32(message.z)
            }
        }
        return writer.toByteArray()
    }

    fun decode(bytes: ByteArray): BridgeMessage {
        val reader = Reader(bytes)
        val message = when (val tag = reader.u8()) {
            DICTIONARY_CHUNK -> {
                val totalBytes = reader.u32()
                val offset = reader.u32()
                val data = reader.rest()
                checkDictionaryChunk(totalBytes, offset, data.size)
                BridgeMessage.DictionaryChunk(totalBytes, offset, data)
            }
            HELLO -> {
                val version = reader.u16()
                if (version != PROTOCOL_VERSION) invalid("bridge version $version is not $PROTOCOL_VERSION")
                val gameVersion = reader.string()
                val dimensionId = reader.string()
                val minY = reader.i32()
                val height = reader.u32().toInt()
                val blockStateCount = reader.u32()
                val biomes = List(reader.u16()) { reader.string() }
                BridgeMessage.Hello(version, gameVersion, dimensionId, minY, height, blockStateCount, biomes)
            }
            SNAPSHOT -> BridgeMessage.Snapshot(
                x = reader.i32(), y = reader.i32(), z = reader.i32(),
                revision = reader.u64(), lightRevision = reader.u64(),
                blocks = ProtocolCodec.decodePaletted(reader, ProtocolCodec.SECTION_CELLS, "blocks"),
                biomes = ProtocolCodec.decodePaletted(reader, ProtocolCodec.BIOME_CELLS, "biomes"),
                skyLight = ProtocolCodec.decodeLight(reader),
                blockLight = ProtocolCodec.decodeLight(reader),
            )
            DELTA -> {
                val x = reader.i32(); val y = reader.i32(); val z = reader.i32()
                val base = reader.u64(); val revision = reader.u64()
                val changes = List(reader.u16()) { BlockChange(reader.u16(), reader.u32()) }
                ProtocolCodec.checkDelta(BlockDelta(SectionPos(0, x, y, z), base, revision, changes))
                BridgeMessage.Delta(x, y, z, base, revision, changes)
            }
            LIGHT -> BridgeMessage.Light(
                x = reader.i32(), y = reader.i32(), z = reader.i32(), lightRevision = reader.u64(),
                skyLight = ProtocolCodec.decodeLight(reader), blockLight = ProtocolCodec.decodeLight(reader),
            )
            LIFECYCLE -> BridgeMessage.Lifecycle(
                x = reader.i32(), z = reader.i32(),
                state = ChunkState.entries.getOrNull(reader.u8()) ?: invalid("chunk state is not 0, 1 or 2"),
            )
            WATCHES -> {
                val generation = reader.u16()
                val count = reader.u32()
                if (count > MAX_WATCHED_COLUMNS) invalid("$count watched columns is more than $MAX_WATCHED_COLUMNS")
                BridgeMessage.Watches(generation, List(count.toInt()) { BridgeMessage.packColumn(reader.i32(), reader.i32()) })
            }
            SECTION_REQUEST -> BridgeMessage.SectionRequest(reader.i32(), reader.i32(), reader.i32())
            else -> throw ProtocolException.UnknownMessageType(tag)
        }
        reader.finish()
        return message
    }
}
