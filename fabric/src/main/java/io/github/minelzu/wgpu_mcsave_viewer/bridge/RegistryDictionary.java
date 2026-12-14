package io.github.minelzu.wgpu_mcsave_viewer.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeEffects;

/**
 * Builds the display dictionary (format 1) from the server's frozen runtime registries. State IDs are
 * {@code Block.STATE_IDS} raw IDs, biome entries are ordered by the biome registry's raw ID, so the
 * browser reads the same identifiers the capture mod sends.
 */
public final class RegistryDictionary {
    private static final int DICTIONARY_FORMAT = 1;
    private static final Gson GSON = new Gson();

    private RegistryDictionary() {
    }

    public static byte[] buildBytes(MinecraftServer server) {
        return GSON.toJson(build(server)).getBytes(StandardCharsets.UTF_8);
    }

    public static JsonObject build(MinecraftServer server) {
        JsonObject root = new JsonObject();
        root.addProperty("format", DICTIONARY_FORMAT);
        root.addProperty("game_version", server.getVersion());

        int stateCount = Block.STATE_IDS.size();
        JsonArray blockStates = new JsonArray();
        for (int id = 0; id < stateCount; id++) {
            BlockState state = Block.STATE_IDS.get(id);
            if (state == null) {
                throw new IllegalStateException("block state " + id + " is not registered");
            }
            JsonArray entry = new JsonArray();
            entry.add(Registries.BLOCK.getId(state.getBlock()).toString());
            JsonObject properties = new JsonObject();
            for (Map.Entry<Property<?>, Comparable<?>> property : state.getEntries().entrySet()) {
                properties.addProperty(property.getKey().getName(), name(property.getKey(), property.getValue()));
            }
            entry.add(properties);
            blockStates.add(entry);
        }
        root.add("block_states", blockStates);

        TreeMap<String, Integer> defaults = new TreeMap<>();
        Registry<Block> blocks = Registries.BLOCK;
        for (Block block : blocks) {
            Identifier id = blocks.getId(block);
            if (id == null) {
                continue;
            }
            int state = Block.STATE_IDS.getRawId(block.getDefaultState());
            if (state >= 0) {
                defaults.put(id.toString(), state);
            }
        }
        JsonObject blocksJson = new JsonObject();
        for (Map.Entry<String, Integer> entry : defaults.entrySet()) {
            blocksJson.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("blocks", blocksJson);

        Registry<Biome> biomes = server.getRegistryManager().getOrThrow(RegistryKeys.BIOME);
        List<Biome> ordered = new ArrayList<>();
        for (Biome biome : biomes) {
            ordered.add(biome);
        }
        ordered.sort(Comparator.comparingInt(biomes::getRawId));
        JsonArray biomeArray = new JsonArray();
        for (Biome biome : ordered) {
            Identifier id = biomes.getId(biome);
            if (id == null) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("id", id.toString());
            JsonObject encoded = Biome.NETWORK_CODEC.encodeStart(JsonOps.INSTANCE, biome).getOrThrow().getAsJsonObject();
            JsonElement temperature = encoded.get("temperature");
            JsonElement downfall = encoded.get("downfall");
            if (temperature != null) {
                entry.add("temperature", temperature);
            }
            if (downfall != null) {
                entry.add("downfall", downfall);
            }
            BiomeEffects effects = biome.getEffects();
            JsonObject effectsJson = new JsonObject();
            effects.grassColor().ifPresent(color -> effectsJson.addProperty("grass_color", color));
            effects.foliageColor().ifPresent(color -> effectsJson.addProperty("foliage_color", color));
            effectsJson.addProperty("water_color", biome.getWaterColor());
            entry.add("effects", effectsJson);
            biomeArray.add(entry);
        }
        root.add("biomes", biomeArray);
        return root;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String name(Property property, Comparable value) {
        return property.name(value);
    }
}
