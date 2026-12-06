package com.metronav.map;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.core.registries.BuiltInRegistries;

public final class XaeroRegionReader {
    public static final int SIZE = 512;
    private static final int AIR_COLOR = 0;
    private static final int GRASS_COLOR = -16777216 | (54 << 16) | (110 << 8) | 82;
    private static final int WATER_COLOR = -16777216 | (118 << 16) | (111 << 8) | 63;
    private static final int MAX_HEIGHT_REGIONS = 640;
    private static final int MAX_CACHE_UNCOMPRESSED_BYTES = 16 * 1024 * 1024;
    private static final Map<String, Integer> NAME_COLOR_CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, short[]> REGION_HEIGHTS = Collections.synchronizedMap(
            new LinkedHashMap<Long, short[]>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, short[]> eldest) {
                    return size() > MAX_HEIGHT_REGIONS;
                }
            }
    );

    private static final class HeightCache {
        final long key;
        final short[] arr;

        HeightCache(long key, short[] arr) {
            this.key = key;
            this.arr = arr;
        }
    }

    private static volatile HeightCache lastHeightCache = null;

    public static void clearHeights() {
        REGION_HEIGHTS.clear();
        lastHeightCache = null;
    }

    /** 查询 Xaero 缓存区域中任意方块坐标的精确地表高度（无数据时返回 Integer.MIN_VALUE）。 */
    public static int sampleHeight(int x, int z) {
        long k = (((long) (x >> 9)) << 32) ^ ((z >> 9) & 0xffffffffL);
        HeightCache c = lastHeightCache;
        short[] h = (c != null && c.key == k) ? c.arr : null;
        if (h == null) {
            h = REGION_HEIGHTS.get(k);
            if (h == null) {
                return Integer.MIN_VALUE;
            }
            lastHeightCache = new HeightCache(k, h);
        }
        short v = h[((z & 511) << 9) | (x & 511)];
        return v == Short.MIN_VALUE ? Integer.MIN_VALUE : (int) v;
    }

    public static short[] getRegionHeights(int rx, int rz) {
        return REGION_HEIGHTS.get(regionKey(rx, rz));
    }

    /** 将服务端实时推送的 16x16 区块高度写入对应 512x512 区域高度表，供 3D 建筑重建与避障寻路即时生效。 */
    public static short[] patchChunkHeight(int cx, int cz, short[] h256) {
        if (h256 == null || h256.length < 256) {
            return null;
        }
        int rx = cx >> 5;
        int rz = cz >> 5;
        long k = regionKey(rx, rz);
        short[] h;
        synchronized (REGION_HEIGHTS) {
            h = REGION_HEIGHTS.get(k);
            if (h == null) {
                h = new short[262144];
                java.util.Arrays.fill(h, Short.MIN_VALUE);
                REGION_HEIGHTS.put(k, h);
            }
        }
        int gx0 = (cx & 31) << 4;
        int gz0 = (cz & 31) << 4;
        for (int lz = 0; lz < 16; lz++) {
            int rowBase = ((gz0 + lz) << 9) | gx0;
            int srcBase = lz << 4;
            System.arraycopy(h256, srcBase, h, rowBase, 16);
        }
        HeightCache c = lastHeightCache;
        if (c != null && c.key == k && c.arr != h) {
            lastHeightCache = new HeightCache(k, h);
        }
        return h;
    }

    private static long regionKey(int rx, int rz) {
        return (((long) rx) << 32) ^ (rz & 0xffffffffL);
    }

    private XaeroRegionReader() {
    }

    public static int[] readRegion(Path path) {
        int rx = 0, rz = 0;
        boolean hasCoords = false;
        try {
            String fn = path.getFileName().toString();
            int dot = fn.indexOf('.');
            String stem = dot > 0 ? fn.substring(0, dot) : fn;
            int u = stem.indexOf('_');
            if (u > 0 && u + 1 < stem.length()) {
                rx = Integer.parseInt(stem.substring(0, u));
                rz = Integer.parseInt(stem.substring(u + 1));
                hasCoords = true;
            }
        } catch (Throwable ignored) {
        }
        try (ZipFile zip = new ZipFile(path.toFile())) {
            ZipEntry entry = zip.getEntry("region.xaero");
            if (entry == null) {
                return null;
            }
            try (DataInputStream in = new DataInputStream(zip.getInputStream(entry))) {
                return parse(in, hasCoords, rx, rz);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    public static int[] readCacheRegion(Path path) {
        int rx = 0, rz = 0;
        boolean hasCoords = false;
        try {
            String fn = path.getFileName().toString();
            int dot = fn.indexOf('.');
            String stem = dot > 0 ? fn.substring(0, dot) : fn;
            int u = stem.indexOf('_');
            if (u > 0 && u + 1 < stem.length()) {
                rx = Integer.parseInt(stem.substring(0, u));
                rz = Integer.parseInt(stem.substring(u + 1));
                hasCoords = true;
            }
        } catch (Throwable ignored) {
        }
        try (ZipFile zip = new ZipFile(path.toFile())) {
            ZipEntry entry = zip.getEntry("cache.xaero");
            if (entry == null) {
                return null;
            }
            try (InputStream in = zip.getInputStream(entry)) {
                return parseCache(readAll(in), hasCoords, rx, rz);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1048576);
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > MAX_CACHE_UNCOMPRESSED_BYTES) {
                throw new IOException("Xaero cache entry exceeds " + MAX_CACHE_UNCOMPRESSED_BYTES + " bytes");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * Exact Level-0 parseCache implementation.
     * Strictly rejects zoomed-out branch mipmap .xwmc files (which lack the 2 * extraLen height/light arrays).
     */
    private static int[] parseCache(byte[] data, boolean hasCoords, int rx, int rz) {
        int start = findTileStart(data, 0);
        if (start < 0) {
            return null;
        }
        // Reject zoomed-out branch mipmap files (where tiles are packed back-to-back with < 32 bytes gap).
        int peekNext = findTileStart(data, start + 10 + 16384);
        if (peekNext >= 0 && peekNext - (start + 10 + 16384) < 32) {
            return null;
        }

        int[] out = new int[262144];
        short[] heights = hasCoords ? new short[262144] : null;
        if (heights != null) {
            java.util.Arrays.fill(heights, Short.MIN_VALUE);
        }
        boolean anyHeight = false;
        byte[] tileBuf = new byte[16384];
        int pos = start;
        boolean anyDecoded = false;

        while (pos >= 0 && pos + 10 <= data.length) {
            int b0 = data[pos] & 255;
            int tx = (b0 >> 4) & 15;
            int tz = b0 & 15;
            int len = readIntBE(data, pos + 6);
            int pixelStart = pos + 10;
            if (tx >= 8 || tz >= 8 || len != 16384 || pixelStart + 16384 > data.length) {
                pos = findTileStart(data, pos + 1);
                continue;
            }
            System.arraycopy(data, pixelStart, tileBuf, 0, 16384);
            anyDecoded = true;
            for (int py = 0; py < 64; py++) {
                for (int px = 0; px < 64; px++) {
                    int idx = (py * 64 + px) * 4;
                    int a = tileBuf[idx] & 255;
                    int r = tileBuf[idx + 1] & 255;
                    int g = tileBuf[idx + 2] & 255;
                    int b = tileBuf[idx + 3] & 255;
                    if ((a | r | g | b) == 0) {
                        continue;
                    }
                    int gx = tx * 64 + px;
                    int gz = tz * 64 + py;
                    if (gx < 512 && gz < 512) {
                        out[gz * 512 + gx] = -16777216 | (b << 16) | (g << 8) | r;
                    }
                }
            }
            // Scan immediately after the 16384 pixel bytes so short or variable-length
            // Xaero 1.40.x trailers NEVER jump over the next 64x64 tile header.
            int trStart = pixelStart + 16384;
            int nextPos = findTileStart(data, trStart);
            int trEnd = nextPos >= 0 ? nextPos : data.length;
            // Decode 64x64 13-bit packed surface heightmap (1024 big-endian longs: bit12=valid, bits0..11=signed12 height)
            if (heights != null && trEnd - trStart >= 1 + 8192) {
                int hBase = trStart + 1;
                for (int i = 0; i < 1024; i++) {
                    int o = hBase + (i << 3);
                    long val = ((long) (data[o] & 255) << 56)
                            | ((long) (data[o + 1] & 255) << 48)
                            | ((long) (data[o + 2] & 255) << 40)
                            | ((long) (data[o + 3] & 255) << 32)
                            | ((long) (data[o + 4] & 255) << 24)
                            | ((long) (data[o + 5] & 255) << 16)
                            | ((long) (data[o + 6] & 255) << 8)
                            | ((long) (data[o + 7] & 255));
                    int baseIdx = i << 2;
                    for (int k = 0; k < 4; k++) {
                        int v = (int) ((val >>> (k * 13)) & 0x1FFF);
                        if ((v & 0x1000) != 0) {
                            int hv = v & 0xFFF;
                            if (hv >= 2048) {
                                hv -= 4096;
                            }
                            int ti = baseIdx + k;
                            int gx = (tx << 6) + (ti & 63);
                            int gz = (tz << 6) + (ti >>> 6);
                            heights[(gz << 9) | gx] = (short) hv;
                            anyHeight = true;
                        }
                    }
                }
            }
            pos = nextPos;
        }
        if (anyDecoded && heights != null && anyHeight) {
            REGION_HEIGHTS.put(regionKey(rx, rz), heights);
            Map3DMesh.ingest(rx, rz, heights, out);
        }
        return anyDecoded ? out : null;
    }

    private static int findTileStart(byte[] data, int from) {
        int start = Math.max(0, from);
        for (int i = start; i + 10 <= data.length; i++) {
            int b = data[i] & 255;
            if (b > 119 || (b & 15) > 7) {
                continue;
            }
            if (data[i + 1] != 0) {
                continue;
            }
            int fmt = readIntBE(data, i + 2);
            if (fmt != 32856 && fmt != 32853 && fmt != 32857) {
                continue;
            }
            if (readIntBE(data, i + 6) == 16384) {
                return i;
            }
        }
        return -1;
    }

    private static int readIntBE(byte[] data, int offset) {
        return ((data[offset] & 255) << 24)
                | ((data[offset + 1] & 255) << 16)
                | ((data[offset + 2] & 255) << 8)
                | (data[offset + 3] & 255);
    }

    private static int[] parse(DataInputStream in, boolean hasCoords, int rx, int rz) throws Exception {
        int[] out = new int[262144];
        short[] heights = new short[262144];
        java.util.Arrays.fill(heights, Short.MIN_VALUE);
        List<Integer> paletteColors = new ArrayList<>(128);
        int major = 0;
        int minor = 0;
        boolean hasFlag = false;
        int firstByte = in.readUnsignedByte();
        boolean isVersioned = (firstByte == 255);
        if (isVersioned) {
            major = in.readShort();
            minor = in.readShort();
            if (major == 2 && minor >= 5) {
                hasFlag = (in.readUnsignedByte() == 1);
            }
        }
        boolean oldLight = (minor < 5 || (major <= 2 && !hasFlag));
        boolean useFirst = !isVersioned;
        int savedFirst = firstByte;
        boolean anyWritten = false;

        while (true) {
            int tileByte;
            if (useFirst) {
                tileByte = savedFirst;
                useFirst = false;
            } else {
                try {
                    tileByte = in.readUnsignedByte();
                } catch (EOFException eof) {
                    break;
                }
            }
            int var12 = tileByte & 15;
            int var13 = (tileByte >> 4) & 15;
            for (int var14 = 0; var14 < 4; var14++) {
                for (int var15 = 0; var15 < 4; var15++) {
                    int var16 = in.readInt();
                    if (var16 == -1) {
                        continue;
                    }
                    for (int var17 = 0; var17 < 16; var17++) {
                        for (int var18 = 0; var18 < 16; var18++) {
                            int var19 = (var18 == 0 && var17 == 0) ? var16 : in.readInt();
                            BitReader var20 = new BitReader(var19);
                            boolean var21 = var20.get(1) == 1;
                            boolean var22 = var20.get(1) == 1;
                            int var23Raw = var20.get(2);
                            int var23 = oldLight ? var23Raw : 0;
                            var20.get(1);
                            var20.get(1);
                            boolean var24 = var20.get(1) == 0;
                            var20.skipToNextByte();
                            var20.get(4);
                            int var25;
                            if (var24) {
                                var25 = var20.get(8);
                            } else {
                                var20.get(8);
                                var25 = 0;
                            }
                            boolean var26 = var20.get(1) == 1;
                            boolean var27 = var20.get(1) == 1;
                            boolean var28 = var20.get(1) == 1;
                            boolean var29 = var20.get(1) == 1;
                            boolean var30 = (minor >= 4 && var20.get(1) == 1);
                            if (var24) {
                                var25 |= var20.get(4) << 8;
                                var25 &= 4095;
                                if ((var25 & 2048) != 0) {
                                    var25 |= 61440;
                                }
                            }
                            int pixelColor;
                            if (var21) {
                                if (major == 0) {
                                    in.readInt();
                                    pixelColor = AIR_COLOR;
                                } else if (var27) {
                                    pixelColor = readPaletteEntryColor(in);
                                    paletteColors.add(pixelColor);
                                } else {
                                    int idx = in.readInt();
                                    pixelColor = (idx >= 0 && idx < paletteColors.size()) ? paletteColors.get(idx) : AIR_COLOR;
                                }
                            } else {
                                pixelColor = GRASS_COLOR;
                            }
                            if (!var24) {
                                in.readUnsignedByte();
                            }
                            if (var30) {
                                in.readUnsignedByte();
                            }
                            if (var22) {
                                int var32 = in.readUnsignedByte();
                                for (int var33 = 0; var33 < var32; var33++) {
                                    int var34 = in.readInt();
                                    BitReader var35 = new BitReader(var34);
                                    boolean var36 = var35.get(1) == 0;
                                    boolean var37 = var35.get(1) == 1;
                                    boolean var38 = var35.get(1) == 1;
                                    boolean var39 = var35.get(1) == 1;
                                    var35.get(4);
                                    int var40Raw = var35.get(2);
                                    int var40 = oldLight ? var40Raw : 0;
                                    boolean var41 = var35.get(1) == 1;
                                    if (minor >= 8) {
                                        var35.get(4);
                                    }
                                    if (var36) {
                                        pixelColor = (pixelColor == AIR_COLOR)
                                                ? WATER_COLOR
                                                : blendColor(pixelColor, WATER_COLOR, 184);
                                    } else {
                                        int ovCol = AIR_COLOR;
                                        if (major == 0) {
                                            in.readInt();
                                        } else if (var41) {
                                            ovCol = readPaletteEntryColor(in);
                                            paletteColors.add(ovCol);
                                        } else {
                                            int ovIdx = in.readInt();
                                            if (ovIdx >= 0 && ovIdx < paletteColors.size()) {
                                                ovCol = paletteColors.get(ovIdx);
                                            }
                                        }
                                        if (ovCol != AIR_COLOR) {
                                            pixelColor = (pixelColor == AIR_COLOR)
                                                    ? ovCol
                                                    : blendColor(pixelColor, ovCol, 140);
                                        }
                                    }
                                    if (minor < 1 && var37) {
                                        in.readInt();
                                    }
                                    if (var40 == 2 || var38) {
                                        in.readInt();
                                    }
                                    if (minor < 8 && var39) {
                                        in.readInt();
                                    }
                                }
                            }
                            if (var23 == 3) {
                                in.readInt();
                            }
                            if ((var23 != 0 && var23 != 3) || var26) {
                                if (major < 4) {
                                    int bVal = in.readUnsignedByte();
                                    if (minor >= 3 && bVal >= 255) {
                                        in.readInt();
                                    }
                                } else if (var28) {
                                    if (var29) {
                                        in.readInt();
                                    } else {
                                        in.readUTF();
                                    }
                                } else {
                                    in.readInt();
                                }
                            }
                            int var32 = var13 * 64 + var14 * 16 + var17;
                            int var33 = var12 * 64 + var15 * 16 + var18;
                            if (var32 >= 0 && var32 < 512 && var33 >= 0 && var33 < 512) {
                                int pIdx = var33 * 512 + var32;
                                out[pIdx] = pixelColor;
                                heights[pIdx] = (short) var25;
                                anyWritten = true;
                            }
                        }
                    }
                    if (minor >= 4) {
                        in.readByte();
                    }
                    if (minor >= 6) {
                        in.readInt();
                        if (minor >= 7) {
                            in.readByte();
                        }
                    }
                }
            }
        }
        if (!anyWritten) {
            return null;
        }
        if (hasCoords) {
            REGION_HEIGHTS.put(regionKey(rx, rz), heights);
            Map3DMesh.ingest(rx, rz, heights, out);
        }
        // Apply subtle Minecraft-style north/south height-slope shading so .zip regions blend smoothly with .xwmc
        for (int z = 1; z < 512; z++) {
            int row = z * 512;
            int prevRow = (z - 1) * 512;
            for (int x = 0; x < 512; x++) {
                int c = out[row + x];
                if (c == 0) continue;
                int dh = heights[row + x] - heights[prevRow + x];
                if (dh == 0) continue;
                int mul = dh > 0 ? 280 : 225;
                int r = Math.min(255, ((c & 255) * mul) >> 8);
                int g = Math.min(255, (((c >> 8) & 255) * mul) >> 8);
                int b = Math.min(255, (((c >> 16) & 255) * mul) >> 8);
                out[row + x] = -16777216 | (b << 16) | (g << 8) | r;
            }
        }
        return out;
    }

    private static int readPaletteEntryColor(DataInputStream in) throws Exception {
        byte rootType = in.readByte();
        if (rootType != 10) {
            return AIR_COLOR;
        }
        in.readUTF();
        String name = readCompoundForName(in);
        if (name == null || name.isEmpty()) {
            return AIR_COLOR;
        }
        Integer cached = NAME_COLOR_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        int computed = computeColorForBlockName(name);
        NAME_COLOR_CACHE.put(name, computed);
        return computed;
    }

    private static int computeColorForBlockName(String name) {
        try {
            if ("minecraft:air".equals(name) || "minecraft:cave_air".equals(name) || "minecraft:void_air".equals(name)) {
                return AIR_COLOR;
            }
            if ("minecraft:water".equals(name) || "minecraft:bubble_column".equals(name)) {
                return WATER_COLOR;
            }
            if ("minecraft:grass_block".equals(name) || "minecraft:short_grass".equals(name) || "minecraft:grass".equals(name)) {
                return GRASS_COLOR;
            }
            ResourceLocation id = ResourceLocation.tryParse(name);
            if (id == null) {
                return AIR_COLOR;
            }
            Block block = BuiltInRegistries.BLOCK.getOptional(id).orElse(Blocks.AIR);
            return colorOf(block);
        } catch (Throwable t) {
            return -8421505;
        }
    }

    private static String readCompoundForName(DataInputStream in) throws Exception {
        String name = null;
        while (true) {
            byte tagType = in.readByte();
            if (tagType == 0) {
                break;
            }
            String key = in.readUTF();
            if (tagType == 8) {
                String val = in.readUTF();
                if ("Name".equals(key)) {
                    name = val;
                }
            } else {
                skipTagPayload(in, tagType);
            }
        }
        return name;
    }

    private static void skipTagPayload(DataInputStream in, byte tagType) throws Exception {
        switch (tagType) {
            case 1:
                in.readByte();
                break;
            case 2:
                in.readShort();
                break;
            case 3:
                in.readInt();
                break;
            case 4:
                in.readLong();
                break;
            case 5:
                in.readFloat();
                break;
            case 6:
                in.readDouble();
                break;
            case 7: {
                int len = in.readInt();
                if (len > 0) {
                    in.readFully(new byte[len]);
                }
                break;
            }
            case 8:
                in.readUTF();
                break;
            case 9: {
                byte elemType = in.readByte();
                int len = in.readInt();
                for (int i = 0; i < len; i++) {
                    skipTagPayload(in, elemType);
                }
                break;
            }
            case 10:
                readCompoundForName(in);
                break;
            case 11: {
                int len = in.readInt();
                for (int i = 0; i < len; i++) {
                    in.readInt();
                }
                break;
            }
            case 12: {
                int len = in.readInt();
                for (int i = 0; i < len; i++) {
                    in.readLong();
                }
                break;
            }
            default:
                break;
        }
    }

    private static int blendColor(int baseAbgr, int topAbgr, int topAlpha) {
        int inv = 255 - topAlpha;
        int br = baseAbgr & 255;
        int bg = (baseAbgr >> 8) & 255;
        int bb = (baseAbgr >> 16) & 255;
        int tr = topAbgr & 255;
        int tg = (topAbgr >> 8) & 255;
        int tb = (topAbgr >> 16) & 255;
        int r = (br * inv + tr * topAlpha) / 255;
        int g = (bg * inv + tg * topAlpha) / 255;
        int b = (bb * inv + tb * topAlpha) / 255;
        return -16777216 | (b << 16) | (g << 8) | r;
    }

    private static int colorOf(Block block) {
        try {
            int rgb;
            if (block == null || block == Blocks.AIR) {
                return AIR_COLOR;
            } else if (block == Blocks.WATER) {
                return WATER_COLOR;
            } else {
                MapColor mc = block.defaultBlockState().getMapColor(null, BlockPos.ZERO);
                if (mc == null || mc.col == 0) {
                    return AIR_COLOR;
                }
                rgb = mc.col;
            }
            int r = (rgb >> 16) & 255;
            int g = (rgb >> 8) & 255;
            int b = rgb & 255;
            return -16777216 | (b << 16) | (g << 8) | r;
        } catch (Throwable t) {
            return -8421505;
        }
    }

    static final class BitReader {
        private final int data;
        private int position;

        BitReader(int data) {
            this.data = data;
        }

        int get(int bits) {
            int val = (this.data >>> this.position) & ((1 << bits) - 1);
            this.position += bits;
            return val;
        }

        void skipToNextByte() {
            this.position = ((this.position >> 3) + 1) << 3;
        }
    }
}
