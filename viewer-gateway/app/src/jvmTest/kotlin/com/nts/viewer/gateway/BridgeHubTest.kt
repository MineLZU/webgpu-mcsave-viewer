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
import kotlin.test.fail
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The hub's forwarding rules, without a socket: what a browser asks for, and what the mod's messages reach. */
class BridgeHubTest {
    private val dictionary = """
        {"block_states":[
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
    private val content = ReleaseContent(
        "1.21.11",
        ContentFile(dictionary.encodeToByteArray(), "0".repeat(64), "application/json"),
        ContentFile(ByteArray(0), "1".repeat(64), "application/zip"),
    )
    private val synthetic = SyntheticWorld(content)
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
    ) = BridgeMessage.Hello(1, gameVersion, "minecraft:overworld", -64, 384, blockStates, biomes)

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
        assertTrue(hub.attach(link, hello(blockStates = 5)) != null)
        assertTrue(hub.attach(link, hello(biomes = listOf("minecraft:nether_wastes"))) != null)
        assertTrue(hub.attach(link, BridgeMessage.Hello(1, "1.21.11", "minecraft:overworld", 0, 256, 7, listOf("minecraft:plains"))) != null)
        // A different version with the same state count is still a different ID space, so it is refused
        // rather than drawn.
        assertTrue(hub.attach(link, hello(gameVersion = "1.21.10")) != null)
        assertEquals(emptyList(), frames)
    }

    @Test
    fun subscribingAsksTheModForEverySectionOfTheColumnAndWatchesIt() = runBlocking {
        assertNull(hub.attach(link, hello()))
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
        assertNull(hub.attach(link, hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        hub.onMessage(snapshot(biome = 1))
        val answer = sent.filterIsInstance<SectionSnapshot>().last()
        assertEquals(3, answer.revision)
        assertEquals(Paletted.Single(1), answer.biomes)
    }

    @Test
    fun deltasAndLightsReachOnlySectionsTheBrowserHolds() = runBlocking {
        assertNull(hub.attach(link, hello()))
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
        assertNull(hub.attach(link, hello()))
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
        assertNull(hub.attach(link, hello()))
        assertEquals("the capture mod connected; reload the page", closed)
    }

    @Test
    fun unloadingAColumnForgetsWhatWasHeld() = runBlocking {
        assertNull(hub.attach(link, hello()))
        hub.subscribe(sink, 1L, 0, listOf(Column(0, 0)))
        hub.onMessage(snapshot())
        hub.onMessage(BridgeMessage.Lifecycle(0, 0, ChunkState.UNLOADED))
        assertEquals(ChunkLifecycle(0, 0, 0, ChunkState.UNLOADED), sent.last())
        hub.onMessage(snapshot(revision = 4))
        assertEquals(2, sent.filterIsInstance<SectionSnapshot>().size)
    }
}
