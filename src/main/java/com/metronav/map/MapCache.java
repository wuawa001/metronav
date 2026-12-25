package com.metronav.map;

import com.metronav.MetroNavConfig;
import com.metronav.nav.RailwayIndex;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.client.multiplayer.ClientLevel;

public class MapCache {
    public static final int SIZE = 512;
    public static final int GRID = 6;
    public static final int TEX_SIZE = 3072;
    public static final ResourceLocation BASE_LOC = new ResourceLocation("metronav", "map_base");
    public static final ResourceLocation OVERLAY_LOC = new ResourceLocation("metronav", "map_overlay");

    private static final MapCache INSTANCE = new MapCache();

    public static MapCache get() {
        return INSTANCE;
    }

    public static final class RegionTile {
        public final int rx;
        public final int rz;
        public final ResourceLocation loc;
        public final NativeImage img;
        public final DynamicTexture tex;

        public RegionTile(int rx, int rz, ResourceLocation loc, NativeImage img, DynamicTexture tex) {
            this.rx = rx;
            this.rz = rz;
            this.loc = loc;
            this.img = img;
            this.tex = tex;
        }
    }

    private static final int MAX_REGION_TILES = 640;

    private final Map<Long, RegionTile> regionTiles = new LinkedHashMap<>(256, 0.75f, true);
    private final Set<Long> xaeroApplied = new HashSet<>();
    private final Set<Long> dirtyTexRegions = new HashSet<>();
    private final Map<Long, Long> dirty3dRegions = new HashMap<>();
    private final AtomicBoolean detectInFlight = new AtomicBoolean(false);
    private int detectBackoffStep = 0;
    private int viewMinRx = 0, viewMaxRx = 0, viewMinRz = 0, viewMaxRz = 0;
    private boolean viewBoundsSet = false;
    private long lastSampleTileKey = Long.MIN_VALUE;
    private RegionTile lastSampleTile = null;

    private NativeImage base;
    private NativeImage overlay;
    private DynamicTexture baseTex;
    private DynamicTexture overlayTex;
    private boolean registered;
    private boolean baseDirty;
    private boolean overlayDirty;
    private int anchorX;
    private int anchorZ;
    private boolean regionSet;
    private final Map<Long, ChunkSample> cache = new HashMap<>();
    private final List<Long> pending = new ArrayList<>();
    private RailwayIndex index;
    private XaeroMapSource xaero;
    private int texSize = 512;
    private String lastWorldKey = "";
    private long lastBgTickMs = 0L;
    private long lastDetectTryMs = 0L;

    public MapCache() {
    }

    public XaeroMapSource getXaero() {
        return this.xaero;
    }

    public Collection<RegionTile> getRegionTiles() {
        return this.regionTiles.values();
    }

    public boolean hasRegionTiles() {
        return !this.regionTiles.isEmpty();
    }

    public boolean hasRegionTile(int rx, int rz) {
        return this.regionTiles.containsKey(key(rx, rz));
    }

