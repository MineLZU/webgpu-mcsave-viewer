package com.nts.viewer.gateway

import com.nts.viewer.protocol.BlockChange
import com.nts.viewer.protocol.BridgeCodec
import com.nts.viewer.protocol.BridgeMessage
import com.nts.viewer.protocol.ChunkLifecycle
import com.nts.viewer.protocol.ChunkState
import com.nts.viewer.protocol.LightLayer
import com.nts.viewer.protocol.LightUpdate
import com.nts.viewer.protocol.Message
import com.nts.viewer.protocol.Paletted
import com.nts.viewer.protocol.ProtocolException
import com.nts.viewer.protocol.SectionSnapshot
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** The hub's forwarding rules, without a socket: what a browser asks for, and what the mod's messages reach. */
class BridgeHubTest {
    private val dictionary = """
        {"format":1,"game_version":"1.21.11",
         "block_states":[
          ["minecraft:air",{}],
          ["minecraft:bedrock",{}],
          ["minecraft:stone",{}],
          ["minecraft:dirt",{}],
          ["minecraft:grass_block",{"snowy":"false"}],
          ["minecraft:oak_log",{"axis":"y"}],
          ["minecraft:oak_leaves",{"persistent":"true","distance":"1"}]],
         "blocks":{"minecraft:air":0,"minecraft:bedrock":1,"minecraft:stone":2,"minecraft:dirt":3,
                   "minecraft:grass_block":4,"minecraft:oak_log":5,"minecraft:oak_leaves":6},
         "biomes":[{"id":"minecraft:plains"},{"id":"minecraft:forest"}]}
    """.trimIndent()
    private val dictionaryBytes = dictionary.encodeToByteArray()
    private val content = ContentStore(
        ReleaseContent(
            "1.21.11",
            ContentFile(dictionaryBytes, sha256Hex(dictionaryBytes), "application/json"),
            ContentFile(ByteArray(0), "1".repeat(64), "application/zip"),
        ),
    )
    private val synthetic = SyntheticWorld(runBlocking { content.current()!! })
    private val hub = BridgeHub(synthetic, content)
    private val sent = mutableListOf<Message>()
    private var closed: String? = null
    private val sink = object : ViewerSink {
        override suspend fun send(message: Message) {
            sent.add(message)
        }

        override suspend fun close(reason: String) {
            closed = reason
        }
    }
    private val frames = mutableListOf<BridgeMessage>()
    private val link = BridgeLink("test", { bytes -> frames.add(BridgeCodec.decode(bytes)) }, { _ -> })

    private fun hello(
        blockStates: Long = 7,
        biomes: List<String> = listOf("minecraft:plains", "minecraft:forest"),
        gameVersion: String = "1.21.11",
        protocolVersion: Int = BridgeCodec.PROTOCOL_VERSION,
    ) = BridgeMessage.Hello(protocolVersion, gameVersion, "minecraft:overworld", -64, 384, blockStates, biomes)

    private suspend fun attach(hello: BridgeMessage.Hello, bytes: ByteArray = dictionaryBytes) =
        hub.attach(link, hello, bytes)

    private fun sky() = LightLayer.Data(ByteArray(2048) { 0xff.toByte() })

    private fun snapshot(revision: Long = 3, biome: Long = 0) = BridgeMessage.Snapshot(
        x = 0, y = 0, z = 0, revision = revision, lightRevision = revision,
        blocks = Paletted.Single(1), biomes = Paletted.Single(biome), skyLight = sky(), blockLight = LightLayer.Data(ByteArray(2048)),
    )

    @Test
    fun aGatewayWithoutAModServesTheSyntheticWorld() = runBlocking {
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        assertEquals(1 + synthetic.sectionYs.count(), sent.size)
        assertTrue(sent.first() is ChunkLifecycle)
        assertTrue(sent.drop(1).all { it is SectionSnapshot && (it as SectionSnapshot).revision == 1L })
        assertEquals(null, closed)
    }

    @Test
    fun aHelloMustMatchTheReleaseDictionary() = runBlocking {
        assertTrue(attach(hello(blockStates = 5)) != null)
        assertTrue(attach(hello(biomes = listOf("minecraft:nether_wastes"))) != null)
        assertTrue(attach(BridgeMessage.Hello(BridgeCodec.PROTOCOL_VERSION, "1.21.11", "minecraft:overworld", 0, 256, 7, listOf("minecraft:plains"))) != null)
        // A different version with the same state count is still a different ID space, so it is refused
        // rather than drawn.
        assertTrue(attach(hello(gameVersion = "1.21.10")) != null)
        assertTrue(attach(hello(protocolVersion = 1)) != null)
        assertTrue(attach(hello(), "{not json".encodeToByteArray()) != null)
        assertEquals(emptyList(), frames)
    }

