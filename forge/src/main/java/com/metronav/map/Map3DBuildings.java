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
    private static final long RESAMPLE_INTERVAL_MS = 15000L;
    private static final int MAX_CHUNKS_PER_FRAME = 18;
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

    // 跨区块无缝合批结果缓存（视图区块范围或版本号未变时 0ms 直接复用）
    private static int dataVersion = 0;
    private static int cachedMinCx, cachedMaxCx, cachedMinCz, cachedMaxCz, cachedStep, cachedGroundY, cachedVersion = -1;
    private static List<BuildingBox> cachedMergedBoxes = List.of();

    private static long chunkKey(int cx, int cz) {
        return (((long) cx) << 32) ^ (cz & 0xffffffffL);
    }

    public static void clear() {
        LIVE_GRIDS.clear();
        XAERO_REGION_BOXES.clear();
        cachedMergedBoxes = List.of();
        cachedVersion = -1;
        lastLevelId = 0;
    }

    /** 后台轻量采样：玩家在城市中行驶/步行时自动记录周边已加载区块的 3D 建筑高度。 */
    public static void backgroundTick(Minecraft client) {
        if (client == null || client.level == null || client.player == null || !MetroNavConfig.get().map3dBuildings) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBgSampleMs < 350L) {
            return;
        }
        lastBgSampleMs = now;
        int lid = System.identityHashCode(client.level);
        if (lid != lastLevelId) {
            clear();
            lastLevelId = lid;
        }
        int pcx = ((int) Math.floor(client.player.getX())) >> 4;
        int pcz = ((int) Math.floor(client.player.getZ())) >> 4;
        int radius = 8;
        int diameter = radius * 2 + 1;
        int total = diameter * diameter;
        int budget = 6;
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

    /** 由 Xaero .zip 解码线程回填远景 512×512 区域的 3D 建筑体块。 */
    public static void ingestXaeroRegionHeights(int rx, int rz, short[] heights, int[] abgrPixels) {
        if (heights == null || heights.length < 262144 || abgrPixels == null || abgrPixels.length < 262144) {
            return;
        }
        try {
            int gridN = 128;
            int[] hGrid = new int[gridN * gridN];
            int[] rgbGrid = new int[gridN * gridN];
            int[] valid = new int[gridN * gridN];
            int vc = 0;
            for (int gz = 0; gz < gridN; gz++) {
                int pz = gz * 4 + 2;
                for (int gx = 0; gx < gridN; gx++) {
                    int px = gx * 4 + 2;
                    int idx = pz * 512 + px;
                    int abgr = abgrPixels[idx];
                    if (abgr == 0) {
                        hGrid[gz * gridN + gx] = Integer.MIN_VALUE;
                        continue;
                    }
                    int r = abgr & 255;
                    int g = (abgr >> 8) & 255;
                    int b = (abgr >> 16) & 255;
                    if (b > r + 28 && b > g + 15) {
                        hGrid[gz * gridN + gx] = Integer.MIN_VALUE;
                        continue;
                    }
                    int h = heights[idx];
                    hGrid[gz * gridN + gx] = h;
                    rgbGrid[gz * gridN + gx] = (r << 16) | (g << 8) | b;
                    valid[vc++] = h;
                }
            }
            if (vc < 16) {
                return;
            }
            Arrays.sort(valid, 0, vc);
            int baseY = valid[vc / 6];
            List<BuildingBox> boxes = extractBoxes(rx * 512, rz * 512, hGrid, rgbGrid, rgbGrid, gridN, gridN, 4, baseY);
            if (XAERO_REGION_BOXES.size() > 64) {
                XAERO_REGION_BOXES.clear();
            }
            XAERO_REGION_BOXES.put(chunkKey(rx, rz), boxes);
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
        int len = gridW * gridH;
        int[] tiers = new int[len];
        int[] relH = new int[len];
        for (int i = 0; i < len; i++) {
            int ty = topYGrid[i];
            if (ty == Integer.MIN_VALUE) {
                continue;
            }
            int h = ty - baseY;
            if (h < 3) {
                continue;
            }
            relH[i] = Math.min(110, h);
            tiers[i] = Math.max(1, (relH[i] + 1) / 3);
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
            clear();
            lastLevelId = lid;
        }

        double zoomFade = Math.max(0.0, Math.min(1.0, (zoomX - 0.12) / 0.13));
        double effect = mapTilt * zoomFade;
        if (effect <= 0.02) {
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

        // 限制单次无缝拼接窗口（最大 26×26 区块 = 416×416 格），超出时以视图中心裁剪保持 60 FPS
        int centerCx = ((int) Math.floor(viewCX)) >> 4;
        int centerCz = ((int) Math.floor(viewCZ)) >> 4;
        int halfWin = zoomX >= 0.45 ? 10 : 14;
        int sMinCx = Math.max(minCx, centerCx - halfWin);
        int sMaxCx = Math.min(maxCx, centerCx + halfWin);
        int sMinCz = Math.max(minCz, centerCz - halfWin);
        int sMaxCz = Math.min(maxCz, centerCz + halfWin);

        long now = System.currentTimeMillis();
        int sampledThisFrame = 0;
        int chunkHits = 0;
        // 用直方图众数求城市真实街面高程，彻底免疫地铁深坑/河流（避免 min 偏低导致整片平地被当成建筑）
        Map<Integer, Integer> groundHist = new java.util.HashMap<>();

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
                    if (g.minGroundY != Integer.MAX_VALUE) {
                        groundHist.merge(g.minGroundY, 1, Integer::sum);
                    }
                }
            }
        }

        int playerY = client.player != null ? (int) Math.floor(client.player.getY()) : 64;
        int cityGroundY = playerY;
        if (!groundHist.isEmpty()) {
            int bestY = playerY;
            int bestCnt = -1;
            for (Map.Entry<Integer, Integer> e : groundHist.entrySet()) {
                if (e.getValue() > bestCnt || (e.getValue() == bestCnt && Math.abs(e.getKey() - playerY) < Math.abs(bestY - playerY))) {
                    bestCnt = e.getValue();
                    bestY = e.getKey();
                }
            }
            cityGroundY = bestY;
        }

        // 跨区块无缝拼接（2 格精细或 4 格中景，带版本缓存零重复计算）
        int cellStep = zoomX >= 0.42 ? 2 : 4;
        if (chunkHits > 0 && (cachedVersion != dataVersion
                || cachedMinCx != sMinCx || cachedMaxCx != sMaxCx
                || cachedMinCz != sMinCz || cachedMaxCz != sMaxCz
                || cachedStep != cellStep || cachedGroundY != cityGroundY)) {
            cachedMergedBoxes = stitchVisibleChunks(sMinCx, sMaxCx, sMinCz, sMaxCz, cellStep, cityGroundY);
            cachedMinCx = sMinCx;
            cachedMaxCx = sMaxCx;
            cachedMinCz = sMinCz;
            cachedMaxCz = sMaxCz;
            cachedStep = cellStep;
            cachedGroundY = cityGroundY;
            cachedVersion = dataVersion;
        }

        List<BuildingBox> visible = new ArrayList<>(cachedMergedBoxes.size() + 64);
        if (chunkHits > 0) {
            visible.addAll(cachedMergedBoxes);
        }

        // 远景补充 Xaero .zip 区域 3D 建筑（不与实时精细区块重叠）
        if (!XAERO_REGION_BOXES.isEmpty()) {
            int rMinX = ((int) Math.floor(worldMinX)) >> 9;
            int rMaxX = ((int) Math.floor(worldMaxX)) >> 9;
            int rMinZ = ((int) Math.floor(worldMinZ)) >> 9;
            int rMaxZ = ((int) Math.floor(worldMaxZ)) >> 9;
            for (int rz = rMinZ; rz <= rMaxZ; rz++) {
                for (int rx = rMinX; rx <= rMaxX; rx++) {
                    List<BuildingBox> rBoxes = XAERO_REGION_BOXES.get(chunkKey(rx, rz));
                    if (rBoxes == null || rBoxes.isEmpty()) continue;
                    for (BuildingBox b : rBoxes) {
                        if (b.x1 < worldMinX || b.x0 > worldMaxX || b.z1 < worldMinZ || b.z0 > worldMaxZ) continue;
                        int bcx = ((int) Math.floor((b.x0 + b.x1) * 0.5)) >> 4;
                        int bcz = ((int) Math.floor((b.z0 + b.z1) * 0.5)) >> 4;
                        if (!LIVE_GRIDS.containsKey(chunkKey(bcx, bcz))) {
                            visible.add(b);
                        }
                    }
                }
            }
        }

        if (visible.isEmpty()) {
            return;
        }

        // 径向真 3D 视差画家排序：离镜头中心越远越先画，保证中心及高楼自然遮挡外围建筑
        final double fViewCX = viewCX;
        final double fViewCZ = viewCZ;
        visible.sort(Comparator.comparingDouble((BuildingBox b) -> {
            double bx = (b.x0 + b.x1) * 0.5 - fViewCX;
            double bz = (b.z0 + b.z1) * 0.5 - fViewCZ;
            return -(bx * bx + bz * bz);
        }).thenComparingInt(b -> b.height));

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
        for (BuildingBox b : visible) {
            float sx0 = (float) (mapCX + (b.x0 - viewCX) * zoomX);
            float sz0 = (float) (mapCY + (b.z0 - viewCZ) * zoomZ);
            float sx1 = (float) (mapCX + (b.x1 - viewCX) * zoomX);
            float sz1 = (float) (mapCY + (b.z1 - viewCZ) * zoomZ);
            if (sx1 < -60 || sx0 > screenW + 60 || sz1 < topBar - 60 || sz0 > screenH + 90) {
                continue;
            }
            float hPx = (float) Math.min(72.0, b.height * zoomX * 0.52 * effect);
            if (hPx < 1.4f) {
                continue;
            }
            // 真 3D 针孔相机径向视差 + 轻微北偏抬升（屏幕正中央的高楼同样清晰展示南侧立面）
            float pScale = (float) (1.0 + Math.min(0.28, b.height * 0.0042 * effect));
            float liftY = hPx * 0.65f;
            float rx0 = mapCX + (sx0 - mapCX) * pScale;
            float rz0 = mapCY + (sz0 - mapCY) * pScale - liftY;
            float rx1 = mapCX + (sx1 - mapCX) * pScale;
            float rz1 = mapCY + (sz1 - mapCY) * pScale - liftY;

            int rr = blendTheme((b.roofRgb >> 16) & 255, light ? 232 : 132);
            int rg = blendTheme((b.roofRgb >> 8) & 255, light ? 238 : 148);
            int rb = blendTheme(b.roofRgb & 255, light ? 245 : 172);

            int wr = blendTheme((b.wallRgb >> 16) & 255, light ? 208 : 108);
            int wg = blendTheme((b.wallRgb >> 8) & 255, light ? 216 : 124);
            int wb = blendTheme(b.wallRgb & 255, light ? 228 : 150);

            // 1. 地面投射阴影
            float shX = hPx * 0.28f;
            float shY = hPx * 0.28f;
            emitQuad(mat, buf,
                    sx0 + shX, sz0 + shY,
                    sx1 + shX, sz0 + shY,
                    sx1 + shX, sz1 + shY,
                    sx0 + shX, sz1 + shY,
                    6, 10, 20, shadowAlpha);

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
                if (southH >= 10.0f && (sx1 - sx0) >= 5.0f) {
                    int bands = Math.min(6, (int) (southH / 6.0f));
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

        // Pass 2: 单批次建筑 3D 锐利棱线（屋顶轮廓 + 四条可见立体棱角）
        RenderSystem.lineWidth(1.2f);
        buf.begin(VertexFormat.Mode.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR);
        int edgeDarkA = (int) Math.round((light ? 95.0 : 120.0) * effect);
        int edgeLightA = (int) Math.round((light ? 135.0 : 115.0) * effect);
        for (BuildingBox b : visible) {
            float sx0 = (float) (mapCX + (b.x0 - viewCX) * zoomX);
            float sz0 = (float) (mapCY + (b.z0 - viewCZ) * zoomZ);
            float sx1 = (float) (mapCX + (b.x1 - viewCX) * zoomX);
            float sz1 = (float) (mapCY + (b.z1 - viewCZ) * zoomZ);
            if (sx1 < -60 || sx0 > screenW + 60 || sz1 < topBar - 60 || sz0 > screenH + 90) {
                continue;
            }
            float hPx = (float) Math.min(72.0, b.height * zoomX * 0.52 * effect);
            if (hPx < 2.2f || (sx1 - sx0) < 2.5f) {
                continue;
            }
            float pScale = (float) (1.0 + Math.min(0.28, b.height * 0.0042 * effect));
            float liftY = hPx * 0.65f;
            float rx0 = mapCX + (sx0 - mapCX) * pScale;
            float rz0 = mapCY + (sz0 - mapCY) * pScale - liftY;
            float rx1 = mapCX + (sx1 - mapCX) * pScale;
            float rz1 = mapCY + (sz1 - mapCY) * pScale - liftY;

            emitLine(mat, buf, rx0, rz0, rx1, rz0, 255, 255, 255, edgeLightA);
            emitLine(mat, buf, rx0, rz0, rx0, rz1, 255, 255, 255, edgeLightA);
            emitLine(mat, buf, rx0, rz1, rx1, rz1, 15, 23, 42, edgeDarkA);
            emitLine(mat, buf, rx1, rz0, rx1, rz1, 15, 23, 42, edgeDarkA);

            if (rz1 < sz1 - 0.2f || rx0 > sx0 + 0.2f) emitLine(mat, buf, sx0, sz1, rx0, rz1, 15, 23, 42, edgeDarkA);
            if (rz1 < sz1 - 0.2f || rx1 < sx1 - 0.2f) emitLine(mat, buf, sx1, sz1, rx1, rz1, 15, 23, 42, edgeDarkA);
            if (rz0 > sz0 + 0.2f || rx0 > sx0 + 0.2f) emitLine(mat, buf, sx0, sz0, rx0, rz0, 15, 23, 42, edgeDarkA);
            if (rz0 > sz0 + 0.2f || rx1 < sx1 - 0.2f) emitLine(mat, buf, sx1, sz0, rx1, rz0, 15, 23, 42, edgeDarkA);
        }
        BufferUploader.drawWithShader(buf.end());

        RenderSystem.lineWidth(1.0f);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();
    }

    private static List<BuildingBox> stitchVisibleChunks(int minCx, int maxCx, int minCz, int maxCz,
                                                         int cellStep, int cityGroundY) {
        int perChunk = 16 / cellStep; // 8 (for step=2) or 4 (for step=4)
        int gridW = (maxCx - minCx + 1) * perChunk;
        int gridH = (maxCz - minCz + 1) * perChunk;
        int[] topYs = new int[gridW * gridH];
        int[] roofRgbs = new int[gridW * gridH];
        int[] wallRgbs = new int[gridW * gridH];
        Arrays.fill(topYs, Integer.MIN_VALUE);

        int stride = cellStep / 2; // 1 for step=2, 2 for step=4
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                ChunkGrid cg = LIVE_GRIDS.get(chunkKey(cx, cz));
                if (cg == null) continue;
                int baseGx = (cx - minCx) * perChunk;
                int baseGz = (cz - minCz) * perChunk;
                for (int lz = 0; lz < perChunk; lz++) {
                    for (int lx = 0; lx < perChunk; lx++) {
                        int bestH = Integer.MIN_VALUE;
                        int bestR = 0x94A3B8;
                        int bestW = 0x94A3B8;
                        for (int sz = 0; sz < stride; sz++) {
                            for (int sx = 0; sx < stride; sx++) {
                                int srcIdx = (lz * stride + sz) * 8 + (lx * stride + sx);
                                short h = cg.topY[srcIdx];
                                if (h != NO_HEIGHT && h > bestH) {
                                    bestH = h;
                                    bestR = cg.roofRgb[srcIdx];
                                    bestW = cg.wallRgb[srcIdx];
                                }
                            }
                        }
                        if (bestH != Integer.MIN_VALUE) {
                            int dstIdx = (baseGz + lz) * gridW + (baseGx + lx);
                            topYs[dstIdx] = bestH;
                            roofRgbs[dstIdx] = bestR;
                            wallRgbs[dstIdx] = bestW;
                        }
                    }
                }
            }
        }
        return extractBoxes(minCx * 16, minCz * 16, topYs, roofRgbs, wallRgbs, gridW, gridH, cellStep, cityGroundY);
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
                int topY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, lx, lz);
                if (topY < minY) continue;
                pos.set(bx0 + lx, topY, bz0 + lz);
                BlockState state = chunk.getBlockState(pos);
                for (int step = 0; step <= 3 && state.isAir() && topY - step >= minY; step++) {
                    pos.set(bx0 + lx, topY - step, bz0 + lz);
                    state = chunk.getBlockState(pos);
                }
                if (state.isAir() || state.is(Blocks.WATER) || !state.getFluidState().isEmpty()) {
                    continue;
                }
                String desc = state.getBlock().getDescriptionId();
                if (desc.contains("leaves") || desc.contains("log")) {
                    continue;
                }
                MapColor mc = state.getMapColor(level, pos);
                int roof = mc.col != 0 ? mc.col : 0x94A3B8;
                int surface = pos.getY();

                // 下探 2~3 格采样真实外墙立面颜色（避免楼顶装饰覆盖外墙真实颜色）
                int wall = roof;
                if (surface - 3 >= minY) {
                    pos.set(bx0 + lx, surface - 3, bz0 + lz);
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

        int minGround = Integer.MAX_VALUE;
        if (vc >= 4) {
            Arrays.sort(valid, 0, vc);
            minGround = valid[vc / 6];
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
