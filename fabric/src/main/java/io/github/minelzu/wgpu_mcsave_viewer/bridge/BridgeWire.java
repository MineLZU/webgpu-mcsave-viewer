package io.github.minelzu.wgpu_mcsave_viewer.bridge;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Byte-compatible encoder for the capture bridge, mirroring
 * {@code viewer-gateway/protocol/src/commonMain/kotlin/com/nts/viewer/protocol/Bridge.kt}.
 * Everything is little-endian; the mod only encodes what a server produces and only decodes what
 * the gateway sends back (watched columns and Section requests).
 */
public final class BridgeWire {
    public static final int PROTOCOL_VERSION = 2;

    private static final int HELLO = 0x01;
    private static final int DICTIONARY_CHUNK = 0x02;
    private static final int SNAPSHOT = 0x03;
    private static final int DELTA = 0x04;
    private static final int LIGHT = 0x05;
    private static final int LIFECYCLE = 0x06;
    private static final int WATCHES = 0x81;
    private static final int SECTION_REQUEST = 0x82;

    private BridgeWire() {
    }

    /** One slice of the runtime dictionary JSON; chunks precede Hello and cover it in order. */
    public static byte[] dictionaryChunk(int totalBytes, int offset, byte[] data) {
        Ctx ctx = new Ctx();
        ctx.u8(DICTIONARY_CHUNK);
        ctx.u32(totalBytes);
        ctx.u32(offset);
        ctx.raw(data);
        return ctx.bytes();
    }

    public static byte[] hello(String gameVersion, String dimensionId, int minY, int height,
                               int blockStateCount, String[] biomeIds) {
        Ctx ctx = new Ctx();
        ctx.u8(HELLO);
        ctx.u16(PROTOCOL_VERSION);
        ctx.string(gameVersion);
        ctx.string(dimensionId);
        ctx.i32(minY);
        ctx.u32(height);
        ctx.u32(blockStateCount);
        ctx.u16(biomeIds.length);
        for (String biomeId : biomeIds) {
            ctx.string(biomeId);
        }
        return ctx.bytes();
    }

    public static byte[] snapshot(int x, int y, int z, long revision, long lightRevision,
                                  long[] blocks, long[] biomes, byte[] skyLight, byte[] blockLight) {
        Ctx ctx = new Ctx();
        ctx.u8(SNAPSHOT);
        ctx.i32(x);
        ctx.i32(y);
        ctx.i32(z);
        ctx.u64(revision);
        ctx.u64(lightRevision);
        paletted(ctx, blocks);
        paletted(ctx, biomes);
        ctx.u8(1);
        ctx.raw(skyLight);
        ctx.u8(1);
        ctx.raw(blockLight);
        return ctx.bytes();
    }

    public static byte[] delta(int x, int y, int z, long baseRevision, long revision,
                               int[] indices, long[] states) {
        Ctx ctx = new Ctx();
        ctx.u8(DELTA);
        ctx.i32(x);
        ctx.i32(y);
        ctx.i32(z);
        ctx.u64(baseRevision);
        ctx.u64(revision);
        ctx.u16(indices.length);
        for (int i = 0; i < indices.length; i++) {
            ctx.u16(indices[i]);
            ctx.u32(states[i]);
        }
        return ctx.bytes();
    }

    public static byte[] light(int x, int y, int z, long lightRevision, byte[] skyLight, byte[] blockLight) {
        Ctx ctx = new Ctx();
        ctx.u8(LIGHT);
        ctx.i32(x);
        ctx.i32(y);
        ctx.i32(z);
        ctx.u64(lightRevision);
        ctx.u8(1);
        ctx.raw(skyLight);
        ctx.u8(1);
        ctx.raw(blockLight);
        return ctx.bytes();
    }

    public static byte[] lifecycle(int x, int z, int state) {
        Ctx ctx = new Ctx();
        ctx.u8(LIFECYCLE);
        ctx.i32(x);
        ctx.i32(z);
        ctx.u8(state);
        return ctx.bytes();
    }

