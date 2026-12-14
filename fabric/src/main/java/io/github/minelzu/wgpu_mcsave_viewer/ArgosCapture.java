package io.github.minelzu.wgpu_mcsave_viewer;

import io.github.minelzu.wgpu_mcsave_viewer.bridge.BridgeClient;
import io.github.minelzu.wgpu_mcsave_viewer.bridge.BridgeWire;
import io.github.minelzu.wgpu_mcsave_viewer.bridge.RegistryDictionary;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.world.LightType;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.ChunkNibbleArray;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import net.minecraft.world.chunk.light.ChunkLightingView;

/**
 * Captures the overworld the server actually holds and streams it to the viewer gateway.
 *
 * <p>Nothing here reads from disk, requests chunks or waits for a save: the mod only reports
 * Sections the browser subscribed to, block states that went through {@link World#setBlockState}
 * in this tick, and light layers whose nibbles changed, all read once at the end of a tick.
 */
public final class ArgosCapture implements BridgeClient.Listener {
    private static final ArgosCapture INSTANCE = new ArgosCapture();
    private static final int SECTION_CELLS = 16 * 16 * 16;
    private static final int BIOME_CELLS = 4 * 4 * 4;
    private static final byte[] FULL_SKY_LIGHT = filled(0xff);
    private static final byte[] NO_BLOCK_LIGHT = new byte[ChunkNibbleArray.BYTES_LENGTH];
    private static final int DICTIONARY_CHUNK_BYTES = 256 * 1024;

    public static ArgosCapture get() {
        return INSTANCE;
    }

    private record Section(int x, int y, int z) {
        long column() {
            return BridgeWire.packColumn(x, z);
        }
    }

    private volatile MinecraftServer server;
    private volatile ServerWorld world;
    private volatile BridgeClient client;
    private volatile int airState;
    /** Runtime dictionary JSON; built once per server run when the first connection hellos. */
    private volatile byte[] dictionary;

    /** Columns the gateway watches; written by the bridge reader thread. */
    private final Set<Long> watchedColumns = ConcurrentHashMap.newKeySet();
    /** Block positions changed through {@code setBlockState}, coalesced per tick. */
    private final Set<Long> dirtyBlocks = ConcurrentHashMap.newKeySet();
    /** Sections whose light nibbles changed since the last tick. */
    private final Set<Section> dirtyLight = ConcurrentHashMap.newKeySet();
    /** Sections the gateway asked for; answered from loaded chunks only. */
    private final Set<Section> requested = ConcurrentHashMap.newKeySet();
    /** Sections whose last message was dropped because the send queue was full. */
    private final Set<Section> pendingSnapshots = ConcurrentHashMap.newKeySet();
    /** Sections the browser currently holds via a snapshot. */
    private final Set<Section> known = ConcurrentHashMap.newKeySet();
    private final Map<Section, Long> blockRevisions = new ConcurrentHashMap<>();
    private final Map<Section, Long> lightRevisions = new ConcurrentHashMap<>();

    private ArgosCapture() {
    }

    // ---- lifecycle -------------------------------------------------------------------------

    public void onServerStarted(MinecraftServer started) {
        server = started;
        world = started.getOverworld();
        airState = Block.STATE_IDS.getRawId(Blocks.AIR.getDefaultState());
        dictionary = null;
        URI uri = URI.create(System.getProperty("argos.bridge.url", "ws://127.0.0.1:8765/bridge"));
        BridgeClient bridge = new BridgeClient(uri, this::handshake, this);
        client = bridge;
        bridge.start();
        ProjectArgos.LOGGER.info("capturing {} for the viewer bridge at {}", world.getRegistryKey().getValue(), uri);
    }

    public void onServerStopped(MinecraftServer stopped) {
        BridgeClient bridge = client;
        client = null;
        if (bridge != null) bridge.close();
        server = null;
        world = null;
        dictionary = null;
        watchedColumns.clear();
        dirtyBlocks.clear();
        dirtyLight.clear();
        requested.clear();
        pendingSnapshots.clear();
        known.clear();
        blockRevisions.clear();
        lightRevisions.clear();
    }

