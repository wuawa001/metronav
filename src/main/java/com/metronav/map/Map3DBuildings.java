package com.metronav.map;

import com.metronav.MetroNavConfig;
import com.metronav.gui.NavTheme;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;
import org.joml.Matrix4f;

/**
 * 交互地图真 3D 立体建筑渲染引擎（配合 52° 倾斜地图投影，高德 / Apple Maps 3D 城市沙盘风格）。
 *
 * <p>核心特性：
 * <ul>
 *   <li>后台持续记录玩家途经的实时区块（LRU 缓存 2048 个区块，覆盖约 720×720 格城区），无需打开地图即可积累 3D 城市高度；</li>
 *   <li>同时采样真实屋顶颜色与外墙立面颜色（顶面下探 3 格），还原砖墙/混凝土/玻璃幕墙真实质感；</li>
 *   <li>跨区块无缝拼接 + 统一城市地面基准（{@code cityGroundY}），彻底消除区块接缝与高度断层；</li>
 *   <li>单批次 {@code QUADS} 绘制投影阴影、东/南立体立面、高层水平楼层光带与屋顶 + 单批次 {@code DEBUG_LINES} 绘制锐利 3D 建筑棱线。</li>
 * </ul>
 */
public final class Map3DBuildings {
    private Map3DBuildings() {}

    public static final class BuildingBox {
        public final float x0, z0, x1, z1;
        public final int height;
        public final int roofRgb;
        public final int wallRgb;

        public BuildingBox(float x0, float z0, float x1, float z1, int height, int roofRgb) {
            this(x0, z0, x1, z1, height, roofRgb, roofRgb);
        }

        public BuildingBox(float x0, float z0, float x1, float z1, int height, int roofRgb, int wallRgb) {
            this.x0 = x0;
            this.z0 = z0;
            this.x1 = x1;
            this.z1 = z1;
            this.height = height;
            this.roofRgb = roofRgb;
            this.wallRgb = wallRgb;
        }
    }

    /** 单个 16×16 区块的 8×8（每格 2×2 方块）原始高度与屋顶/外墙颜色缓存。 */
    private static final class ChunkGrid {
        final short[] topY = new short[64];
        final int[] roofRgb = new int[64];
        final int[] wallRgb = new int[64];
        final long sampledAtMs;
        final int minGroundY;

        ChunkGrid(long sampledAtMs, int minGroundY) {
            this.sampledAtMs = sampledAtMs;
            this.minGroundY = minGroundY;
        }
    }

    private static final int MAX_CACHED_CHUNKS = 2048;
    private static final long RESAMPLE_INTERVAL_MS = 90000L;
    private static final int MAX_CHUNKS_PER_FRAME = 3;
    private static final long STITCH_MIN_INTERVAL_MS = 220L;
    private static final int STITCH_PAD_CHUNKS = 3;
    private static final int MAX_RENDER_BOXES = 650;
    private static final int MAX_EDGE_BOXES = 320;
    private static final short NO_HEIGHT = Short.MIN_VALUE;