    /** A message the gateway sends; only the two control messages exist in that direction. */
    public sealed interface Incoming permits Watches, SectionRequest {
    }

    public record Watches(int generation, long[] columns) implements Incoming {
    }

    public record SectionRequest(int x, int y, int z) implements Incoming {
    }

    public static Incoming decode(byte[] bytes) {
        Ctx ctx = new Ctx(bytes);
        int tag = ctx.u8();
        Incoming incoming = switch (tag) {
            case WATCHES -> {
                int generation = ctx.u16();
                long count = ctx.u32();
                if (count > 33L * 33L) {
                    throw new IllegalArgumentException(count + " watched columns is more than " + (33 * 33));
                }
                long[] columns = new long[(int) count];
                for (int i = 0; i < columns.length; i++) {
                    int x = ctx.i32();
                    int z = ctx.i32();
                    columns[i] = packColumn(x, z);
                }
                yield new Watches(generation, columns);
            }
            case SECTION_REQUEST -> new SectionRequest(ctx.i32(), ctx.i32(), ctx.i32());
            default -> throw new IllegalArgumentException("unknown bridge message type " + tag);
        };
        ctx.finish();
        return incoming;
    }

    public static long packColumn(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    public static int columnX(long column) {
        return (int) (column >>> 32);
    }

    public static int columnZ(long column) {
        return (int) column;
    }

    private static void paletted(Ctx ctx, long[] cells) {
        Map<Long, Integer> positions = new LinkedHashMap<>();
        int[] indices = new int[cells.length];
        for (int cell = 0; cell < cells.length; cell++) {
            Integer index = positions.get(cells[cell]);
            if (index == null) {
                index = positions.size();
                positions.put(cells[cell], index);
            }
            indices[cell] = index;
        }
        if (positions.size() == 1) {
            ctx.u8(0);
            ctx.u32(positions.keySet().iterator().next());
            return;
        }
        ctx.u8(1);
        ctx.u16(positions.size());
        for (long value : positions.keySet()) {
            ctx.u32(value);
        }
        int bits = bitsForPalette(positions.size());
        ctx.u8(bits);
        byte[] packed = new byte[(cells.length * bits + 7) / 8];
        for (int cell = 0; cell < cells.length; cell++) {
            int value = indices[cell];
            for (int bit = 0; bit < bits; bit++) {
                if (((value >>> bit) & 1) == 1) {
                    int position = cell * bits + bit;
                    packed[position / 8] |= (byte) (1 << (position % 8));
                }
            }
        }
        ctx.raw(packed);
    }

    private static int bitsForPalette(int paletteSize) {
        int bits = 1;
        while ((1 << bits) < paletteSize) {
            bits++;
        }
        return bits;
    }

    private static final class Ctx {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final byte[] input;
        private int position;

        Ctx() {
            this.input = null;
        }

        Ctx(byte[] input) {
            this.input = input;
        }

        void u8(int value) {
            out.write(value & 0xff);
        }

        void u16(int value) {
            u8(value);
            u8(value >>> 8);
        }

        void u32(long value) {
            for (int i = 0; i < 4; i++) {
                u8((int) (value >>> (8 * i)));
            }
        }

        void u64(long value) {
            for (int i = 0; i < 8; i++) {
                u8((int) (value >>> (8 * i)));
            }
        }

        void i32(int value) {
            u32(value);
        }

        void string(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            u16(bytes.length);
            raw(bytes);
        }

        void raw(byte[] bytes) {
            out.write(bytes, 0, bytes.length);
        }

        byte[] bytes() {
            return out.toByteArray();
        }

        int u8() {
            return input[position++] & 0xff;
        }

        int u16() {
            return u8() | (u8() << 8);
        }

        long u32() {
            long value = 0;
            for (int i = 0; i < 4; i++) {
                value |= (long) u8() << (8 * i);
            }
            return value;
        }

        int i32() {
            return (int) u32();
        }

        void finish() {
            if (position != input.length) {
                throw new IllegalArgumentException("bridge message has " + (input.length - position) + " trailing bytes");
            }
        }
    }
}