    /** Dictionary chunks followed by Hello; written on every (re)connect, dictionary built once. */
    private List<byte[]> handshake() {
        MinecraftServer current = server;
        ServerWorld currentWorld = world;
        if (current == null || currentWorld == null) {
            throw new IllegalStateException("the bridge cannot say hello before the server started");
        }
        byte[] bytes = dictionaryBytes(current);
        List<byte[]> frames = new ArrayList<>();
        for (int offset = 0; offset < bytes.length; offset += DICTIONARY_CHUNK_BYTES) {
            int length = Math.min(DICTIONARY_CHUNK_BYTES, bytes.length - offset);
            frames.add(BridgeWire.dictionaryChunk(bytes.length, offset,
                    java.util.Arrays.copyOfRange(bytes, offset, offset + length)));
        }
        Registry<Biome> biomes = current.getRegistryManager().getOrThrow(RegistryKeys.BIOME);
        String[] names = new String[biomes.size()];
        for (int id = 0; id < names.length; id++) {
            if (biomes.getId(biomes.get(id)) != null) names[id] = biomes.getId(biomes.get(id)).toString();
            else return null;
        }
        frames.add(BridgeWire.hello(current.getVersion(), currentWorld.getRegistryKey().getValue().toString(),
                currentWorld.getBottomY(), currentWorld.getHeight(), Block.STATE_IDS.size(), names));
        return frames;
    }

    private byte[] dictionaryBytes(MinecraftServer current) {
        byte[] cached = dictionary;
        if (cached != null && current == server) {
            return cached;
        }
        synchronized (this) {
            if (dictionary == null || current != server) {
                dictionary = RegistryDictionary.buildBytes(current);
            }
            return dictionary;
        }
    }

    // ---- events from the game -----------------------------------------------------------------

    public void onBlockChanged(World source, BlockPos pos) {
        MinecraftServer current = server;
        ServerWorld overworld = world;
        if (current == null || overworld == null || source != overworld || Thread.currentThread() != current.getThread()) {
            return;
        }
        long column = BridgeWire.packColumn(pos.getX() >> 4, pos.getZ() >> 4);
        if (!watchedColumns.isEmpty() && watchedColumns.contains(column)) {
            dirtyBlocks.add(pos.asLong());
        }
    }

    public void onLightChanged(long blockPos) {
        ServerWorld overworld = world;
        if (overworld == null) {
            return;
        }
        int x = ChunkSectionPos.getSectionCoord(BlockPos.unpackLongX(blockPos));
        int y = ChunkSectionPos.getSectionCoord(BlockPos.unpackLongY(blockPos));
        int z = ChunkSectionPos.getSectionCoord(BlockPos.unpackLongZ(blockPos));
        if (watchedColumns.isEmpty() || !watchedColumns.contains(BridgeWire.packColumn(x, z))) {
            return;
        }
        dirtyLight.add(new Section(x, y, z));
    }

    public void onChunkLoad(ServerWorld loadedWorld, WorldChunk chunk) {
        if (loadedWorld != world) {
            return;
        }
        int x = chunk.getPos().x;
        int z = chunk.getPos().z;
        if (!watchedColumns.contains(BridgeWire.packColumn(x, z))) {
            return;
        }
        for (int y = chunk.getBottomSectionCoord(); y < chunk.getBottomSectionCoord() + chunk.getSectionArray().length; y++) {
            requested.add(new Section(x, y, z));
        }
    }