    private static final Map<Long, ChunkGrid> LIVE_GRIDS = new LinkedHashMap<Long, ChunkGrid>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, ChunkGrid> eldest) {
            return size() > MAX_CACHED_CHUNKS;
        }
    };
    private static final Map<Long, List<BuildingBox>> XAERO_REGION_BOXES = new ConcurrentHashMap<>();

    private static int lastLevelId = 0;
    private static long lastBgSampleMs = 0L;
    private static int bgRingCursor = 0;

    // 跨区块无缝合批结果缓存（带外扩缓冲窗与节流，拖动地图/逐帧采样时不重复全量拼接）
    private static int dataVersion = 0;
    private static int cachedMinCx, cachedMaxCx, cachedMinCz, cachedMaxCz, cachedStep, cachedGroundY, cachedVersion = -1;
    private static long lastStitchMs = 0L;
    private static List<BuildingBox> cachedMergedBoxes = List.of();

    // 渲染线程复用缓冲（零每帧数组/Comparator 分配）
    private static final BuildingBox[] RENDER_BOXES = new BuildingBox[MAX_RENDER_BOXES];
    private static final double[] RENDER_KEYS = new double[MAX_RENDER_BOXES];
    private static final int[] HIST_SCRATCH = new int[512];
    private static final int[] LIVE_GROUND_HIST = new int[512];

    private static long chunkKey(int cx, int cz) {
        return (((long) cx) << 32) ^ (cz & 0xffffffffL);
    }

    public static void clear() {
        resetForLevel(0);
    }

    public static void resetForLevel(int levelId) {
        LIVE_GRIDS.clear();
        XAERO_REGION_BOXES.clear();
        Map3DMesh.clear();
        cachedMergedBoxes = List.of();
        cachedVersion = -1;
        lastLevelId = levelId;
    }

    /** 后台轻量采样：玩家在城市中行驶/步行时自动记录周边已加载区块的 3D 建筑高度。 */
    public static void backgroundTick(Minecraft client) {
        if (client == null || client.level == null || client.player == null || !MetroNavConfig.get().map3dBuildings) {
            return;
        }
        if (Map3DMesh.hasAny()) {
            return; // Xaero 纹理网格模式不需要实时区块采样
        }
        long now = System.currentTimeMillis();
        if (now - lastBgSampleMs < 500L) {
            return;
        }
        lastBgSampleMs = now;
        int lid = System.identityHashCode(client.level);
        if (lid != lastLevelId) {
            resetForLevel(lid);
        }
        int pcx = ((int) Math.floor(client.player.getX())) >> 4;
        int pcz = ((int) Math.floor(client.player.getZ())) >> 4;
        int radius = 7;
        int diameter = radius * 2 + 1;
        int total = diameter * diameter;
        int budget = 2;
        for (int tries = 0; tries < total && budget > 0; tries++) {
            int idx = (bgRingCursor++) % total;
            int dx = (idx % diameter) - radius;
            int dz = (idx / diameter) - radius;
            int cx = pcx + dx;
            int cz = pcz + dz;
            long k = chunkKey(cx, cz);
            ChunkGrid prev = LIVE_GRIDS.get(k);
            if (prev != null && now - prev.sampledAtMs < RESAMPLE_INTERVAL_MS) {
                continue;
            }
            if (!client.level.getChunkSource().hasChunk(cx, cz)) {
                continue;
            }
            LIVE_GRIDS.put(k, sampleLiveChunk(client.level, cx, cz, now));
            dataVersion++;
            budget--;
        }
    }

    /** 由 Xaero .xwmc / .zip 解码线程回填远景 512×512 区域的 3D 建筑体块。 */
    public static void ingestXaeroRegionHeights(int rx, int rz, short[] heights, int[] abgrPixels) {
        if (heights == null || heights.length < 262144 || abgrPixels == null || abgrPixels.length < 262144) {
            return;
        }
        try {
            int gridN = 128;
            int[] hGrid = new int[gridN * gridN];
            int[] rgbGrid = new int[gridN * gridN];
            int vc = 0;
            int[] sH = new int[4];
            int[] sRgb = new int[4];
            for (int gz = 0; gz < gridN; gz++) {
                int pz0 = gz * 4;
                for (int gx = 0; gx < gridN; gx++) {
                    int px0 = gx * 4;
                    int cellIdx = gz * gridN + gx;
                    // 在 4×4 单元格中心 2×2 采样，取第 2 高值（过滤单格路灯/天线/避雷针突刺，保留所有 >=2 格真实屋顶）
                    int grassVotes = 0;
                    int validVotes = 0;
                    for (int dz = 1; dz <= 2; dz++) {
                        int row = (pz0 + dz) * 512;
                        for (int dx = 1; dx <= 2; dx++) {
                            int idx = row + px0 + dx;
                            short sh = heights[idx];
                            int abgr = abgrPixels[idx];
                            if (sh == NO_HEIGHT || abgr == 0) {
                                continue;
                            }
                            int r = abgr & 255;
                            int g = (abgr >> 8) & 255;
                            int b = (abgr >> 16) & 255;
                            if (b > r + 28 && b > g + 15) {
                                continue;
                            }
                            if (g > r + 10 && g > b + 12) {
                                grassVotes++;
                            }
                            sH[validVotes] = sh;
                            sRgb[validVotes] = (r << 16) | (g << 8) | b;
                            validVotes++;
                        }
                    }
                    if (validVotes == 0) {
                        hGrid[cellIdx] = Integer.MIN_VALUE;
                        continue;
                    }
                    // 对 1..4 个样本排序，取第 2 高（validVotes>=3）避免单像素尖刺把整格拉成高楼
                    for (int a = 1; a < validVotes; a++) {
                        int kh = sH[a];
                        int kc = sRgb[a];
                        int b = a - 1;
                        while (b >= 0 && sH[b] > kh) {
                            sH[b + 1] = sH[b];
                            sRgb[b + 1] = sRgb[b];
                            b--;
                        }
                        sH[b + 1] = kh;
                        sRgb[b + 1] = kc;
                    }
                    int pick = validVotes >= 3 ? validVotes - 2 : validVotes - 1;
                    vc++;
                    hGrid[cellIdx] = sH[pick];
                    rgbGrid[cellIdx] = sRgb[pick];
                    if (grassVotes == validVotes) {
                        // 标记最高位为 1 表示纯绿树冠/草地，低于 14 格高的树冠稍后不拉成方块
                        rgbGrid[cellIdx] |= 0x01000000;
                    }
                }
            }
            if (vc < 16) {
                return;
            }
            // 分块局部地面高程（8×8 街区瓦片，每瓦片 64×64 格）：避免山地/高台上的低矮建筑被低洼城区地面拉成高楼
            int[] tileLow = new int[64];
            Arrays.fill(tileLow, Integer.MIN_VALUE);
            int[] tileBuf = new int[256];
            for (int tz = 0; tz < 8; tz++) {
                for (int tx = 0; tx < 8; tx++) {
                    int tc = 0;
                    int gz0 = tz * 16;
                    int gx0 = tx * 16;
                    for (int dz = 0; dz < 16; dz++) {
                        int row = (gz0 + dz) * gridN + gx0;
                        for (int dx = 0; dx < 16; dx++) {
                            int h = hGrid[row + dx];
                            if (h != Integer.MIN_VALUE) {
                                tileBuf[tc++] = h;
                            }
                        }
                    }
                    if (tc >= 8) {
                        Arrays.sort(tileBuf, 0, tc);
                        tileLow[tz * 8 + tx] = tileBuf[tc / 5]; // 20% 分位：免疫地铁入口/深坑与河流，锁定街面高程
                    }
                }
            }
            // 3×3 邻域取次低值（且不高于自身），既让 100×100 超大商场借用周边街面高度，又保留独立高台/山坡真实地坪
            int[] localBase = new int[64];
            int[] nbBuf = new int[9];
            for (int tz = 0; tz < 8; tz++) {
                for (int tx = 0; tx < 8; tx++) {
                    int nc = 0;
                    for (int dz = -1; dz <= 1; dz++) {
                        int nz = tz + dz;
                        if (nz < 0 || nz >= 8) continue;
                        for (int dx = -1; dx <= 1; dx++) {
                            int nx = tx + dx;
                            if (nx < 0 || nx >= 8) continue;
                            int v = tileLow[nz * 8 + nx];
                            if (v != Integer.MIN_VALUE) {
                                nbBuf[nc++] = v;
                            }
                        }
                    }
                    if (nc == 0) {
                        localBase[tz * 8 + tx] = Integer.MIN_VALUE;
                    } else {
                        Arrays.sort(nbBuf, 0, nc);
                        localBase[tz * 8 + tx] = nbBuf[nc / 2]; // 3×3 邻域中位数：免疫单格深坑与超大建筑，同时保持高台/城区各自地坪
                    }
                }
            }

            int[] relHGrid = new int[gridN * gridN];
            for (int gz = 0; gz < gridN; gz++) {
                int tz = gz >> 4;
                int row = gz * gridN;
                for (int gx = 0; gx < gridN; gx++) {
                    int i = row + gx;
                    int h = hGrid[i];
                    if (h == Integer.MIN_VALUE) {
                        continue;
                    }
                    int baseY = localBase[(tz << 3) | (gx >> 4)];
                    if (baseY == Integer.MIN_VALUE) {
                        continue;
                    }
                    int rel = h - baseY;
                    if ((rgbGrid[i] & 0x01000000) != 0) {
                        rgbGrid[i] &= 0x00FFFFFF;
                        if (rel <= 14) {
                            continue; // 过滤低矮行道树冠与草坡
                        }
                    }
                    if (rel >= 3) {
                        relHGrid[i] = Math.min(220, rel);
                    }
                }
            }
            // 远景按 5 格高差合批，兼顾高低层次精准与低顶点数，并过滤 4×4 低矮杂点
            List<BuildingBox> raw = extractBoxesFromRel(rx * 512, rz * 512, relHGrid, rgbGrid, rgbGrid, gridN, gridN, 4, 5);
            List<BuildingBox> boxes = new ArrayList<>(raw.size());
            for (BuildingBox b : raw) {
                if ((b.x1 - b.x0) <= 4.0f && (b.z1 - b.z0) <= 4.0f && b.height < 10) {
                    continue;
                }
                boxes.add(b);
            }
            // 按建筑体量降序预排，缩放远景受预算截断时优先保留主楼与地标
            boxes.sort((a, b) -> Float.compare(boxProminence(b), boxProminence(a)));
            if (XAERO_REGION_BOXES.size() < 512) {
                XAERO_REGION_BOXES.put(chunkKey(rx, rz), boxes);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 兼容单测签名（方形网格，屋顶与外墙同色）。 */
    public static List<BuildingBox> extractBoxes(int originX, int originZ, int[] topYGrid, int[] rgbGrid,
                                                 int gridN, int cellSize, int baseY) {
        return extractBoxes(originX, originZ, topYGrid, rgbGrid, rgbGrid, gridN, gridN, cellSize, baseY);
    }

    /** 跨区块无缝贪心 2D 矩形合并：将同高度层建筑合并为连续 3D 棱柱，消除区块内接缝。 */
    public static List<BuildingBox> extractBoxes(int originX, int originZ, int[] topYGrid,
                                                 int[] roofRgbGrid, int[] wallRgbGrid,
                                                 int gridW, int gridH, int cellSize, int baseY) {
        return extractBoxes(originX, originZ, topYGrid, roofRgbGrid, wallRgbGrid, gridW, gridH, cellSize, baseY, 3);
    }

    private static List<BuildingBox> extractBoxes(int originX, int originZ, int[] topYGrid,
                                                  int[] roofRgbGrid, int[] wallRgbGrid,
                                                  int gridW, int gridH, int cellSize, int baseY, int tierStep) {
        int len = gridW * gridH;
        int[] relH = new int[len];
        for (int i = 0; i < len; i++) {
            int ty = topYGrid[i];
            if (ty == Integer.MIN_VALUE) {
                continue;
            }
            int h = ty - baseY;
            if (h >= 3) {
                relH[i] = Math.min(220, h);
            }
        }
        return extractBoxesFromRel(originX, originZ, relH, roofRgbGrid, wallRgbGrid, gridW, gridH, cellSize, tierStep);
    }

    private static List<BuildingBox> extractBoxesFromRel(int originX, int originZ, int[] relH,
                                                         int[] roofRgbGrid, int[] wallRgbGrid,
                                                         int gridW, int gridH, int cellSize, int tierStep) {
        int len = gridW * gridH;
        int[] tiers = new int[len];
        int step = Math.max(1, tierStep);
        int half = step / 2;
        for (int i = 0; i < len; i++) {
            int h = relH[i];
            if (h < 3) {
                continue;
            }
            tiers[i] = Math.max(1, (h + half) / step);
        }

        boolean[] used = new boolean[len];
        List<BuildingBox> out = new ArrayList<>();
        for (int gz = 0; gz < gridH; gz++) {
            for (int gx = 0; gx < gridW; gx++) {
                int start = gz * gridW + gx;
                int tier = tiers[start];
                if (tier <= 0 || used[start]) {
                    continue;
                }
                int w = 1;
                while (gx + w < gridW && !used[start + w] && tiers[start + w] == tier) {
                    w++;
                }
                int d = 1;
                outer:
                while (gz + d < gridH) {
                    int rowOff = (gz + d) * gridW + gx;
                    for (int k = 0; k < w; k++) {
                        if (used[rowOff + k] || tiers[rowOff + k] != tier) {
                            break outer;
                        }
                    }
                    d++;
                }
                long rSum = 0, gSum = 0, bSum = 0;
                long wrSum = 0, wgSum = 0, wbSum = 0;
                long hSum = 0;
                int count = 0;
                for (int dz = 0; dz < d; dz++) {
                    int rowOff = (gz + dz) * gridW + gx;
                    for (int dx = 0; dx < w; dx++) {
                        int idx = rowOff + dx;
                        used[idx] = true;
                        int rRgb = roofRgbGrid[idx];
                        rSum += (rRgb >> 16) & 255;
                        gSum += (rRgb >> 8) & 255;
                        bSum += rRgb & 255;
                        int wRgb = wallRgbGrid[idx];
                        wrSum += (wRgb >> 16) & 255;
                        wgSum += (wRgb >> 8) & 255;
                        wbSum += wRgb & 255;
                        hSum += relH[idx];
                        count++;
                    }
                }
                int avgRoof = (((int) (rSum / count)) << 16) | (((int) (gSum / count)) << 8) | ((int) (bSum / count));
                int avgWall = (((int) (wrSum / count)) << 16) | (((int) (wgSum / count)) << 8) | ((int) (wbSum / count));
                int avgH = Math.max(3, (int) Math.round((double) hSum / count));
                out.add(new BuildingBox(
                        originX + gx * cellSize,
                        originZ + gz * cellSize,
                        originX + (gx + w) * cellSize,
                        originZ + (gz + d) * cellSize,
                        avgH,
                        avgRoof,
                        avgWall
                ));
            }
        }
        return out;
    }

    /** 兼容旧调用签名。 */
    public static void render(GuiGraphics ctx, double viewCX, double viewCZ, double zoom,
                              int mapCX, int mapCY, int screenW, int screenH, int topBar) {
        render(ctx, viewCX, viewCZ, zoom, zoom * 0.62, 1.0, mapCX, mapCY, screenW, screenH, topBar);
    }

    /**
     * 在倾斜 3D 交互地图上渲染无缝跨区块 3D 立体建筑（支持从默认 0.25 缩放开始即刻立体呈现）。
     *
     * @param zoomX 水平 X 缩放（像素/格）
     * @param zoomZ 倾斜后的垂直 Z 缩放（{@code zoomX * (1 - 0.38 * mapTilt)}）
     * @param mapTilt 0.0=纯平面 2D，1.0=完整 52° 3D 倾斜视角
     */
    public static void render(GuiGraphics ctx, double viewCX, double viewCZ,
                              double zoomX, double zoomZ, double mapTilt,
                              int mapCX, int mapCY, int screenW, int screenH, int topBar) {
        if (mapTilt <= 0.02 || zoomX < 0.12 || zoomZ <= 0.01) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.level == null) {
            return;
        }
        int lid = System.identityHashCode(client.level);
        if (lid != lastLevelId) {
            resetForLevel(lid);
        }

        double zoomFade = Math.max(0.0, Math.min(1.0, (zoomX - 0.12) / 0.13));
        double effect = mapTilt * zoomFade;
        if (effect <= 0.02) {
            return;
        }

        // Xaero 区域可用时走真实外观纹理网格（静态 VBO），无 Xaero 时回退到实时区块体块
        if (MapCache.get().hasRegionTiles()
                && Map3DMesh.render(ctx, viewCX, viewCZ, zoomX, zoomZ, effect, mapCX, mapCY, screenW, screenH, topBar)) {
            return;
        }

        double worldMinX = viewCX + (0 - mapCX) / zoomX - 24.0;
        double worldMaxX = viewCX + (screenW - mapCX) / zoomX + 24.0;
        double worldMinZ = viewCZ + (topBar - mapCY) / zoomZ - 24.0;
        double worldMaxZ = viewCZ + (screenH - mapCY) / zoomZ + 64.0;

        int minCx = ((int) Math.floor(worldMinX)) >> 4;
        int maxCx = ((int) Math.floor(worldMaxX)) >> 4;
        int minCz = ((int) Math.floor(worldMinZ)) >> 4;
        int maxCz = ((int) Math.floor(worldMaxZ)) >> 4;

        // 限制实时无缝拼接窗口（最大 19×19 区块，外围自动衔接预计算的 Xaero 3D 体块，保持 60+ FPS）
        int centerCx = ((int) Math.floor(viewCX)) >> 4;
        int centerCz = ((int) Math.floor(viewCZ)) >> 4;
        int halfWin = zoomX >= 0.48 ? 7 : 9;
        int sMinCx = Math.max(minCx, centerCx - halfWin);
        int sMaxCx = Math.min(maxCx, centerCx + halfWin);
        int sMinCz = Math.max(minCz, centerCz - halfWin);
        int sMaxCz = Math.min(maxCz, centerCz + halfWin);

        long now = System.currentTimeMillis();
        int sampledThisFrame = 0;
        int chunkHits = 0;
        Arrays.fill(LIVE_GROUND_HIST, 0);

        for (int cz = sMinCz; cz <= sMaxCz; cz++) {
            for (int cx = sMinCx; cx <= sMaxCx; cx++) {
                long k = chunkKey(cx, cz);
                ChunkGrid g = LIVE_GRIDS.get(k);
                if (client.level.getChunkSource().hasChunk(cx, cz)
                        && (g == null || now - g.sampledAtMs > RESAMPLE_INTERVAL_MS)
                        && sampledThisFrame < MAX_CHUNKS_PER_FRAME) {
                    g = sampleLiveChunk(client.level, cx, cz, now);
                    LIVE_GRIDS.put(k, g);
                    dataVersion++;
                    sampledThisFrame++;
                }
                if (g != null) {
                    chunkHits++;
                    int gi = g.minGroundY + 128;
                    if (gi >= 0 && gi < LIVE_GROUND_HIST.length) {
                        LIVE_GROUND_HIST[gi]++;
                    }
                }
            }
        }

        int playerY = client.player != null ? (int) Math.floor(client.player.getY()) : 64;
        int cityGroundY = playerY;
        int bestGroundCnt = 0;
        for (int i = 0; i < LIVE_GROUND_HIST.length; i++) {
            int c = LIVE_GROUND_HIST[i];
            if (c > bestGroundCnt
                    || (c > 0 && c == bestGroundCnt && Math.abs((i - 128) - playerY) < Math.abs(cityGroundY - playerY))) {
                bestGroundCnt = c;
                cityGroundY = i - 128;
            }
        }

        // 带外扩缓冲窗与 220ms 节流的跨区块无缝拼接：平移/后台采样时绝大多数帧 0ms 直接复用
        int cellStep = zoomX >= 0.48 ? 2 : 4;
        boolean windowCovered = cachedVersion >= 0
                && sMinCx >= cachedMinCx && sMaxCx <= cachedMaxCx
                && sMinCz >= cachedMinCz && sMaxCz <= cachedMaxCz
                && cachedStep == cellStep && cachedGroundY == cityGroundY;
        boolean needRestitch = chunkHits > 0 && (!windowCovered
                || (cachedVersion != dataVersion && now - lastStitchMs >= STITCH_MIN_INTERVAL_MS));
        if (needRestitch) {
            int pMinCx = sMinCx - STITCH_PAD_CHUNKS;
            int pMaxCx = sMaxCx + STITCH_PAD_CHUNKS;
            int pMinCz = sMinCz - STITCH_PAD_CHUNKS;
            int pMaxCz = sMaxCz + STITCH_PAD_CHUNKS;
            cachedMergedBoxes = stitchVisibleChunks(pMinCx, pMaxCx, pMinCz, pMaxCz, cellStep, cityGroundY);
            cachedMinCx = pMinCx;
            cachedMaxCx = pMaxCx;
            cachedMinCz = pMinCz;
            cachedMaxCz = pMaxCz;
            cachedStep = cellStep;
            cachedGroundY = cityGroundY;
            cachedVersion = dataVersion;
            lastStitchMs = now;
        }

        // 屏幕像素级前置剔除 + 硬上限预算收集（彻底消除远景上万微碎块导致的帧率雪崩）
        int renderCount = 0;
        double hFactor = zoomX * 0.56 * effect;
        int liveCap = Math.min(480, MAX_RENDER_BOXES);
        if (chunkHits > 0) {
            for (int i = 0, n = cachedMergedBoxes.size(); i < n && renderCount < liveCap; i++) {
                BuildingBox b = cachedMergedBoxes.get(i);
                if (b.x1 < worldMinX || b.x0 > worldMaxX || b.z1 < worldMinZ || b.z0 > worldMaxZ) {
                    continue;
                }
                if (b.height * hFactor < 1.8) {
                    continue;
                }
                if ((b.x1 - b.x0) * zoomX < 2.2 && (b.z1 - b.z0) * zoomZ < 2.2) {
                    continue;
                }
                double dx = (b.x0 + b.x1) * 0.5 - viewCX;
                double dz = (b.z0 + b.z1) * 0.5 - viewCZ;
                RENDER_BOXES[renderCount] = b;
                RENDER_KEYS[renderCount] = -(dx * dx + dz * dz) + b.height * 0.001;
                renderCount++;
            }
        }

        // 远景均匀按区域配额补充 Xaero 3D 建筑（各区域已按体量降序预排，保证全屏均衡且不超过总预算）
        if (!XAERO_REGION_BOXES.isEmpty() && renderCount < MAX_RENDER_BOXES) {
            int rMinX = ((int) Math.floor(worldMinX)) >> 9;
            int rMaxX = ((int) Math.floor(worldMaxX)) >> 9;
            int rMinZ = ((int) Math.floor(worldMinZ)) >> 9;
            int rMaxZ = ((int) Math.floor(worldMaxZ)) >> 9;
            int regionsLeft = 0;
            for (int rz = rMinZ; rz <= rMaxZ; rz++) {
                for (int rx = rMinX; rx <= rMaxX; rx++) {
                    List<BuildingBox> rBoxes = XAERO_REGION_BOXES.get(chunkKey(rx, rz));
                    if (rBoxes != null && !rBoxes.isEmpty()) {
                        regionsLeft++;
                    }
                }
            }
            for (int rz = rMinZ; rz <= rMaxZ && renderCount < MAX_RENDER_BOXES; rz++) {
                for (int rx = rMinX; rx <= rMaxX && renderCount < MAX_RENDER_BOXES; rx++) {
                    List<BuildingBox> rBoxes = XAERO_REGION_BOXES.get(chunkKey(rx, rz));
                    if (rBoxes == null || rBoxes.isEmpty()) continue;
                    int regionQuota = Math.max(20, (MAX_RENDER_BOXES - renderCount) / Math.max(1, regionsLeft));
                    int addedForRegion = 0;
                    for (int i = 0, n = rBoxes.size(); i < n && addedForRegion < regionQuota && renderCount < MAX_RENDER_BOXES; i++) {
                        BuildingBox b = rBoxes.get(i);
                        if (b.x1 < worldMinX || b.x0 > worldMaxX || b.z1 < worldMinZ || b.z0 > worldMaxZ) continue;
                        if (b.height * hFactor < 1.8) continue;
                        if ((b.x1 - b.x0) * zoomX < 2.4 && (b.z1 - b.z0) * zoomZ < 2.4) continue;
                        int bcx = ((int) Math.floor((b.x0 + b.x1) * 0.5)) >> 4;
                        int bcz = ((int) Math.floor((b.z0 + b.z1) * 0.5)) >> 4;
                        boolean coveredByLive = chunkHits > 0
                                && bcx >= cachedMinCx && bcx <= cachedMaxCx
                                && bcz >= cachedMinCz && bcz <= cachedMaxCz
                                && LIVE_GRIDS.containsKey(chunkKey(bcx, bcz));
                        if (!coveredByLive) {
                            double dx = (b.x0 + b.x1) * 0.5 - viewCX;
                            double dz = (b.z0 + b.z1) * 0.5 - viewCZ;
                            RENDER_BOXES[renderCount] = b;
                            RENDER_KEYS[renderCount] = -(dx * dx + dz * dz) + b.height * 0.001;
                            renderCount++;
                            addedForRegion++;
                        }
                    }
                    regionsLeft--;
                }
            }
        }

        if (renderCount == 0) {
            return;
        }

        // 零分配原生双数组快速排序：远景先画、近景及高楼后画
        quickSortRenderBoxes(0, renderCount - 1);

        boolean light = NavTheme.isLight();
        Matrix4f mat = ctx.pose().last().pose();
        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);

        int faceAlpha = (int) Math.round(236.0 * effect);
        int shadowAlpha = (int) Math.round((light ? 56.0 : 84.0) * effect);

        // Pass 1: 批量绘制所有真 3D 径向视差建筑体块（底图保持 1:1 不压扁，拖动地图可见四面真实立体视差）
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < renderCount; i++) {
            BuildingBox b = RENDER_BOXES[i];
            float sx0 = (float) (mapCX + (b.x0 - viewCX) * zoomX);
            float sz0 = (float) (mapCY + (b.z0 - viewCZ) * zoomZ);
            float sx1 = (float) (mapCX + (b.x1 - viewCX) * zoomX);
            float sz1 = (float) (mapCY + (b.z1 - viewCZ) * zoomZ);
            if (sx1 < -60 || sx0 > screenW + 60 || sz1 < topBar - 60 || sz0 > screenH + 90) {
                continue;
            }
            float hPx = (float) Math.min(115.0, b.height * hFactor);
            if (hPx < 1.8f) {
                continue;
            }
            float wPx = sx1 - sx0;
            float dPx = sz1 - sz0;
            // 高度一致的等距轴测 + 受控轻视差：无论屏幕中心还是边缘，相同高度建筑严格等高，绝不把边缘矮房拉成高楼
            float nx = Math.max(-1.0f, Math.min(1.0f, ((sx0 + sx1) * 0.5f - mapCX) / Math.max(1.0f, (float) mapCX)));
            float nz = Math.max(-1.0f, Math.min(1.0f, ((sz0 + sz1) * 0.5f - mapCY) / Math.max(1.0f, (float) mapCY)));
            float dxTop = nx * hPx * 0.22f;
            float dyTop = -hPx * 0.88f + nz * hPx * 0.14f;
            float rx0 = sx0 + dxTop;
            float rz0 = sz0 + dyTop;
            float rx1 = sx1 + dxTop;
            float rz1 = sz1 + dyTop;

            int rr = blendTheme((b.roofRgb >> 16) & 255, light ? 232 : 132);
            int rg = blendTheme((b.roofRgb >> 8) & 255, light ? 238 : 148);
            int rb = blendTheme(b.roofRgb & 255, light ? 245 : 172);

            int wr = blendTheme((b.wallRgb >> 16) & 255, light ? 208 : 108);
            int wg = blendTheme((b.wallRgb >> 8) & 255, light ? 216 : 124);
            int wb = blendTheme(b.wallRgb & 255, light ? 228 : 150);

            // 1. 地面投射阴影（小体块省去阴影面，降低顶点数）
            if (hPx >= 3.5f && (wPx >= 4.5f || dPx >= 4.5f)) {
                float shX = hPx * 0.28f;
                float shY = hPx * 0.28f;
                emitQuad(mat, buf,
                        sx0 + shX, sz0 + shY,
                        sx1 + shX, sz0 + shY,
                        sx1 + shX, sz1 + shY,
                        sx0 + shX, sz1 + shY,
                        6, 10, 20, shadowAlpha);
            }

            // 2. 动态绘制朝向相机的真实四向立面（随拖动平滑切换东/西/南/北墙）
            if (rx0 > sx0 + 0.2f) { // 西立面可见（位于屏幕右侧）
                emitQuad(mat, buf, sx0, sz0, sx0, sz1, rx0, rz1, rx0, rz0,
                        (int) (wr * 0.60), (int) (wg * 0.62), (int) (wb * 0.68), faceAlpha);
            }
            if (rx1 < sx1 - 0.2f) { // 东立面可见（位于屏幕左侧）
                emitQuad(mat, buf, sx1, sz0, sx1, sz1, rx1, rz1, rx1, rz0,
                        (int) (wr * 0.48), (int) (wg * 0.50), (int) (wb * 0.56), faceAlpha);
            }
            if (rz0 > sz0 + 0.2f) { // 北立面可见（位于屏幕下方）
                emitQuad(mat, buf, sx0, sz0, sx1, sz0, rx1, rz0, rx0, rz0,
                        (int) (wr * 0.56), (int) (wg * 0.58), (int) (wb * 0.64), faceAlpha);
            }
            if (rz1 < sz1 - 0.2f) { // 南立面可见（主受光面）
                emitQuad(mat, buf, sx0, sz1, sx1, sz1, rx1, rz1, rx0, rz1,
                        (int) (wr * 0.76), (int) (wg * 0.78), (int) (wb * 0.84), faceAlpha);
                float southH = sz1 - rz1;
                if (southH >= 14.0f && wPx >= 10.0f) {
                    int bands = Math.min(3, (int) (southH / 9.0f));
                    int bandAlpha = (int) Math.round((light ? 42.0 : 54.0) * effect);
                    int bR = light ? 51 : 186;
                    int bG = light ? 65 : 230;
                    int bB = light ? 85 : 253;
                    for (int bi = 1; bi <= bands; bi++) {
                        float t0 = (float) bi / (bands + 1);
                        float t1 = Math.min(0.95f, t0 + (1.4f / southH));
                        emitQuad(mat, buf,
                                sx0 + (rx0 - sx0) * t0, sz1 + (rz1 - sz1) * t0,
                                sx1 + (rx1 - sx1) * t0, sz1 + (rz1 - sz1) * t0,
                                sx1 + (rx1 - sx1) * t1, sz1 + (rz1 - sz1) * t1,
                                sx0 + (rx0 - sx0) * t1, sz1 + (rz1 - sz1) * t1,
                                bR, bG, bB, bandAlpha);
                    }
                }
            }

            // 3. 抬升屋顶（1.08 提亮）
            emitQuad(mat, buf,
                    rx0, rz0,
                    rx1, rz0,
                    rx1, rz1,
                    rx0, rz1,
                    Math.min(255, (int) (rr * 1.08)),
                    Math.min(255, (int) (rg * 1.08)),
                    Math.min(255, (int) (rb * 1.08)),
                    Math.min(250, faceAlpha + 10));
        }
        BufferUploader.drawWithShader(buf.end());

        // Pass 2: 仅中近景且屏幕足够大的主建筑绘制 1.0px 锐利棱线（避开非 1.0 线宽的驱动慢路径）
        if (zoomX >= 0.22) {
            RenderSystem.lineWidth(1.0f);
            buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
            int edgeDarkA = (int) Math.round((light ? 95.0 : 120.0) * effect);
            int edgeLightA = (int) Math.round((light ? 135.0 : 115.0) * effect);
            int edgeDrawn = 0;
            int startIdx = Math.max(0, renderCount - MAX_EDGE_BOXES);
            for (int i = startIdx; i < renderCount; i++) {
                BuildingBox b = RENDER_BOXES[i];
                float sx0 = (float) (mapCX + (b.x0 - viewCX) * zoomX);
                float sz0 = (float) (mapCY + (b.z0 - viewCZ) * zoomZ);
                float sx1 = (float) (mapCX + (b.x1 - viewCX) * zoomX);
                float sz1 = (float) (mapCY + (b.z1 - viewCZ) * zoomZ);
                if (sx1 < -60 || sx0 > screenW + 60 || sz1 < topBar - 60 || sz0 > screenH + 90) {
                    continue;
                }
                float hPx = (float) Math.min(115.0, b.height * hFactor);
                if (hPx < 3.5f || (sx1 - sx0) < 5.0f || (sz1 - sz0) < 4.0f) {
                    continue;
                }
                float nx = Math.max(-1.0f, Math.min(1.0f, ((sx0 + sx1) * 0.5f - mapCX) / Math.max(1.0f, (float) mapCX)));
                float nz = Math.max(-1.0f, Math.min(1.0f, ((sz0 + sz1) * 0.5f - mapCY) / Math.max(1.0f, (float) mapCY)));
                float dxTop = nx * hPx * 0.22f;
                float dyTop = -hPx * 0.88f + nz * hPx * 0.14f;
                float rx0 = sx0 + dxTop;
                float rz0 = sz0 + dyTop;
                float rx1 = sx1 + dxTop;
                float rz1 = sz1 + dyTop;

                emitLine(mat, buf, rx0, rz0, rx1, rz0, 255, 255, 255, edgeLightA);
                emitLine(mat, buf, rx0, rz0, rx0, rz1, 255, 255, 255, edgeLightA);
                emitLine(mat, buf, rx0, rz1, rx1, rz1, 15, 23, 42, edgeDarkA);
                emitLine(mat, buf, rx1, rz0, rx1, rz1, 15, 23, 42, edgeDarkA);

                if (rz1 < sz1 - 0.2f || rx0 > sx0 + 0.2f) emitLine(mat, buf, sx0, sz1, rx0, rz1, 15, 23, 42, edgeDarkA);
                if (rz1 < sz1 - 0.2f || rx1 < sx1 - 0.2f) emitLine(mat, buf, sx1, sz1, rx1, rz1, 15, 23, 42, edgeDarkA);
                if (rz0 > sz0 + 0.2f || rx0 > sx0 + 0.2f) emitLine(mat, buf, sx0, sz0, rx0, rz0, 15, 23, 42, edgeDarkA);
                if (rz0 > sz0 + 0.2f || rx1 < sx1 - 0.2f) emitLine(mat, buf, sx1, sz0, rx1, rz0, 15, 23, 42, edgeDarkA);
                edgeDrawn++;
            }
            BufferUploader.drawWithShader(buf.end());
        }

        // 清空复用数组引用，避免长期持有旧区域对象
        Arrays.fill(RENDER_BOXES, 0, renderCount, null);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();
    }

    private static List<BuildingBox> stitchVisibleChunks(int minCx, int maxCx, int minCz, int maxCz,
                                                         int cellStep, int cityGroundY) {
        int cw = maxCx - minCx + 1;
        int ch = maxCz - minCz + 1;
        int perChunk = 16 / cellStep; // 8 (for step=2) or 4 (for step=4)
        int gridW = cw * perChunk;
        int gridH = ch * perChunk;
        int[] relHGrid = new int[gridW * gridH];
        int[] roofRgbs = new int[gridW * gridH];
        int[] wallRgbs = new int[gridW * gridH];

        // 先按区块收集 5×5 邻域（80×80 格）局部地坪，使近景实时高度与远景 Xaero 局部地坪无缝对齐
        ChunkGrid[] gridArr = new ChunkGrid[cw * ch];
        int[] chunkBase = new int[cw * ch];
        for (int dz = 0; dz < ch; dz++) {
            for (int dx = 0; dx < cw; dx++) {
                ChunkGrid cg = LIVE_GRIDS.get(chunkKey(minCx + dx, minCz + dz));
                gridArr[dz * cw + dx] = cg;
                chunkBase[dz * cw + dx] = (cg != null && cg.minGroundY != Integer.MAX_VALUE) ? cg.minGroundY : Integer.MIN_VALUE;
            }
        }
        int[] localChunkBase = new int[cw * ch];
        int[] nbBuf = new int[25];
        for (int dz = 0; dz < ch; dz++) {
            for (int dx = 0; dx < cw; dx++) {
                int nc = 0;
                for (int oz = -2; oz <= 2; oz++) {
                    int nz = dz + oz;
                    if (nz < 0 || nz >= ch) continue;
                    for (int ox = -2; ox <= 2; ox++) {
                        int nx = dx + ox;
                        if (nx < 0 || nx >= cw) continue;
                        int v = chunkBase[nz * cw + nx];
                        if (v != Integer.MIN_VALUE) {
                            nbBuf[nc++] = v;
                        }
                    }
                }
                if (nc == 0) {
                    localChunkBase[dz * cw + dx] = cityGroundY;
                } else {
                    Arrays.sort(nbBuf, 0, nc);
                    localChunkBase[dz * cw + dx] = nbBuf[nc / 2];
                }
            }
        }

        int stride = cellStep / 2; // 1 for step=2, 2 for step=4
        int[] sH = new int[4];
        int[] sR = new int[4];
        int[] sW = new int[4];
        for (int dz = 0; dz < ch; dz++) {
            for (int dx = 0; dx < cw; dx++) {
                ChunkGrid cg = gridArr[dz * cw + dx];
                if (cg == null) continue;
                int cBase = localChunkBase[dz * cw + dx];
                int baseGx = dx * perChunk;
                int baseGz = dz * perChunk;
                for (int lz = 0; lz < perChunk; lz++) {
                    for (int lx = 0; lx < perChunk; lx++) {
                        int vc = 0;
                        for (int sz = 0; sz < stride; sz++) {
                            for (int sx = 0; sx < stride; sx++) {
                                int srcIdx = (lz * stride + sz) * 8 + (lx * stride + sx);
                                short h = cg.topY[srcIdx];
                                if (h != NO_HEIGHT) {
                                    sH[vc] = h;
                                    sR[vc] = cg.roofRgb[srcIdx];
                                    sW[vc] = cg.wallRgb[srcIdx];
                                    vc++;
                                }
                            }
                        }
                        if (vc > 0) {
                            for (int a = 1; a < vc; a++) {
                                int kh = sH[a], kr = sR[a], kw = sW[a];
                                int b = a - 1;
                                while (b >= 0 && sH[b] > kh) {
                                    sH[b + 1] = sH[b];
                                    sR[b + 1] = sR[b];
                                    sW[b + 1] = sW[b];
                                    b--;
                                }
                                sH[b + 1] = kh;
                                sR[b + 1] = kr;
                                sW[b + 1] = kw;
                            }
                            int pick = vc >= 3 ? vc - 2 : vc - 1;
                            int rel = sH[pick] - cBase;
                            if (rel >= 3) {
                                int dstIdx = (baseGz + lz) * gridW + (baseGx + lx);
                                relHGrid[dstIdx] = Math.min(220, rel);
                                roofRgbs[dstIdx] = sR[pick];
                                wallRgbs[dstIdx] = sW[pick];
                            }
                        }
                    }
                }
            }
        }
        List<BuildingBox> boxes = extractBoxesFromRel(minCx * 16, minCz * 16, relHGrid, roofRgbs, wallRgbs, gridW, gridH, cellStep, 4);
        boxes.sort((a, b) -> Float.compare(boxProminence(b), boxProminence(a)));
        return boxes;
    }

    private static float boxProminence(BuildingBox b) {
        return (b.x1 - b.x0) * (b.z1 - b.z0) * Math.min(b.height, 120);
    }

    private static void quickSortRenderBoxes(int lo, int hi) {
        while (lo < hi) {
            if (hi - lo < 16) {
                for (int i = lo + 1; i <= hi; i++) {
                    double k = RENDER_KEYS[i];
                    BuildingBox b = RENDER_BOXES[i];
                    int j = i - 1;
                    while (j >= lo && RENDER_KEYS[j] > k) {
                        RENDER_KEYS[j + 1] = RENDER_KEYS[j];
                        RENDER_BOXES[j + 1] = RENDER_BOXES[j];
                        j--;
                    }
                    RENDER_KEYS[j + 1] = k;
                    RENDER_BOXES[j + 1] = b;
                }
                return;
            }
            int mid = (lo + hi) >>> 1;
            double pivot = RENDER_KEYS[mid];
            int i = lo;
            int j = hi;
            while (i <= j) {
                while (RENDER_KEYS[i] < pivot) i++;
                while (RENDER_KEYS[j] > pivot) j--;
                if (i <= j) {
                    double tk = RENDER_KEYS[i];
                    RENDER_KEYS[i] = RENDER_KEYS[j];
                    RENDER_KEYS[j] = tk;
                    BuildingBox tb = RENDER_BOXES[i];
                    RENDER_BOXES[i] = RENDER_BOXES[j];
                    RENDER_BOXES[j] = tb;
                    i++;
                    j--;
                }
            }
            if (j - lo < hi - i) {
                if (lo < j) quickSortRenderBoxes(lo, j);
                lo = i;
            } else {
                if (i < hi) quickSortRenderBoxes(i, hi);
                hi = j;
            }
        }
    }

    private static ChunkGrid sampleLiveChunk(ClientLevel level, int cx, int cz, long now) {
        LevelChunk chunk = level.getChunk(cx, cz);
        int minY = level.getMinBuildHeight();
        int bx0 = cx << 4;
        int bz0 = cz << 4;
        int[] valid = new int[64];
        int vc = 0;
        short[] tmpH = new short[64];
        int[] tmpRoof = new int[64];
        int[] tmpWall = new int[64];
        Arrays.fill(tmpH, NO_HEIGHT);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int gz = 0; gz < 8; gz++) {
            int lz = gz * 2;
            for (int gx = 0; gx < 8; gx++) {
                int lx = gx * 2;
                int idx = gz * 8 + gx;
                // 关键修复：联机客户端只接收 WORLD_SURFACE 与 MOTION_BLOCKING（MOTION_BLOCKING_NO_LEAVES 为服务端专用，
                // 客户端读它恒为 minY 或仅含少量零星更新柱子！），取二者最大值覆盖全部玩家建筑（含玻璃/半砖/混凝土/木构屋顶）
                int topY = Math.max(
                        chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz),
                        chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz));
                int topY2 = Math.max(
                        chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx + 1, lz + 1),
                        chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx + 1, lz + 1));
                int pickX = lx;
                int pickZ = lz;
                if (topY2 > topY) {
                    topY = topY2;
                    pickX = lx + 1;
                    pickZ = lz + 1;
                }
                if (topY < minY) continue;

                // 若顶面是空气/隐形光源/屏障/树叶，向下穿透找到真实屋顶或地面（避免建筑上方光源/屏障方块被拉成灰色高楼）
                int scanY = topY;
                BlockState state = Blocks.AIR.defaultBlockState();
                for (int step = 0; step <= 20 && scanY >= minY; step++, scanY--) {
                    pos.set(bx0 + pickX, scanY, bz0 + pickZ);
                    BlockState s = chunk.getBlockState(pos);
                    if (s.isAir() || s.is(Blocks.BARRIER) || s.is(Blocks.LIGHT) || s.is(Blocks.STRUCTURE_VOID)
                            || s.getBlock() instanceof LeavesBlock || s.is(Blocks.VINE)) {
                        continue;
                    }
                    state = s;
                    break;
                }
                if (state.isAir() || state.is(Blocks.WATER) || !state.getFluidState().isEmpty()) {
                    continue;
                }
                MapColor mc = state.getMapColor(level, pos);
                int roof = mc.col != 0 ? mc.col : 0x94A3B8;
                int surface = pos.getY();

                // 下探 2~3 格采样真实外墙立面颜色（避免楼顶装饰覆盖外墙真实颜色）
                int wall = roof;
                if (surface - 3 >= minY) {
                    pos.set(bx0 + pickX, surface - 3, bz0 + pickZ);
                    BlockState ws = chunk.getBlockState(pos);
                    if (!ws.isAir() && ws.getFluidState().isEmpty()) {
                        MapColor wmc = ws.getMapColor(level, pos);
                        if (wmc.col != 0) {
                            wall = wmc.col;
                        }
                    }
                }
                tmpH[idx] = (short) surface;
                tmpRoof[idx] = roof;
                tmpWall[idx] = wall;
                valid[vc++] = surface;
            }
        }

        // 用 25% 分位求本区块街面基准高程（抗地铁坑道与深坑，同时避免大楼占满大半区块时误把屋顶当成地面）
        int minGround = Integer.MAX_VALUE;
        if (vc >= 4) {
            Arrays.sort(valid, 0, vc);
            minGround = valid[vc / 4];
        }
        ChunkGrid out = new ChunkGrid(now, minGround);
        System.arraycopy(tmpH, 0, out.topY, 0, 64);
        System.arraycopy(tmpRoof, 0, out.roofRgb, 0, 64);
        System.arraycopy(tmpWall, 0, out.wallRgb, 0, 64);
        return out;
    }

    private static int blendTheme(int raw, int themeTint) {
        return (raw * 78 + themeTint * 22) / 100;
    }

    private static void emitQuad(Matrix4f mat, BufferBuilder buf,
                                 float x0, float y0, float x1, float y1,
                                 float x2, float y2, float x3, float y3,
                                 int r, int g, int b, int a) {
        buf.vertex(mat, x0, y0, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, x1, y1, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, x2, y2, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, x3, y3, 0.0f).color(r, g, b, a).endVertex();
    }

    private static void emitLine(Matrix4f mat, BufferBuilder buf,
                                 float x0, float y0, float x1, float y1,
                                 int r, int g, int b, int a) {
        buf.vertex(mat, x0, y0, 0.0f).color(r, g, b, a).endVertex();
        buf.vertex(mat, x1, y1, 0.0f).color(r, g, b, a).endVertex();
    }
}
