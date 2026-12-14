package com.nts.viewer.assets

import com.hiczp.minecraft.distribution.metadata.MinecraftDistributionMetadataApiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively

private val VALUE_FLAGS = setOf("--version", "--out", "--cache", "--mods")
private val SWITCH_FLAGS = setOf("--assets-only", "--dictionary")
private val ALL_FLAGS = VALUE_FLAGS + SWITCH_FLAGS

private fun parseOptions(args: Array<String>): Map<String, String?> {
    val options = linkedMapOf<String, String?>()
    var index = 0
    while (index < args.size) {
        val name = args[index]
        check(name in ALL_FLAGS) { "Unknown option $name; expected one of ${ALL_FLAGS.joinToString()}" }
        if (name in SWITCH_FLAGS) {
            options[name] = null
            index += 1
        } else {
            val value = args.getOrNull(index + 1) ?: error("$name needs a value")
            options[name] = value
            index += 2
        }
    }
    return options
}

/**
 * Exports the dictionary and block-model asset pack of one release for the gateway to serve:
 * `--version <id> --out <dir> [--cache <dir>] [--mods <dir>] [--assets-only] [--dictionary]`.
 *
 * Without `--mods` it writes `dictionary.json`, `assets.zip` and a manifest naming both by SHA-256 together with
 * the official JAR hashes. `--mods` merges the given dir's mod JARs (and their nested JARs) into `assets.zip`;
 * it implies `--assets-only` unless `--dictionary` is also given, leaving the dictionary to the capture mod's
 * runtime export and omitting the dictionary fields (and the server JAR download) from the manifest.
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val options = parseOptions(args)
    val gameVersion = options["--version"] ?: error("--version is required, e.g. --version 1.21.11")
    val outputDirectory = Path.of(options["--out"] ?: "generated/$gameVersion")
    val cacheDirectory = Path.of(options["--cache"] ?: "build/official")
    val mods = options["--mods"]?.let { modJars(Path.of(it)) }
    val assetsOnly = options.containsKey("--assets-only") || (mods != null && !options.containsKey("--dictionary"))
    val json = Json { ignoreUnknownKeys = true }
    val httpClient = HttpClient(CIO) { install(ContentNegotiation) { json(json) } }
    val (clientJar, serverJar) = httpClient.use {
        runBlocking {
            val api = MinecraftDistributionMetadataApiClient(httpClient)
            if (assetsOnly) api.officialClient(gameVersion, cacheDirectory) to null
            else api.officialFiles(gameVersion, cacheDirectory).let { official -> official.clientJar to official.serverJar }
        }
    }
    Files.createDirectories(outputDirectory)
    val assetsFile = outputDirectory.resolve("assets.zip")
    val assetEntries = writeAssetPack(clientJar, mods ?: emptyList(), assetsFile)
    val manifest = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
        "game_version" to JsonPrimitive(gameVersion),
        "assets" to JsonPrimitive(assetsFile.fileName.toString()),
        "assets_sha256" to JsonPrimitive(assetsFile.digest("SHA-256")),
        "asset_entries" to JsonPrimitive(assetEntries),
        "client_jar_sha1" to JsonPrimitive(clientJar.digest("SHA-1")),
    )
    if (!assetsOnly) {
        val workDirectory = Files.createTempDirectory("viewer-datagen")
        val dictionary = try {
            buildDictionary(gameVersion, generateBlocksReport(serverJar!!, workDirectory), clientJar)
        } finally {
            workDirectory.deleteRecursively()
        }
        val dictionaryFile = outputDirectory.resolve("dictionary.json")
        Files.writeString(dictionaryFile, Json.encodeToString(JsonObject.serializer(), dictionary.json))
        manifest["dictionary"] = JsonPrimitive(dictionaryFile.fileName.toString())
        manifest["dictionary_sha256"] = JsonPrimitive(dictionaryFile.digest("SHA-256"))
        manifest["block_state_count"] = JsonPrimitive(dictionary.blockStateCount)
        manifest["biome_count"] = JsonPrimitive(dictionary.biomeCount)
        manifest["server_jar_sha1"] = JsonPrimitive(serverJar.digest("SHA-1"))
        println("Exported $gameVersion: ${dictionary.blockStateCount} block states, ${dictionary.biomeCount} biomes, $assetEntries asset files -> $outputDirectory")
    } else {
        println("Exported $gameVersion assets: $assetEntries asset files -> $outputDirectory")
    }
    if (mods != null) {
        manifest["mod_jars"] = JsonArray(
            mods.map { jar ->
                JsonObject(linkedMapOf("file" to JsonPrimitive(jar.fileName.toString()), "sha1" to JsonPrimitive(jar.digest("SHA-1"))))
            },
        )
    }
    Files.writeString(outputDirectory.resolve("manifest.json"), Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), JsonObject(manifest)))
}