    public void onChunkUnload(ServerWorld unloadedWorld, WorldChunk chunk) {
        if (unloadedWorld != world) {
            return;
        }
        int x = chunk.getPos().x;
        int z = chunk.getPos().z;
        if (!watchedColumns.contains(BridgeWire.packColumn(x, z))) {
            return;
        }
        for (Section section : List.copyOf(known)) {
            if (section.x() == x && section.z() == z) {
                known.remove(section);
                blockRevisions.remove(section);
                lightRevisions.remove(section);
                pendingSnapshots.remove(section);
            }
        }
        BridgeClient bridge = client;
        if (bridge != null) {
            bridge.send(BridgeWire.lifecycle(x, z, 1));
        }
    }

    @Override
    public void onWatches(int generation, long[] columns) {
        watchedColumns.clear();
        for (long column : columns) {
            watchedColumns.add(column);
        }
        ProjectArgos.LOGGER.debug("bridge watches {} columns (generation {})", columns.length, generation);
    }

    @Override
    public void onSectionRequest(int x, int y, int z) {
        requested.add(new Section(x, y, z));
    }

    // ---- once per tick ------------------------------------------------------------------------

    public void onEndTick(MinecraftServer current) {
        ServerWorld overworld = world;
        BridgeClient bridge = client;
        if (overworld == null || bridge == null || current.getThread() != Thread.currentThread()) {
            return;
        }
        try {
            flushPendingSnapshots(bridge, overworld);
            flushRequests(bridge, overworld);
            flushBlocks(bridge, overworld);
            flushLight(bridge, overworld);
        } catch (RuntimeException failed) {
            ProjectArgos.LOGGER.error("the viewer bridge failed to capture this tick", failed);
        }
    }

    private void flushPendingSnapshots(BridgeClient bridge, ServerWorld overworld) {
        for (Section section : drain(pendingSnapshots)) {
            if (watchedColumns.contains(section.column())) {
                sendSnapshot(bridge, overworld, section);
            }
        }
    }

    private void flushRequests(BridgeClient bridge, ServerWorld overworld) {
        for (Section section : drain(requested)) {
            if (!watchedColumns.contains(section.column())) {
                continue;
            }
            WorldChunk chunk = overworld.getChunkManager().getWorldChunk(section.x(), section.z());
            if (chunk == null) {
                bridge.send(BridgeWire.lifecycle(section.x(), section.z(), 1));
                continue;
            }
            sendSnapshot(bridge, overworld, section);
        }
    }

    private void flushBlocks(BridgeClient bridge, ServerWorld overworld) {
        Map<Section, Map<Integer, Long>> changes = new LinkedHashMap<>();
        for (long packed : drain(dirtyBlocks)) {
            int x = BlockPos.unpackLongX(packed);
            int y = BlockPos.unpackLongY(packed);
            int z = BlockPos.unpackLongZ(packed);
            if (!watchedColumns.contains(BridgeWire.packColumn(x >> 4, z >> 4))) {
                continue;
            }
            if (!overworld.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                continue;
            }
            Section section = new Section(x >> 4, y >> 4, z >> 4);
            if (!known.contains(section)) {
                continue;
            }
            long state = Block.STATE_IDS.getRawId(overworld.getBlockState(new BlockPos(x, y, z)));
            if (state < 0) {
                continue;
            }
            int cell = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
            changes.computeIfAbsent(section, ignored -> new LinkedHashMap<>()).put(cell, state);
        }
        for (Map.Entry<Section, Map<Integer, Long>> entry : changes.entrySet()) {
            Section section = entry.getKey();
            Map<Integer, Long> cells = entry.getValue();
            long revision = blockRevisions.merge(section, 1L, Long::sum);
            int[] indices = new int[cells.size()];
            long[] states = new long[cells.size()];
            int next = 0;
            for (Map.Entry<Integer, Long> cell : cells.entrySet()) {
                indices[next] = cell.getKey();
                states[next] = cell.getValue();
                next++;
            }
            boolean sent = bridge.send(BridgeWire.delta(section.x(), section.y(), section.z(),
                    revision - 1, revision, indices, states));
            if (!sent) {
                pendingSnapshots.add(section);
            }
        }
    }

