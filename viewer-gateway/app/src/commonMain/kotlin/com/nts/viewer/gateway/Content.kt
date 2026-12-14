package com.nts.viewer.gateway

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

fun Path.readBytes(): ByteArray = SystemFileSystem.source(this).buffered().use { it.readByteArray() }

/** One file served by content hash: its bytes, lowercase SHA-256 hex and media type. */
class ContentFile(val bytes: ByteArray, val sha256: String, val contentType: String)

/**
 * One parsed dictionary: the `format` 1 JSON that block state and biome IDs index into. It is immutable once
 * parsed, so a session can hold one instance while the [ContentStore] switches to another.
 */
class DictionaryContent(val file: ContentFile) {
    private val json: JsonObject = Json.parseToJsonElement(file.bytes.decodeToString()).jsonObject

    init {
        val format = json["format"]?.jsonPrimitive?.intOrNull ?: 1
        require(format == 1) { "unsupported dictionary format $format" }
    }

    /** The Minecraft version the dictionary was built for, or `null` when the file predates that field. */
    val gameVersion: String? = json["game_version"]?.jsonPrimitive?.content

    val blockStateCount: Int = json.getValue("block_states").jsonArray.size
    val biomeIds: List<String> = json.getValue("biomes").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }

    /** `block[k=v,...]` with sorted keys, for every state; and a block's default state. */
    private val stateIds: Map<String, Int> = buildMap {
        json.getValue("block_states").jsonArray.forEachIndexed { id, entry ->
            val (block, properties) = entry.jsonArray
            put(stateKey(block.jsonPrimitive.content, properties.jsonObject.mapValues { it.value.jsonPrimitive.content }), id)
        }
    }
    private val defaultStates: Map<String, Int> =
        json.getValue("blocks").jsonObject.mapValues { it.value.jsonPrimitive.int }

    private fun stateKey(block: String, properties: Map<String, String>): String =
        // `toSortedMap` is JVM-only; sorting the entries works on every target.
        "$block[${properties.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}]"

    /** The state ID of [block] with [properties] over its default state; fails for unknown names or values. */
    fun state(block: String, properties: Map<String, String> = emptyMap()): Int {
        val defaultState = defaultStates[block] ?: error("Dictionary has no block $block")
        if (properties.isEmpty()) return defaultState
        val defaultProperties = json.getValue("block_states").jsonArray[defaultState].jsonArray[1].jsonObject
            .mapValues { it.value.jsonPrimitive.content }
        return stateIds[stateKey(block, defaultProperties + properties)] ?: error("Dictionary has no state $block$properties")
    }

    fun biome(id: String): Int = biomeIds.indexOf(id).also { check(it >= 0) { "Dictionary has no biome $id" } }
}

/**
 * A release export written by `:assets-tool:run`: its `manifest.json`, the optional dictionary every state and
 * biome ID indexes into, and the block-model asset pack. Hashes come from the manifest; browsers verify them on
 * download. An export may carry only the asset pack when dictionaries are supplied by a running mod instead.
 */
class ReleaseContent(val gameVersion: String, val dictionaryFile: ContentFile?, val assets: ContentFile) {
    val dictionary: DictionaryContent? = dictionaryFile?.let(::DictionaryContent)

    private fun requiredDictionary(): DictionaryContent =
        dictionary ?: error("this release carries only the asset pack, without a dictionary")

    val blockStateCount: Int get() = requiredDictionary().blockStateCount
    val biomeIds: List<String> get() = requiredDictionary().biomeIds

    fun state(block: String, properties: Map<String, String> = emptyMap()): Int = requiredDictionary().state(block, properties)

    fun biome(id: String): Int = requiredDictionary().biome(id)

    companion object {
        /** Loads the export in [directory]; its `manifest.json` names the files and their hashes. */
        fun load(directory: Path): ReleaseContent {
            val manifest = Json.parseToJsonElement(Path(directory, "manifest.json").readBytes().decodeToString()).jsonObject
            fun file(name: String, hash: String, contentType: String) = ContentFile(
                Path(directory, manifest.getValue(name).jsonPrimitive.content).readBytes(),
                manifest.getValue(hash).jsonPrimitive.content.lowercase(),
                contentType,
            )
            val dictionary = manifest["dictionary"]?.jsonPrimitive?.content?.let { name ->
                ContentFile(
                    Path(directory, name).readBytes(),
                    manifest.getValue("dictionary_sha256").jsonPrimitive.content.lowercase(),
                    "application/json",
                )
            }
            val content = ReleaseContent(
                manifest.getValue("game_version").jsonPrimitive.content,
                dictionary,
                file("assets", "assets_sha256", "application/zip"),
            )
            if (dictionary != null) {
                check(content.blockStateCount == manifest.getValue("block_state_count").jsonPrimitive.int) {
                    "dictionary.json does not hold the block_state_count its manifest states"
                }
            }
            return content
        }
    }
}

/**
 * The content a gateway currently serves: the fixed asset pack, the dictionary in effect (the release's own, or
 * the one a connected mod sent), and a bounded history of every dictionary hash a browser could still ask for.
 */
class ContentStore(private val release: ReleaseContent) {
    private val mutex = Mutex()
    private val files = LinkedHashMap<String, ContentFile>().apply {
        put(release.assets.sha256, release.assets)
        release.dictionaryFile?.let { put(it.sha256, it) }
    }
    private var current: DictionaryContent? = release.dictionary

    val gameVersion: String get() = release.gameVersion
    val assets: ContentFile get() = release.assets

    /** The dictionary a new browser session should use, or `null` while only an asset pack is loaded. */
    suspend fun current(): DictionaryContent? = mutex.withLock { current }

    /** The file served for [hash]; `null` once a dictionary is older than the retained history. */
    suspend fun file(hash: String): ContentFile? = mutex.withLock { files[hash.lowercase()] }

    suspend fun install(dictionary: DictionaryContent) {
        mutex.withLock {
            current = dictionary
            files[dictionary.file.sha256] = dictionary.file
            while (files.size > MAX_RETAINED_FILES) {
                val oldest = files.entries.firstOrNull {
                    it.key != release.assets.sha256 && it.key != release.dictionaryFile?.sha256
                } ?: break
                files.remove(oldest.key)
            }
        }
    }

    suspend fun restoreBase() {
        mutex.withLock { current = release.dictionary }
    }

    companion object {
        /** How many dictionary hashes stay downloadable after they stop being current. */
        const val MAX_RETAINED_FILES = 16
    }
}
