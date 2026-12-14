package com.nts.viewer.assets

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** The `assets/<namespace>/<folder>/` trees the browser renderer reads (models, block states, textures, colormaps). */
private val PACK_FOLDERS = setOf("blockstates", "models", "textures")

/** The entry timestamp of every pack entry, so the same inputs always yield the same bytes and hash. */
private val FIXED_TIME: FileTime = FileTime.fromMillis(315_532_800_000L)

/** Jars bundled inside a mod jar under `META-INF/jars/` are mods too; nesting is bounded to stop a malformed jar. */
private const val NESTED_PATH = "META-INF/jars/"
private const val MAX_NEST_DEPTH = 8

/** Regular `*.jar` files directly inside [directory], ordered by file name so later mods override earlier ones. */
fun modJars(directory: Path): List<Path> {
    check(Files.isDirectory(directory)) { "The mods directory $directory does not exist" }
    return Files.list(directory).use { stream ->
        stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
            .sorted(compareBy { it.fileName.toString() })
            .toList()
    }
}

/**
 * Copies the assets-pack entries of [clientJar] and [modJars] into [target], sorted by path with fixed timestamps.
 * Every mod's own `assets/<namespace>/{blockstates,models,textures}` entries are merged over the vanilla JAR in the
 * order given, later jars overriding earlier ones; nested jars under `META-INF/jars/` are merged before their
 * containing jar, so a mod overrides the mods it bundles. Returns the number of entries written.
 */
fun writeAssetPack(clientJar: Path, modJars: List<Path>, target: Path): Int {
    val entries = linkedMapOf<String, ByteArray>()
    collectPackEntries(clientJar, entries, depth = 0)
    for (modJar in modJars) collectPackEntries(modJar, entries, depth = 0)
    check(entries.isNotEmpty()) { "The client JAR and mods have no assets/<namespace>/{blockstates,models,textures} entries" }
    ZipOutputStream(Files.newOutputStream(target)).use { output ->
        output.setLevel(9)
        for ((name, bytes) in entries.toSortedMap()) {
            output.putNextEntry(ZipEntry(name).apply {
                lastModifiedTime = FIXED_TIME
                creationTime = FIXED_TIME
                lastAccessTime = FIXED_TIME
            })
            output.write(bytes)
            output.closeEntry()
        }
    }
    return entries.size
}

/** [clientJar] alone, as exported for a release without mods. */
fun writeAssetPack(clientJar: Path, target: Path): Int = writeAssetPack(clientJar, emptyList(), target)

private fun collectPackEntries(jar: Path, entries: MutableMap<String, ByteArray>, depth: Int) {
    check(depth <= MAX_NEST_DEPTH) { "Nested JARs in $jar exceed $MAX_NEST_DEPTH levels" }
    ZipFile(jar.toFile()).use { zipFile ->
        val nested = zipFile.entries().asSequence()
            .filter { !it.isDirectory && it.name.startsWith(NESTED_PATH) && it.name.endsWith(".jar") }
            .sortedBy { it.name }
            .toList()
        for (entry in nested) {
            val temp = Files.createTempFile("viewer-nested", ".jar")
            try {
                Files.copy(zipFile.getInputStream(entry), temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                collectPackEntries(temp, entries, depth + 1)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        for (entry in zipFile.entries()) {
            if (entry.isDirectory || !isPackPath(entry.name)) continue
            entries[entry.name] = zipFile.getInputStream(entry).use { it.readBytes() }
        }
    }
}

private fun isPackPath(name: String): Boolean {
    val segments = name.split('/')
    return segments.size >= 4 && segments[0] == "assets" && segments[1].isNotEmpty() && segments[2] in PACK_FOLDERS
}