    private void flushLight(BridgeClient bridge, ServerWorld overworld) {
        for (Section section : drain(dirtyLight)) {
            if (!watchedColumns.contains(section.column())) {
                continue;
            }
            WorldChunk chunk = overworld.getChunkManager().getWorldChunk(section.x(), section.z());
            if (chunk == null) {
                continue;
            }
            long revision = lightRevisions.merge(section, 1L, Long::sum);
            boolean sent = bridge.send(BridgeWire.light(section.x(), section.y(), section.z(), revision,
                    readLight(overworld, LightType.SKY, section), readLight(overworld, LightType.BLOCK, section)));
            if (!sent && known.contains(section)) {
                pendingSnapshots.add(section);
            }
        }
    }

    // ---- reading the world --------------------------------------------------------------------

    private void sendSnapshot(BridgeClient bridge, ServerWorld overworld, Section section) {
        WorldChunk chunk = overworld.getChunkManager().getWorldChunk(section.x(), section.z());
        if (chunk == null) {
            bridge.send(BridgeWire.lifecycle(section.x(), section.z(), 1));
            return;
        }
        ChunkSection chunkSection = sectionAt(chunk, section.y());
        long[] blocks = new long[SECTION_CELLS];
        long[] biomes = new long[BIOME_CELLS];
        if (chunkSection == null) {
            java.util.Arrays.fill(blocks, airState);
        } else {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        long state = Block.STATE_IDS.getRawId(chunkSection.getBlockState(x, y, z));
                        blocks[(y << 8) | (z << 4) | x] = state < 0 ? airState : state;
                    }
                }
            }
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        biomes[(y << 4) | (z << 2) | x] = biomeId(overworld, chunkSection.getBiome(x, y, z));
                    }
                }
            }
        }
        long revision = blockRevisions.merge(section, 1L, Long::sum);
        long lightRevision = lightRevisions.getOrDefault(section, 0L);
        boolean sent = bridge.send(BridgeWire.snapshot(section.x(), section.y(), section.z(), revision, lightRevision,
                blocks, biomes, readLight(overworld, LightType.SKY, section), readLight(overworld, LightType.BLOCK, section)));
        if (sent) {
            known.add(section);
            pendingSnapshots.remove(section);
        } else {
            pendingSnapshots.add(section);
        }
    }

    private int biomeId(ServerWorld overworld, RegistryEntry<Biome> entry) {
        Registry<Biome> biomes = overworld.getRegistryManager().getOrThrow(RegistryKeys.BIOME);
        return Math.max(0, biomes.getRawId(entry.value()));
    }

    private static ChunkSection sectionAt(WorldChunk chunk, int sectionY) {
        int index = chunk.getSectionIndex(sectionY << 4);
        ChunkSection[] sections = chunk.getSectionArray();
        if (index < 0 || index >= sections.length) {
            return null;
        }
        return chunk.getSection(index);
    }

    private static byte[] readLight(ServerWorld overworld, LightType type, Section section) {
        ChunkLightingView view = overworld.getLightingProvider().get(type);
        byte[] fallback = type == LightType.SKY ? FULL_SKY_LIGHT : NO_BLOCK_LIGHT;
        ChunkNibbleArray array = view.getLightSection(ChunkSectionPos.from(section.x(), section.y(), section.z()));
        if (array == null) {
            return fallback;
        }
        return array.copy().asByteArray();
    }

    private static byte[] filled(int nibble) {
        byte[] bytes = new byte[ChunkNibbleArray.BYTES_LENGTH];
        java.util.Arrays.fill(bytes, (byte) ((nibble << 4) | nibble));
        return bytes;
    }

    private static <T> List<T> drain(Set<T> set) {
        List<T> values = new ArrayList<>();
        for (T value : set) {
            if (set.remove(value)) {
                values.add(value);
            }
        }
        return values;
    }
}