    /** 读取已加载的 Xaero 512x512 缓存瓦片像素（ABGR；alpha==0 表示无缓存数据）。 */
    public int sampleMapABGR(int x, int z) {
        long k = key(x >> 9, z >> 9);
        RegionTile tile = (k == this.lastSampleTileKey) ? this.lastSampleTile : null;
        if (tile == null) {
            tile = this.regionTiles.get(k);
            if (tile == null || tile.img == null) {
                return 0;
            }
            this.lastSampleTileKey = k;
            this.lastSampleTile = tile;
        }
        try {
            return tile.img.getPixelRGBA(x & 511, z & 511);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 读取已解析的 Xaero 区域精确地表高度（无数据时返回 Integer.MIN_VALUE）。 */
    public int sampleMapHeight(int x, int z) {
        return XaeroRegionReader.sampleHeight(x, z);
    }

    public void checkWorldChange(Minecraft client) {
        if (client == null || client.level == null) {
            return;
        }
        ResourceLocation dim = client.level.dimension() != null
                ? client.level.dimension().location()
                : null;
        String xaeroKey = XaeroLiveBridge.getActiveWorldKey();
        String key = (dim != null ? dim.toString() : "null")
                + "@" + System.identityHashCode(client.level)
                + "#" + xaeroKey;
        if (!key.equals(this.lastWorldKey)) {
            this.lastWorldKey = key;
            this.lastDetectTryMs = 0L;
            this.detectBackoffStep = 0;
            this.viewBoundsSet = false;
            this.regionSet = false;
            this.texSize = 512;
            if (this.xaero != null) {
                this.xaero.dispose();
            }
            this.xaero = null;
            this.xaeroApplied.clear();
            this.dirtyTexRegions.clear();
            if (!this.regionTiles.isEmpty()) {
                for (RegionTile tile : this.regionTiles.values()) {
                    try {
                        if (client.getTextureManager() != null && tile.loc != null) {
                            client.getTextureManager().release(tile.loc);
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        if (tile.tex != null) {
                            tile.tex.close();
                        }
                    } catch (Throwable ignored) {
                    }
                }
                this.regionTiles.clear();
            }
            this.lastSampleTileKey = Long.MIN_VALUE;
            this.lastSampleTile = null;
            this.dirty3dRegions.clear();
            if (this.registered) {
                try {
                    if (client.getTextureManager() != null) {
                        client.getTextureManager().release(BASE_LOC);
                        client.getTextureManager().release(OVERLAY_LOC);
                    }
                } catch (Throwable ignored) {
                }
            }
            try {
                if (this.baseTex != null) this.baseTex.close();
            } catch (Throwable ignored) {
            }
            try {
                if (this.overlayTex != null) this.overlayTex.close();
            } catch (Throwable ignored) {
            }
            this.baseTex = null;
            this.overlayTex = null;
            this.base = null;
            this.overlay = null;
            this.registered = false;
            this.baseDirty = false;
            this.overlayDirty = false;
            this.cache.clear();
            this.pending.clear();
            Map3DBuildings.resetForLevel(System.identityHashCode(client.level));
            XaeroRegionReader.clearHeights();
        }
    }

    public void setViewBounds(int minRx, int maxRx, int minRz, int maxRz) {
        this.viewMinRx = minRx;
        this.viewMaxRx = maxRx;
        this.viewMinRz = minRz;
        this.viewMaxRz = maxRz;
        this.viewBoundsSet = true;
    }

    /** Runs XaeroMapSource.detect off the render thread to eliminate periodic 2s Files.walk hitches. */
    public void triggerAsyncDetect(Minecraft client, boolean force) {
        if (client == null || client.level == null) return;
        if (!force && this.xaero != null) return;
        if (!this.detectInFlight.compareAndSet(false, true)) return;
        final String expectedWorldKey = this.lastWorldKey;
        XaeroMapSource.runAsync(() -> {
            try {
                XaeroMapSource detected = XaeroMapSource.detect(client);
                client.execute(() -> {
                    if (!expectedWorldKey.equals(this.lastWorldKey)) return;
                    if (detected != null) {
                        if (force) {
                            if (this.xaero != null) {
                                this.xaero.dispose();
                            }
                            this.xaero = null;
                        }
                        setXaero(detected);
                        this.detectBackoffStep = 0;
                    } else {
                        this.detectBackoffStep = Math.min(4, this.detectBackoffStep + 1);
                    }
                });
            } catch (Throwable ignored) {
            } finally {
                this.detectInFlight.set(false);
            }
        });
    }

    public void backgroundTick(Minecraft client) {
        if (client == null || client.level == null || client.player == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - this.lastBgTickMs < 50L) {
            return;
        }
        this.lastBgTickMs = now;
        checkWorldChange(client);
        Map3DBuildings.backgroundTick(client);
        long backoffMs = switch (this.detectBackoffStep) {
            case 0 -> 2000L;
            case 1 -> 5000L;
            case 2 -> 12000L;
            default -> 30000L;
        };
        if (this.xaero == null && now - this.lastDetectTryMs >= backoffMs) {
            this.lastDetectTryMs = now;
            triggerAsyncDetect(client, false);
        }
        flushDirtyTextures();
        if (this.xaero != null && !MetroNavConfig.get().schematicMapMode) {
            // While MapScreen is closed, keep only the player's local 3x3 ring uploaded (for RoadGraph height sampling)
            int prx = Math.floorDiv((int) Math.floor(client.player.getX()), 512);
            int prz = Math.floorDiv((int) Math.floor(client.player.getZ()), 512);
            uploadXaeroRegionBox(client, prx - 1, prx + 1, prz - 1, prz + 1, 1);
        }
        flushDirty3dRegions(now);
    }

    private void flushDirtyTextures() {
        if (this.dirtyTexRegions.isEmpty()) return;
        for (Long k : this.dirtyTexRegions) {
            RegionTile tile = this.regionTiles.get(k);
            if (tile != null && tile.tex != null) {
                tile.tex.upload();
            }
        }
        this.dirtyTexRegions.clear();
    }

    /** 实时应用服务端推送的 16x16 区块颜色与高度补丁：即时更新 2D 纹理与避障高度，并节流重建该区域 3D 建筑网格。 */
    public void applyLiveChunkPatch(Minecraft client, int cx, int cz, int[] abgr256, short[] h256) {
        if (client == null || client.level == null || abgr256 == null || abgr256.length < 256) {
            return;
        }
        checkWorldChange(client);
        XaeroRegionReader.patchChunkHeight(cx, cz, h256);

        int rx = cx >> 5;
        int rz = cz >> 5;
        long k = key(rx, rz);
        RegionTile tile = this.regionTiles.get(k);
        if (tile == null) {
            if (ServerMapSync.get().isRegionPending(rx, rz) || client.getTextureManager() == null) {
                return;
            }
            NativeImage img = new NativeImage(NativeImage.Format.RGBA, 512, 512, false);
            img.fillRect(0, 0, 512, 512, 0);
            DynamicTexture tex = new DynamicTexture(img);
            String rxs = rx < 0 ? "m" + (-rx) : String.valueOf(rx);
            String rzs = rz < 0 ? "m" + (-rz) : String.valueOf(rz);
            ResourceLocation loc = new ResourceLocation("metronav", "xreg_" + rxs + "_" + rzs);
            client.getTextureManager().register(loc, tex);
            tile = new RegionTile(rx, rz, loc, img, tex);
            this.regionTiles.put(k, tile);
            evictExcessRegionTiles(client);
        }
        int gx0 = (cx & 31) << 4;
        int gz0 = (cz & 31) << 4;
        for (int lz = 0; lz < 16; lz++) {
            int srcRow = lz << 4;
            int gz = gz0 + lz;
            for (int lx = 0; lx < 16; lx++) {
                tile.img.setPixelRGBA(gx0 + lx, gz, abgr256[srcRow + lx]);
            }
        }
        this.dirtyTexRegions.add(k);
        if (MetroNavConfig.get().map3dBuildings) {
            this.dirty3dRegions.put(k, System.currentTimeMillis());
        }
    }

    private void flushDirty3dRegions(long now) {
        if (this.dirty3dRegions.isEmpty()) return;
        if (!MetroNavConfig.get().map3dBuildings) {
            this.dirty3dRegions.clear();
            return;
        }
        Long picked = null;
        for (Map.Entry<Long, Long> e : this.dirty3dRegions.entrySet()) {
            if (now - e.getValue() >= 1000L) {
                picked = e.getKey();
                break;
            }
        }
        if (picked == null) return;
        this.dirty3dRegions.remove(picked);
        int rx = cxOf(picked);
        int rz = czOf(picked);
        RegionTile tile = this.regionTiles.get(picked);
        short[] heights = XaeroRegionReader.getRegionHeights(rx, rz);
        if (tile == null || tile.img == null || heights == null) return;
        int[] pixels = new int[262144];
        for (int z = 0; z < 512; z++) {
            int row = z << 9;
            for (int x = 0; x < 512; x++) {
                pixels[row | x] = tile.img.getPixelRGBA(x, z);
            }
        }
        short[] hCopy = heights.clone();
        Map3DMesh.submitIngest(rx, rz, hCopy, pixels);
    }

    /** 服务端地图流式同步完成某个 512x512 区域时即时接入 2D 纹理、3D 建筑网格与路网高度表。 */
    public void onServerRegionReady(Minecraft client, int rx, int rz, Path file) {
        if (client == null || client.level == null || file == null) {
            return;
        }
        checkWorldChange(client);
        if (this.xaero == null) {
            XaeroMapSource src = XaeroMapSource.forServerRegion(file.getParent(), rx, rz);
            if (src != null) {
                setXaero(src);
            }
            return;
        }
        if (this.xaero.addServerRegion(rx, rz, file)) {
            this.xaeroApplied.remove(key(rx, rz));
        }
    }

    public void setIndex(RailwayIndex newIndex) {
        if (this.index == newIndex) {
            return;
        }
        this.index = newIndex;
        if (this.xaero == null && this.regionSet && this.overlay != null) {
            stampRoutes();
            this.overlayDirty = true;
        }
    }

    public void setXaero(XaeroMapSource src) {
        if (src != null && this.xaero != null) {
            return;
        }
        this.xaero = src;
        this.xaeroApplied.clear();
        this.texSize = src != null ? TEX_SIZE : 512;
        if (src != null) {
            this.regionSet = true;
        }
    }

    public int texSize() {
        return this.texSize;
    }

    public int regionX0() {
        return this.anchorX - this.texSize / 2;
    }

    public int regionZ0() {
        return this.anchorZ - this.texSize / 2;
    }

    public int baseTexture() {
        return this.baseTex != null ? this.baseTex.getId() : -1;
    }

    public boolean ready() {
        if (this.xaero != null) {
            return !this.regionTiles.isEmpty();
        }
        return this.registered;
    }

    public void updateRegion(ClientLevel level, int viewCX, int viewCZ) {
        if (this.xaero != null) {
            // In Xaero mode, EVERY region in the world has its own permanent 512x512 RegionTile texture!
            // Never reset or wipe when panning with the mouse!
            this.regionSet = true;
            return;
        }
        if (!this.regionSet || this.base == null || this.overlay == null) {
            this.anchorX = viewCX;
            this.anchorZ = viewCZ;
            this.texSize = 512;
            this.regionSet = true;
            this.base = new NativeImage(NativeImage.Format.RGBA, 512, 512, false);
            this.overlay = new NativeImage(NativeImage.Format.RGBA, 512, 512, false);
            this.overlay.fillRect(0, 0, this.texSize, this.texSize, 0);
            rebuildQueue();
            stampRoutes();
            this.baseDirty = true;
            this.overlayDirty = true;
            return;
        }
        if (Math.abs(viewCX - this.anchorX) > 128 || Math.abs(viewCZ - this.anchorZ) > 128) {
            this.anchorX = viewCX;
            this.anchorZ = viewCZ;
            this.base.fillRect(0, 0, this.texSize, this.texSize, 0);
            this.overlay.fillRect(0, 0, this.texSize, this.texSize, 0);
            rebuildQueue();
            stampRoutes();
            this.baseDirty = true;
            this.overlayDirty = true;
        }
    }

    public void update(Minecraft client) {
        if (client == null || client.level == null) {
            return;
        }
        if (this.xaero != null) {
            flushDirtyTextures();
            if (this.viewBoundsSet) {
                // Viewport-driven loading (+1 ring) prevents eager full-world VRAM bloat and >640 eviction thrash
                int spanX = this.viewMaxRx - this.viewMinRx + 3;
                int spanZ = this.viewMaxRz - this.viewMinRz + 3;
                if ((long) spanX * (long) spanZ <= 400L) {
                    uploadXaeroRegionBox(client, this.viewMinRx - 1, this.viewMaxRx + 1,
                            this.viewMinRz - 1, this.viewMaxRz + 1, 2);
                } else {
                    uploadReadyXaeroRegions(client, 2);
                }
            } else {
                uploadReadyXaeroRegions(client, 2);
            }
            flushDirty3dRegions(System.currentTimeMillis());
            return;
        }
        if (!this.regionSet || this.base == null) {
            return;
        }
        ClientLevel level = client.level;
        long now = System.currentTimeMillis();
        int budget = 4096;
        while (budget >= 256 && !this.pending.isEmpty()) {
            long k = this.pending.remove(0);
            int cx = cxOf(k);
            int cz = czOf(k);
            ChunkSample s = this.cache.get(k);
            if (s != null && now - s.time < 30000L) {
                writeSampleToBase(k, s.rgba);
                continue;
            }
            if (!level.getChunkSource().hasChunk(cx, cz)) {
                continue;
            }
            if (s == null) {
                s = new ChunkSample();
                this.cache.put(k, s);
            }
            sampleChunk(level, cx, cz, s);
            s.time = now;
            writeSampleToBase(k, s.rgba);
            budget -= 256;
        }
        if (this.pending.isEmpty()) {
            int x0 = regionX0();
            int z0 = regionZ0();
            for (int cx = x0 >> 4; cx <= (x0 + 512 - 1) >> 4 && this.pending.size() < 64; cx++) {
                for (int cz = z0 >> 4; cz <= (z0 + 512 - 1) >> 4 && this.pending.size() < 64; cz++) {
                    if (!level.getChunkSource().hasChunk(cx, cz)) {
                        continue;
                    }
                    long k = key(cx, cz);
                    ChunkSample s = this.cache.get(k);
                    if (s == null || now - s.time > 30000L) {
                        this.pending.add(k);
                    }
                }
            }
        }
        if (!this.registered) {
            this.baseTex = new DynamicTexture(this.base);
            this.overlayTex = new DynamicTexture(this.overlay);
            client.getTextureManager().register(BASE_LOC, this.baseTex);
            client.getTextureManager().register(OVERLAY_LOC, this.overlayTex);
            this.registered = true;
            this.baseDirty = false;
            this.overlayDirty = false;
            return;
        }
        if (this.baseDirty) {
            this.baseTex.upload();
            this.baseDirty = false;
        }
        if (this.overlayDirty) {
            this.overlayTex.upload();
            this.overlayDirty = false;
        }
    }

    private void uploadXaeroRegionBox(Minecraft client, int minRx, int maxRx, int minRz, int maxRz, int maxUploads) {
        if (this.xaero == null || client.getTextureManager() == null || maxUploads <= 0) {
            return;
        }
        int remaining = maxUploads;
        for (int rx = minRx; rx <= maxRx && remaining > 0; rx++) {
            for (int rz = minRz; rz <= maxRz && remaining > 0; rz++) {
                if (!this.xaero.hasRegion(rx, rz)) continue;
                if (tryUploadOneXaeroRegion(client, rx, rz)) {
                    remaining--;
                }
            }
        }
    }

    private void uploadReadyXaeroRegions(Minecraft client, int maxUploadsPerTick) {
        if (this.xaero == null || client.getTextureManager() == null) {
            return;
        }
        List<long[]> all = this.xaero.getAllRegions();
        // Avoid thrashing above MAX_REGION_TILES when zoomed all the way out on mega-worlds
        int cap = Math.min(all.size(), MAX_REGION_TILES - 32);
        int remaining = maxUploadsPerTick;
        for (int idx = 0; idx < cap && remaining > 0; idx++) {
            long[] reg = all.get(idx);
            if (tryUploadOneXaeroRegion(client, (int) reg[0], (int) reg[1])) {
                remaining--;
            }
        }
    }

    private boolean tryUploadOneXaeroRegion(Minecraft client, int rx, int rz) {
        long k = key(rx, rz);
        if (this.xaeroApplied.contains(k)) {
            return false;
        }
        if (this.xaero.isConfirmedEmpty(rx, rz)) {
            this.xaeroApplied.add(k);
            return false;
        }
        this.xaero.request(rx, rz);
        int[] px = this.xaero.pollReady(rx, rz);
        if (px == null) {
            return false;
        }
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, 512, 512, false);
        for (int i = 0; i < 262144; i++) {
            img.setPixelRGBA(i & 511, i >>> 9, px[i]);
        }
        DynamicTexture tex = new DynamicTexture(img);
        String rxs = rx < 0 ? "m" + (-rx) : String.valueOf(rx);
        String rzs = rz < 0 ? "m" + (-rz) : String.valueOf(rz);
        ResourceLocation loc = new ResourceLocation("metronav", "xreg_" + rxs + "_" + rzs);
        RegionTile prev = this.regionTiles.get(k);
        if (prev != null) {
            try {
                if (prev.loc != null) client.getTextureManager().release(prev.loc);
            } catch (Throwable ignored) {}
            try {
                if (prev.tex != null) prev.tex.close();
            } catch (Throwable ignored) {}
        }
        client.getTextureManager().register(loc, tex);
        this.regionTiles.put(k, new RegionTile(rx, rz, loc, img, tex));
        evictExcessRegionTiles(client);
        if (k == this.lastSampleTileKey) {
            this.lastSampleTileKey = Long.MIN_VALUE;
            this.lastSampleTile = null;
        }
        this.xaeroApplied.add(k);
        this.xaero.markUploaded(rx, rz);
        return true;
    }

    /** 超出宽松上限（640 区域，远高于全城 178 区域）时按 LRU 淘汰最久未访问的瓦片并释放显存。 */
    private void evictExcessRegionTiles(Minecraft client) {
        if (this.regionTiles.size() <= MAX_REGION_TILES) {
            return;
        }
        java.util.Iterator<Map.Entry<Long, RegionTile>> it = this.regionTiles.entrySet().iterator();
        while (this.regionTiles.size() > MAX_REGION_TILES && it.hasNext()) {
            Map.Entry<Long, RegionTile> e = it.next();
            long ek = e.getKey();
            RegionTile old = e.getValue();
            it.remove();
            this.xaeroApplied.remove(ek);
            if (this.xaero != null && old != null) {
                this.xaero.evictUploaded(old.rx, old.rz);
            }
            if (ek == this.lastSampleTileKey) {
                this.lastSampleTileKey = Long.MIN_VALUE;
                this.lastSampleTile = null;
            }
            if (old != null) {
                try {
                    if (client != null && client.getTextureManager() != null && old.loc != null) {
                        client.getTextureManager().release(old.loc);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    if (old.tex != null) old.tex.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) ^ ((long) cz & 0xFFFFFFFFL);
    }

    private static int cxOf(long k) {
        return (int) (k >> 32);
    }

    private static int czOf(long k) {
        return (int) k;
    }

    private void rebuildQueue() {
        this.pending.clear();
        List<Long> all = new ArrayList<>();
        int x0 = regionX0();
        int z0 = regionZ0();
        for (int cx = x0 >> 4; cx <= (x0 + 512 - 1) >> 4; cx++) {
            for (int cz = z0 >> 4; cz <= (z0 + 512 - 1) >> 4; cz++) {
                all.add(key(cx, cz));
            }
        }
        int ax = this.anchorX;
        int az = this.anchorZ;
        all.sort((a, b) -> {
            double da = Math.pow(cxOf(a) * 16.0 + 8.0 - ax, 2.0) + Math.pow(czOf(a) * 16.0 + 8.0 - az, 2.0);
            double db = Math.pow(cxOf(b) * 16.0 + 8.0 - ax, 2.0) + Math.pow(czOf(b) * 16.0 + 8.0 - az, 2.0);
            return Double.compare(da, db);
        });
        this.pending.addAll(all);
    }

    private void writeSampleToBase(long k, int[] rgba) {
        int bx = (cxOf(k) << 4) - regionX0();
        int bz = (czOf(k) << 4) - regionZ0();
        if (bx < -16 || bz < -16 || bx >= 512 || bz >= 512) {
            return;
        }
        for (int lz = 0; lz < 16; lz++) {
            int py = bz + lz;
            if (py < 0 || py >= 512) {
                continue;
            }
            for (int lx = 0; lx < 16; lx++) {
                int px = bx + lx;
                if (px < 0 || px >= 512) {
                    continue;
                }
                this.base.setPixelRGBA(px, py, rgba[lz * 16 + lx]);
            }
        }
        this.baseDirty = true;
    }

    private void sampleChunk(ClientLevel level, int cx, int cz, ChunkSample out) {
        LevelChunk chunk = level.getChunk(cx, cz);
        int minY = level.getMinBuildHeight();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int bx0 = cx << 4;
        int bz0 = cz << 4;
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int color = 0;
                int topY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
                if (topY >= minY) {
                    pos.set(bx0 + lx, topY, bz0 + lz);
                    BlockState state = chunk.getBlockState(pos);
                    for (int step = 0; step <= 4 && state.isAir(); step++) {
                        pos.set(bx0 + lx, topY - step, bz0 + lz);
                        state = chunk.getBlockState(pos);
                    }
                    if (!state.isAir()) {
                        if (state.is(Blocks.WATER)) {
                            color = pack(255, 63, 111, 118);
                        } else {
                            MapColor mc = state.getMapColor(level, pos);
                            int r = (mc.col >> 16) & 0xFF;
                            int g = (mc.col >> 8) & 0xFF;
                            int b = mc.col & 0xFF;
                            if (isTintable(state)) {
                                try {
                                    int tint = Minecraft.getInstance().getBlockColors().getColor(state, level, pos, 0);
                                    r = (tint >> 16) & 0xFF;
                                    g = (tint >> 8) & 0xFF;
                                    b = tint & 0xFF;
                                } catch (Throwable ignored) {
                                }
                            }
                            color = pack(255, r, g, b);
                        }
                    }
                }
                out.rgba[lz * 16 + lx] = color;
            }
        }
    }

    private static boolean isTintable(BlockState state) {
        return state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.OAK_LEAVES)
                || state.is(Blocks.SPRUCE_LEAVES)
                || state.is(Blocks.BIRCH_LEAVES)
                || state.is(Blocks.JUNGLE_LEAVES)
                || state.is(Blocks.ACACIA_LEAVES)
                || state.is(Blocks.DARK_OAK_LEAVES)
                || state.is(Blocks.MANGROVE_LEAVES)
                || state.is(Blocks.AZALEA_LEAVES)
                || state.is(Blocks.FLOWERING_AZALEA_LEAVES)
                || state.is(Blocks.CHERRY_LEAVES)
                || state.is(Blocks.VINE);
    }

    private static int pack(int a, int r, int g, int b) {
        return (a << 24) | (b << 16) | (g << 8) | r;
    }

    private void stampRoutes() {
        if (this.overlay == null) {
            return;
        }
        this.overlay.fillRect(0, 0, this.texSize, this.texSize, 0);
        if (this.index == null) {
            return;
        }
        int x0 = regionX0();
        int z0 = regionZ0();
        int count = 0;
        for (RailwayIndex.RouteNode route : this.index.routes.values()) {
            if (count++ >= 100) {
                continue;
            }
            if (route.stationIds.size() > 48) {
                continue;
            }
            int r = (route.color >> 16) & 0xFF;
            int g = (route.color >> 8) & 0xFF;
            int b = route.color & 0xFF;
            int packed = pack(170, r, g, b);
            List<Long> sids = route.stationIds;
            for (int i = 0; i + 1 < sids.size(); i++) {
                RailwayIndex.StationNode a = this.index.stations.get(sids.get(i));
                RailwayIndex.StationNode bNode = this.index.stations.get(sids.get(i + 1));
                if (a != null && bNode != null) {
                    stampLine(packed, a.x - x0, a.z - z0, bNode.x - x0, bNode.z - z0);
                }
            }
            if (route.circular && sids.size() >= 2) {
                RailwayIndex.StationNode last = this.index.stations.get(sids.get(sids.size() - 1));
                RailwayIndex.StationNode first = this.index.stations.get(sids.get(0));
                if (last != null && first != null) {
                    stampLine(packed, last.x - x0, last.z - z0, first.x - x0, first.z - z0);
                }
            }
        }
    }

    private void stampLine(int color, double x0, double z0, double x1, double z1) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double[] t = new double[]{0.0, 1.0};
        if (!clipAxis(x0, dx, t)) {
            return;
        }
        if (!clipAxis(z0, dz, t)) {
            return;
        }
        double cx0 = x0 + dx * t[0];
        double cz0 = z0 + dz * t[0];
        double cx1 = x0 + dx * t[1];
        double cz1 = z0 + dz * t[1];
        int steps = (int) Math.ceil(Math.max(Math.abs(cx1 - cx0), Math.abs(cz1 - cz0)));
        if (steps <= 0) {
            return;
        }
        for (int i = 0; i <= steps; i++) {
            int px = (int) Math.round(cx0 + (cx1 - cx0) * i / steps);
            int pz = (int) Math.round(cz0 + (cz1 - cz0) * i / steps);
            if (px >= 0 && pz >= 0 && px < this.texSize && pz < this.texSize) {
                this.overlay.setPixelRGBA(px, pz, color);
            }
        }
    }

    private boolean clipAxis(double p, double d, double[] t) {
        if (d == 0.0) {
            return p >= 0.0 && p < this.texSize;
        }
        double t0 = (0.0 - p) / d;
        double t1 = ((this.texSize - 1) - p) / d;
        if (d > 0.0) {
            t[0] = Math.max(t[0], t0);
            t[1] = Math.min(t[1], t1);
        } else {
            t[0] = Math.max(t[0], t1);
            t[1] = Math.min(t[1], t0);
        }
        return t[0] <= t[1];
    }

    static final class ChunkSample {
        long time;
        final int[] rgba = new int[256];
    }
}