    @Test
    fun aModDictionaryWithModdedStatesBecomesTheServedDictionary() = runBlocking {
        val modded = dictionary.replace(
            "\"minecraft:oak_leaves\"",
            "\"mymod:gem\"",
        ).replace(
            "\"persistent\":\"true\",\"distance\":\"1\"",
            "\"powered\":\"true\"",
        ).replace(
            "\"minecraft:oak_leaves\":6",
            "\"mymod:gem\":6",
        ).encodeToByteArray()
        assertNull(attach(hello(), modded))
        val installed = content.current()!!
        assertEquals(sha256Hex(modded), installed.file.sha256)
        assertEquals(7, installed.blockStateCount)
        assertEquals(6, installed.state("mymod:gem", mapOf("powered" to "true")))
        // The file stays downloadable by its hash so an open browser can finish loading it.
        assertEquals(installed.file, content.file(installed.file.sha256))

        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        hub.onMessage(snapshot().copy(blocks = Paletted.Single(6)))
        assertEquals(Paletted.Single(6), sent.filterIsInstance<SectionSnapshot>().last().blocks)
        try {
            hub.onMessage(snapshot().copy(blocks = Paletted.Single(8)))
            fail("expected the hub to reject a state outside the mod dictionary")
        } catch (expected: ProtocolException.Invalid) {
            // expected
        }
    }

    @Test
    fun detachingTheModRestoresTheReleaseDictionary() = runBlocking {
        val modded = dictionary.replace("\"minecraft:oak_leaves\"", "\"mymod:gem\"")
            .replace("\"persistent\":\"true\",\"distance\":\"1\"", "\"powered\":\"true\"")
            .replace("\"minecraft:oak_leaves\":6", "\"mymod:gem\":6")
            .encodeToByteArray()
        assertNull(attach(hello(), modded))
        hub.detach(link)
        assertEquals(content.current()?.file?.sha256, sha256Hex(dictionaryBytes))
    }

    @Test
    fun subscribingAsksTheModForEverySectionOfTheColumnAndWatchesIt() = runBlocking {
        assertNull(attach(hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(2, -3)))
        val watches = frames.filterIsInstance<BridgeMessage.Watches>().single()
        assertEquals(listOf(BridgeMessage.packColumn(2, -3)), watches.columns)
        val requests = frames.filterIsInstance<BridgeMessage.SectionRequest>()
        assertEquals(synthetic.sectionYs.count(), requests.size)
        assertTrue(requests.all { it.x == 2 && it.z == -3 })
        assertEquals<Message>(ChunkLifecycle(0, 2, -3, ChunkState.HOT), sent.single())
    }

    @Test
    fun aSnapshotAnswersTheRequestWithDictionaryBiomeIds() = runBlocking {
        assertNull(attach(hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        hub.onMessage(snapshot(biome = 1))
        val answer = sent.filterIsInstance<SectionSnapshot>().last()
        assertEquals(3, answer.revision)
        assertEquals(Paletted.Single(1), answer.biomes)
    }

    @Test
    fun deltasAndLightsReachOnlySectionsTheBrowserHolds() = runBlocking {
        assertNull(attach(hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        hub.onMessage(BridgeMessage.Delta(0, 0, 0, 3, 4, listOf(BlockChange(0, 1))))
        assertTrue(sent.none { it is LightUpdate })
        assertTrue(sent.none { it is com.nts.viewer.protocol.BlockDelta })
        hub.onMessage(snapshot(revision = 3))
        hub.onMessage(BridgeMessage.Delta(0, 0, 0, 3, 4, listOf(BlockChange(0, 1))))
        hub.onMessage(BridgeMessage.Light(0, 0, 0, 5, sky(), LightLayer.Data(ByteArray(2048))))
        assertEquals(1, sent.filterIsInstance<com.nts.viewer.protocol.BlockDelta>().size)
        assertEquals(1, sent.filterIsInstance<LightUpdate>().size)
    }

    @Test
    fun aBiomeOutsideTheModsHelloIsRejected() = runBlocking {
        assertNull(attach(hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        assertInvalid { hub.onMessage(snapshot(biome = 9)) }
        assertInvalid { hub.onMessage(snapshot().copy(blocks = Paletted.Single(7))) }
    }

    private suspend fun assertInvalid(block: suspend () -> Unit) {
        try {
            block()
        } catch (expected: ProtocolException.Invalid) {
            return
        }
        fail("expected the hub to reject the message")
    }

    @Test
    fun loadingAModEndsTheSyntheticSessions() = runBlocking {
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        assertEquals(null, closed)
        assertNull(attach(hello()))
        assertEquals("the capture mod connected; reload the page", closed)
    }

    @Test
    fun unloadingAColumnForgetsWhatWasHeld() = runBlocking {
        assertNull(attach(hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        hub.onMessage(snapshot())
        hub.onMessage(BridgeMessage.Lifecycle(0, 0, ChunkState.UNLOADED))
        assertEquals(ChunkLifecycle(0, 0, 0, ChunkState.UNLOADED), sent.last())
        hub.onMessage(snapshot(revision = 4))
        assertEquals(2, sent.filterIsInstance<SectionSnapshot>().size)
    }
}
