package com.nts.viewer.assets

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class AssetPackTest {
    private fun withTempDir(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("viewer-asset-test")
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun writeJar(path: Path, entries: Map<String, ByteArray>) {
        ZipOutputStream(Files.newOutputStream(path)).use { output ->
            for ((name, bytes) in entries) {
                output.putNextEntry(ZipEntry(name))
                output.write(bytes)
                output.closeEntry()
            }
        }
    }

    private fun readPack(path: Path): Map<String, String> = ZipFile(path.toFile()).use { zip ->
        zip.entries().asSequence().filter { !it.isDirectory }
            .associate { it.name to zip.getInputStream(it).use { input -> input.readBytes().decodeToString() } }
    }

    private fun jarFile(directory: Path, name: String): Path = directory.resolve(name)

    @Test
    fun packsEveryNamespaceAndSkipsOtherFiles() = withTempDir { dir ->
        val client = jarFile(dir, "client.jar")
        val mod = jarFile(dir, "mod.jar")
        writeJar(
            client,
            mapOf(
                "assets/minecraft/blockstates/stone.json" to "vanilla".encodeToByteArray(),
                "assets/minecraft/textures/colormap/grass.png" to "map".encodeToByteArray(),
                "assets/minecraft/lang/en_us.json" to "lang".encodeToByteArray(),
                "data/minecraft/recipe/stone.json" to "data".encodeToByteArray(),
                "assets/minecraft/models/block/stone.json" to "model".encodeToByteArray(),
            ),
        )
        writeJar(
            mod,
            mapOf(
                "assets/mymod/blockstates/widget.json" to "mod-state".encodeToByteArray(),
                "assets/mymod/models/block/widget.json" to "mod-model".encodeToByteArray(),
                "assets/mymod/textures/block/widget.png" to "mod-tex".encodeToByteArray(),
                "assets/mymod/items/widget.json" to "mod-item".encodeToByteArray(),
                "fabric.mod.json" to "{}".encodeToByteArray(),
            ),
        )
        val target = dir.resolve("assets.zip")
        val count = writeAssetPack(client, listOf(mod), target)
        val pack = readPack(target)
        assertEquals(6, count)
        assertEquals(
            setOf(
                "assets/minecraft/blockstates/stone.json",
                "assets/minecraft/models/block/stone.json",
                "assets/minecraft/textures/colormap/grass.png",
                "assets/mymod/blockstates/widget.json",
                "assets/mymod/models/block/widget.json",
                "assets/mymod/textures/block/widget.png",
            ),
            pack.keys,
        )
        assertEquals("mod-state", pack.getValue("assets/mymod/blockstates/widget.json"))
    }

    @Test
    fun modsOverrideVanillaAndLaterModsWin() = withTempDir { dir ->
        val client = jarFile(dir, "client.jar")
        val first = jarFile(dir, "a.jar")
        val second = jarFile(dir, "b.jar")
        writeJar(client, mapOf("assets/minecraft/blockstates/stone.json" to "vanilla".encodeToByteArray()))
        writeJar(first, mapOf("assets/minecraft/blockstates/stone.json" to "first".encodeToByteArray()))
        writeJar(second, mapOf("assets/minecraft/blockstates/stone.json" to "second".encodeToByteArray()))
        val target = dir.resolve("assets.zip")
        writeAssetPack(client, listOf(first, second), target)
        assertEquals("second", readPack(target).getValue("assets/minecraft/blockstates/stone.json"))
    }

    @Test
    fun nestedJarsAreMergedBeforeTheirContainingJar() = withTempDir { dir ->
        val client = jarFile(dir, "client.jar")
        writeJar(client, mapOf("assets/minecraft/models/block/stone.json" to "vanilla".encodeToByteArray()))
        val nested = jarFile(dir, "nested.jar")
        writeJar(
            nested,
            mapOf(
                "assets/lib/blockstates/thing.json" to "nested".encodeToByteArray(),
                "assets/minecraft/blockstates/stone.json" to "nested-stone".encodeToByteArray(),
            ),
        )
        val mod = jarFile(dir, "mod.jar")
        writeJar(
            mod,
            mapOf(
                "META-INF/jars/nested.jar" to Files.readAllBytes(nested),
                "assets/minecraft/blockstates/stone.json" to "outer".encodeToByteArray(),
            ),
        )
        val target = dir.resolve("assets.zip")
        writeAssetPack(client, listOf(mod), target)
        val pack = readPack(target)
        assertEquals("nested", pack.getValue("assets/lib/blockstates/thing.json"))
        assertEquals("outer", pack.getValue("assets/minecraft/blockstates/stone.json"))
    }

    @Test
    fun outputIsByteIdenticalAcrossRuns() = withTempDir { dir ->
        val client = jarFile(dir, "client.jar")
        writeJar(
            client,
            mapOf(
                "assets/minecraft/blockstates/b.json" to "b".encodeToByteArray(),
                "assets/minecraft/blockstates/a.json" to "a".encodeToByteArray(),
            ),
        )
        val first = dir.resolve("first.zip")
        val second = dir.resolve("second.zip")
        writeAssetPack(client, first)
        writeAssetPack(client, second)
        assertTrue(Files.readAllBytes(first).contentEquals(Files.readAllBytes(second)))
    }

    @Test
    fun modJarsListsSortedJarsOnly() = withTempDir { dir ->
        writeJar(jarFile(dir, "b.jar"), emptyMap())
        writeJar(jarFile(dir, "a.jar"), emptyMap())
        Files.writeString(dir.resolve("notes.txt"), "ignore")
        assertEquals(listOf("a.jar", "b.jar"), modJars(dir).map { it.fileName.toString() })
    }

    @Test
    fun emptyInputFails() = withTempDir { dir ->
        val client = jarFile(dir, "client.jar")
        writeJar(client, mapOf("fabric.mod.json" to "{}".encodeToByteArray()))
        assertFailsWith<IllegalStateException> { writeAssetPack(client, dir.resolve("assets.zip")) }
    }
}
