package com.nts.viewer.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Round trips and rejects every bridge message the Fabric mod and the gateway exchange. */
class BridgeCodecTest {
    private fun roundTrip(message: BridgeMessage): BridgeMessage {
        val bytes = BridgeCodec.encode(message)
        val decoded = BridgeCodec.decode(bytes)
        assertContentEquals(bytes, BridgeCodec.encode(decoded), "re-encode differs")
        return decoded
    }

    private val sky = LightLayer.Data(ByteArray(2048) { 0xff.toByte() })
    private val block = LightLayer.Data(ByteArray(2048))

    @Test
    fun helloCarriesTheIdentifiersTheGatewayMaps() {
        val hello = BridgeMessage.Hello(2, "1.21.11", "minecraft:overworld", -64, 384, 29671, listOf("minecraft:plains", "minecraft:desert"))
        assertEquals(hello, roundTrip(hello))
    }

    @Test
    fun dictionaryChunksRoundTrip() {
        val chunk = BridgeMessage.DictionaryChunk(5, 1, byteArrayOf(2, 3, 4))
        val decoded = roundTrip(chunk) as BridgeMessage.DictionaryChunk
        assertEquals(5, decoded.totalBytes)
        assertEquals(1, decoded.offset)
        assertContentEquals(byteArrayOf(2, 3, 4), decoded.data)
    }

    @Test
    fun dictionaryChunkMustStayInBounds() {
        assertFailsWith<ProtocolException.Invalid> { BridgeCodec.encode(BridgeMessage.DictionaryChunk(4, 3, byteArrayOf(1, 2))) }
        assertFailsWith<ProtocolException.Invalid> { BridgeCodec.encode(BridgeMessage.DictionaryChunk(0, 0, byteArrayOf(1))) }
        assertFailsWith<ProtocolException.Invalid> { BridgeCodec.encode(BridgeMessage.DictionaryChunk(BridgeCodec.MAX_DICTIONARY_BYTES + 1, 0, byteArrayOf(1))) }
        assertFailsWith<ProtocolException.Invalid> { BridgeCodec.encode(BridgeMessage.DictionaryChunk(4, 0, ByteArray(0))) }
        // Wire-level: total 5, offset 4, two data bytes -> offset + size exceeds total.
        val bad = byteArrayOf(0x02, 5, 0, 0, 0, 4, 0, 0, 0, 1, 2)
        assertFailsWith<ProtocolException.Invalid> { BridgeCodec.decode(bad) }
    }

    @Test
    fun snapshotRoundTripsBothPalettedForms() {
        val uniform = BridgeMessage.Snapshot(1, 4, -1, 7, 3, Paletted.Single(0), Paletted.Single(9), sky, block)
        assertEquals(uniform, roundTrip(uniform))
        val blocks = Paletted.Indexed(longArrayOf(0, 1, 2), IntArray(4096) { it % 3 })
        val biomes = Paletted.Indexed(longArrayOf(3, 5), IntArray(64) { it % 2 })
        val mixed = BridgeMessage.Snapshot(-3, 4, 5, 9, 4, blocks, biomes, sky, LightLayer.Unknown)
        val decoded = roundTrip(mixed) as BridgeMessage.Snapshot
        assertEquals(blocks, decoded.blocks)
        assertEquals(biomes, decoded.biomes)
        assertEquals(LightLayer.Unknown, decoded.blockLight)
    }

    @Test
    fun deltasAndLightsRoundTrip() {
        val delta = BridgeMessage.Delta(0, 0, 0, 1, 2, listOf(BlockChange(0, 5), BlockChange(4095, 9)))
        assertEquals(delta, roundTrip(delta))
        val light = BridgeMessage.Light(2, 3, 4, 9, sky, block)
        assertEquals(light, roundTrip(light))
    }

    @Test
    fun columnPackingMatchesChunkPosLayout() {
        assertEquals(1, BridgeMessage.columnX(BridgeMessage.packColumn(1, 0)))
        assertEquals(0, BridgeMessage.columnX(BridgeMessage.packColumn(0, 1)))
        assertEquals(1, BridgeMessage.columnZ(BridgeMessage.packColumn(0, 1)))
        assertEquals(-7, BridgeMessage.columnX(BridgeMessage.packColumn(-7, 12)))
        assertEquals(12, BridgeMessage.columnZ(BridgeMessage.packColumn(-7, 12)))
    }

    @Test
    fun watchesAndRequestsRoundTrip() {
        val watches = BridgeMessage.Watches(3, listOf(BridgeMessage.packColumn(1, -2), BridgeMessage.packColumn(5, 6)))
        assertEquals(watches, roundTrip(watches))
        assertEquals(BridgeMessage.SectionRequest(1, -2, 3), roundTrip(BridgeMessage.SectionRequest(1, -2, 3)))
        assertEquals(BridgeMessage.Lifecycle(4, 5, ChunkState.UNLOADED), roundTrip(BridgeMessage.Lifecycle(4, 5, ChunkState.UNLOADED)))
    }

    @Test
    fun oversizedWatchSetIsRejected() {
        val columns = List(BridgeCodec.MAX_WATCHED_COLUMNS + 1) { BridgeMessage.packColumn(it, 0) }
        assertFailsWith<ProtocolException.Invalid> { BridgeCodec.encode(BridgeMessage.Watches(1, columns)) }
    }

    @Test
    fun aTruncatedOrUnknownMessageIsRejected() {
        assertFailsWith<ProtocolException.Truncated> { BridgeCodec.decode(byteArrayOf(0x03, 0, 0, 0, 1)) }
        assertFailsWith<ProtocolException.UnknownMessageType> { BridgeCodec.decode(byteArrayOf(0x7f)) }
    }

    @Test
    fun deltaMustAdvanceItsBase() {
        assertFailsWith<ProtocolException.Invalid> {
            BridgeCodec.encode(BridgeMessage.Delta(0, 0, 0, 5, 5, listOf(BlockChange(0, 1))))
        }
    }
}
