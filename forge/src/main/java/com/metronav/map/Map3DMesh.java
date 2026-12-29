package com.metronav.map;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

/**
 * 真实外观 3D 城市：用 Xaero 1:1 高度图逐格挤出建筑真实轮廓，屋顶与外墙直接贴 Xaero 区域地图纹理（真实方块颜色）。
 *
 * <p>性能：每个 512x512 区域在后台线程生成网格，一次上传为静态 VBO，之后每帧只需一次矩阵变换绘制；
 * 斜投影下只生成朝向镜头的南/东墙，屋顶按等高贪心合并；远景使用 8 格精度 LOD；GPU 网格按 LRU 回收。
 * 平行投影中同一屏幕像素上的表面高度越高越靠近镜头，因此深度直接取高度即可无排序正确遮挡。
 */
public final class Map3DMesh {
    private Map3DMesh() {}

    static final int CELL = 2;          // 精细网格：每格 2x2 方块
    static final int N = 512 / CELL;    // 256
    static final int COARSE_DIV = 4;    // 远景：每格 8x8 方块
    static final int CN = N / COARSE_DIV;
    private static final short NO_HEIGHT = Short.MIN_VALUE;
    private static final int MAX_GPU_REGIONS = computeGpuRegionLimit(Runtime.getRuntime().maxMemory());
    private static final int MAX_FINE_GPU_REGIONS = computeFineGpuRegionLimit(Runtime.getRuntime().maxMemory());
    private static final int MAX_UPLOADS_PER_FRAME = 2;
    private static final float DEPTH_PER_BLOCK = 1.5f;
    private static volatile boolean interactivePanning = false;
    private static final List<MapCache.RegionTile> VISIBLE_SCRATCH = new ArrayList<>(64);
    private static final Matrix4f SCRATCH_BASE_MV = new Matrix4f();
    private static final Matrix4f SCRATCH_LOCAL = new Matrix4f();
    private static final Matrix4f SCRATCH_MV = new Matrix4f();

    public static void setInteractivePanning(boolean panning) {
        interactivePanning = panning;
    }

    /** 按客户端可用堆内存分档确定常驻 GPU 区域上限，兼顾低配集显安全与大城 179+ 区域零驱逐。 */
    public static int computeGpuRegionLimit(long maxHeapBytes) {
        long gib = 1024L * 1024L * 1024L;
        if (maxHeapBytes > 0 && maxHeapBytes <= 2L * gib) return 96;
        if (maxHeapBytes > 0 && maxHeapBytes <= 4L * gib) return 160;
        return 240;
    }

    public static int computeFineGpuRegionLimit(long maxHeapBytes) {
        long gib = 1024L * 1024L * 1024L;
        if (maxHeapBytes > 0 && maxHeapBytes <= 2L * gib) return 12;
        if (maxHeapBytes > 0 && maxHeapBytes <= 4L * gib) return 18;
        return 28;
    }

    public static int maxGpuRegions() {
        return MAX_GPU_REGIONS;
    }

    public static int maxFineGpuRegions() {
        return MAX_FINE_GPU_REGIONS;
    }

    /** CPU 网格：每顶点 x,h,z,u,v 五个 float + 一个明暗字节。 */
    public static final class MeshData {
        public final float[] v;
        public final byte[] shade;
        public final int vertexCount;

        MeshData(float[] v, byte[] shade, int vertexCount) {
            this.v = v;
            this.shade = shade;
            this.vertexCount = vertexCount;
        }
    }

    private static final class RegionEntry {
        final byte[] fine;
        final byte[] coarse;
        volatile MeshData fineData;
        volatile MeshData coarseData;
        volatile boolean fineBuilding;
        volatile boolean coarseBuilding;
        VertexBuffer fineVbo;
        VertexBuffer coarseVbo;
        boolean fineEmpty;
        boolean coarseEmpty;
        long lastDrawFrame;

        RegionEntry(byte[] fine, byte[] coarse) {
            this.fine = fine;
            this.coarse = coarse;
        }
    }

    private static final Map<Long, RegionEntry> REGIONS = new ConcurrentHashMap<>();
    private static final ExecutorService MESHER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "metronav-3d-mesher");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static BufferBuilder uploadBuilder;
    private static long frameCounter = 0L;

    public static void submitIngest(int rx, int rz, short[] heights, int[] pixels) {
        MESHER.submit(() -> {
            try {
                ingest(rx, rz, heights, pixels);
            } catch (Throwable ignored) {
            }
        });
    }

    private static long key(int rx, int rz) {
        return (((long) rx) << 32) ^ (rz & 0xffffffffL);
    }

    public static boolean hasAny() {
        return !REGIONS.isEmpty();
    }

    /** 释放全部 GPU 网格（兼容非渲染线程调用）。 */
    public static void clear() {
        List<RegionEntry> old = new ArrayList<>(REGIONS.values());
        REGIONS.clear();
        Runnable dispose = () -> {
            for (RegionEntry e : old) {
                closeVbos(e);
            }
        };
        if (RenderSystem.isOnRenderThread()) {
            dispose.run();
        } else {
            RenderSystem.recordRenderCall(dispose::run);
        }
    }

    private static void closeVbos(RegionEntry e) {
        if (e.fineVbo != null) {
            e.fineVbo.close();
            e.fineVbo = null;
        }
        if (e.coarseVbo != null) {
            e.coarseVbo.close();
            e.coarseVbo = null;
        }
    }

    /** Xaero 解码线程调用：只保存紧凑的相对高度网格（64KB/区域），网格按需在后台生成。 */
    public static void ingest(int rx, int rz, short[] heights, int[] abgr) {
        byte[] fine = computeRelGrid(heights, abgr);
        if (fine == null) {
            return;
        }
        RegionEntry old = REGIONS.put(key(rx, rz), new RegionEntry(fine, downsample(fine)));
        if (old != null) {
            RenderSystem.recordRenderCall(() -> closeVbos(old));
        }
    }

    /** 每 2x2 方块一格的相对地面高度（0=非建筑，3..220=建筑高度）。 */
    static byte[] computeRelGrid(short[] heights, int[] abgr) {
        if (heights == null || heights.length < 262144 || abgr == null || abgr.length < 262144) {
            return null;
        }
        int[] h = new int[N * N];
        boolean[] green = new boolean[N * N];
        int[] sH = new int[4];
        int valid = 0;
        for (int cz = 0; cz < N; cz++) {
            for (int cx = 0; cx < N; cx++) {
                int vc = 0;
                int grass = 0;
                for (int dz = 0; dz < CELL; dz++) {
                    int row = (cz * CELL + dz) * 512 + cx * CELL;
                    for (int dx = 0; dx < CELL; dx++) {
                        int idx = row + dx;
                        short sh = heights[idx];
                        int c = abgr[idx];
                        if (sh == NO_HEIGHT || c == 0) continue;
                        int r = c & 255, g = (c >> 8) & 255, b = (c >> 16) & 255;
                        if (b > r + 28 && b > g + 15) continue; // 水面
                        if (g > r + 10 && g > b + 12) grass++;
                        sH[vc++] = sh;
                    }
                }
                int i = cz * N + cx;
                if (vc == 0) {
                    h[i] = Integer.MIN_VALUE;
                    continue;
                }
                Arrays.sort(sH, 0, vc);
                h[i] = sH[vc >= 3 ? vc - 2 : vc - 1]; // 次高值：过滤单格路灯/避雷针尖刺
                green[i] = grass == vc;
                valid++;
            }
        }
        if (valid < 64) {
            return null;
        }
        // 8x8 街区瓦片（64x64 方块）20% 分位求地面，再 3x3 邻域中位数：高台与低洼城区各自对齐真实地面
        int tiles = 8, tileCells = N / tiles;
        int[] tileLow = new int[tiles * tiles];
        int[] buf = new int[tileCells * tileCells];
        for (int tz = 0; tz < tiles; tz++) {
            for (int tx = 0; tx < tiles; tx++) {
                int tc = 0;
                for (int dz = 0; dz < tileCells; dz++) {
                    int row = (tz * tileCells + dz) * N + tx * tileCells;
                    for (int dx = 0; dx < tileCells; dx++) {
                        int v = h[row + dx];
                        if (v != Integer.MIN_VALUE) buf[tc++] = v;
                    }
                }
                if (tc >= 16) {
                    Arrays.sort(buf, 0, tc);
                    tileLow[tz * tiles + tx] = buf[tc / 5];
                } else {
                    tileLow[tz * tiles + tx] = Integer.MIN_VALUE;
                }
            }
        }
        int[] base = new int[tiles * tiles];
        int[] nb = new int[9];
        for (int tz = 0; tz < tiles; tz++) {
            for (int tx = 0; tx < tiles; tx++) {
                int nc = 0;
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int z = tz + dz, x = tx + dx;
                        if (z < 0 || z >= tiles || x < 0 || x >= tiles) continue;
                        int v = tileLow[z * tiles + x];
                        if (v != Integer.MIN_VALUE) nb[nc++] = v;
                    }
                }
                if (nc == 0) {
                    base[tz * tiles + tx] = Integer.MIN_VALUE;
                } else {
                    Arrays.sort(nb, 0, nc);
                    base[tz * tiles + tx] = nb[nc / 2];
                }
            }
        }
        byte[] rel = new byte[N * N];
        for (int cz = 0; cz < N; cz++) {
            for (int cx = 0; cx < N; cx++) {
                int i = cz * N + cx;
                int b = base[(cz / tileCells) * tiles + cx / tileCells];
                if (h[i] == Integer.MIN_VALUE || b == Integer.MIN_VALUE) continue;
                int r = h[i] - b;
                if (green[i] && r <= 14) continue; // 行道树冠/草坡
                if (r < 3) continue;
                rel[i] = (byte) Math.min(220, r);
            }
        }
        return rel;
    }

    /** 远景 LOD：4x4 精细格合并，建筑占比不足 40% 视为空地，否则取 60% 分位高度。 */
    static byte[] downsample(byte[] fine) {
        byte[] out = new byte[CN * CN];
        int[] buf = new int[COARSE_DIV * COARSE_DIV];
        for (int cz = 0; cz < CN; cz++) {
            for (int cx = 0; cx < CN; cx++) {
                int c = 0;
                for (int dz = 0; dz < COARSE_DIV; dz++) {
                    int row = (cz * COARSE_DIV + dz) * N + cx * COARSE_DIV;
                    for (int dx = 0; dx < COARSE_DIV; dx++) {
                        int v = fine[row + dx] & 255;
                        if (v > 0) buf[c++] = v;
                    }
                }
                if (c >= 7) {
                    Arrays.sort(buf, 0, c);
                    out[cz * CN + cx] = (byte) buf[c * 6 / 10];
                }
            }
        }
        return out;
    }

    /** 网格生成（纯 CPU，可单测）：屋顶按等高贪心合并，只生成斜视可见的南墙与东墙。 */
    static MeshData buildMesh(byte[] rel, int n, int cell) {
        MeshBuilder mb = new MeshBuilder();
        boolean[] used = new boolean[n * n];
        for (int z = 0; z < n; z++) {
            for (int x = 0; x < n; x++) {
                int i = z * n + x;
                int hv = rel[i] & 255;
                if (hv == 0 || used[i]) continue;
                int w = 1;
                while (x + w < n && !used[i + w] && (rel[i + w] & 255) == hv) w++;
                int d = 1;
                outer:
                while (z + d < n) {
                    int row = (z + d) * n + x;
                    for (int k = 0; k < w; k++) {
                        if (used[row + k] || (rel[row + k] & 255) != hv) break outer;
                    }
                    d++;
                }
                for (int dz = 0; dz < d; dz++) {
                    Arrays.fill(used, (z + dz) * n + x, (z + dz) * n + x + w, true);
                }
                float x0 = x * cell, z0 = z * cell, x1 = (x + w) * cell, z1 = (z + d) * cell;
                mb.vert(x0, hv, z0, x0, z0, 255);
                mb.vert(x0, hv, z1, x0, z1, 255);
                mb.vert(x1, hv, z1, x1, z1, 255);
                mb.vert(x1, hv, z0, x1, z0, 255);
            }
        }
        // 南墙（法线 +Z）：本格高于南邻时，墙面贴屋顶南缘像素颜色
        for (int z = 0; z < n; z++) {
            int x = 0;
            while (x < n) {
                int hi = rel[z * n + x] & 255;
                int lo = z + 1 < n ? rel[(z + 1) * n + x] & 255 : 0;
                if (hi <= lo) {
                    x++;
                    continue;
                }
                int x2 = x + 1;
                while (x2 < n && (rel[z * n + x2] & 255) == hi
                        && (z + 1 < n ? rel[(z + 1) * n + x2] & 255 : 0) == lo) {
                    x2++;
                }
                float zb = (z + 1) * cell, xa = x * cell, xb = x2 * cell, vv = zb - 0.5f;
                int bot = lo == 0 ? 132 : 170;
                mb.vert(xa, hi, zb, xa, vv, 210);
                mb.vert(xa, lo, zb, xa, vv, bot);
                mb.vert(xb, lo, zb, xb, vv, bot);
                mb.vert(xb, hi, zb, xb, vv, 210);
                x = x2;
            }
        }
        // 东墙（法线 +X）
        for (int x = 0; x < n; x++) {
            int z = 0;
            while (z < n) {
                int hi = rel[z * n + x] & 255;
                int lo = x + 1 < n ? rel[z * n + x + 1] & 255 : 0;
                if (hi <= lo) {
                    z++;
                    continue;
                }
                int z2 = z + 1;
                while (z2 < n && (rel[z2 * n + x] & 255) == hi
                        && (x + 1 < n ? rel[z2 * n + x + 1] & 255 : 0) == lo) {
                    z2++;
                }
                float xb = (x + 1) * cell, za = z * cell, zb = z2 * cell, uu = xb - 0.5f;
                int bot = lo == 0 ? 104 : 136;
                mb.vert(xb, hi, za, uu, za, 168);
                mb.vert(xb, hi, zb, uu, zb, 168);
                mb.vert(xb, lo, zb, uu, zb, bot);
                mb.vert(xb, lo, za, uu, za, bot);
                z = z2;
            }
        }
        return mb.build();
    }

    private static final class MeshBuilder {
        float[] v = new float[4096 * 5];
        byte[] s = new byte[4096];
        int n = 0;

        void vert(float x, float h, float z, float ub, float vb, int shade) {
            if (n == s.length) {
                v = Arrays.copyOf(v, v.length * 2);
                s = Arrays.copyOf(s, s.length * 2);
            }
            int o = n * 5;
            v[o] = x;
            v[o + 1] = h;
            v[o + 2] = z;
            v[o + 3] = ub / 512.0f;
            v[o + 4] = vb / 512.0f;
            s[n] = (byte) shade;
            n++;
        }

        MeshData build() {
            return new MeshData(Arrays.copyOf(v, n * 5), Arrays.copyOf(s, n), n);
        }
    }

    private static void requestBuild(RegionEntry e, boolean fine) {
        if (fine) {
            if (e.fineBuilding || e.fineData != null) return;
            e.fineBuilding = true;
            MESHER.submit(() -> {
                try {
                    e.fineData = buildMesh(e.fine, N, CELL);
                } finally {
                    e.fineBuilding = false;
                }
            });
        } else {
            if (e.coarseBuilding || e.coarseData != null) return;
            e.coarseBuilding = true;
            MESHER.submit(() -> {
                try {
                    e.coarseData = buildMesh(e.coarse, CN, CELL * COARSE_DIV);
                } finally {
                    e.coarseBuilding = false;
                }
            });
        }
    }

    private static VertexBuffer upload(MeshData md) {
        if (md.vertexCount == 0) {
            return null;
        }
        if (uploadBuilder == null) {
            uploadBuilder = new BufferBuilder(1 << 20);
        }
        BufferBuilder bb = uploadBuilder;
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        float[] v = md.v;
        byte[] s = md.shade;
        for (int i = 0; i < md.vertexCount; i++) {
            int o = i * 5;
            int c = s[i] & 255;
            bb.vertex(v[o], v[o + 1], v[o + 2]).uv(v[o + 3], v[o + 4]).color(c, c, c, 255).endVertex();
        }
        VertexBuffer vbo = new VertexBuffer(VertexBuffer.Usage.STATIC);
        vbo.bind();
        vbo.upload(bb.end());
        VertexBuffer.unbind();
        return vbo;
    }

    /**
     * 渲染线程：按可见区域绘制真实外观 3D 城市。
     *
     * @param effect 0..1 倾斜过渡系数（为 0 时高度压平回 2D 地图）
     * @return 是否已由本渲染器处理（有 Xaero 区域网格）
     */
    public static boolean render(GuiGraphics ctx, double viewCX, double viewCZ, double zoomX, double zoomZ,
                                 double effect, int mapCX, int mapCY, int screenW, int screenH, int topBar) {
        if (REGIONS.isEmpty()) {
            return false;
        }
        frameCounter++;
        boolean useFine = zoomX >= 0.35;
        float ky = (float) (zoomX * 0.55 * effect); // 每格建筑高度在屏幕上的抬升像素
        float kx = (float) (zoomX * 0.20 * effect); // 轻微东侧视角，露出东立面
        float maxLiftY = 220 * ky, maxLiftX = 220 * kx;

        VISIBLE_SCRATCH.clear();
        for (MapCache.RegionTile tile : MapCache.get().getRegionTiles()) {
            double sx0 = mapCX + (tile.rx * 512.0 - viewCX) * zoomX;
            double sz0 = mapCY + (tile.rz * 512.0 - viewCZ) * zoomZ;
            double sx1 = sx0 + 512.0 * zoomX;
            double sz1 = sz0 + 512.0 * zoomZ;
            if (sx1 < -1 || sx0 - maxLiftX > screenW + 1 || sz1 < topBar - 1 || sz0 - maxLiftY > screenH + 1) {
                continue;
            }
            VISIBLE_SCRATCH.add(tile);
        }
        if (VISIBLE_SCRATCH.isEmpty()) {
            return true;
        }

        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.depthMask(true);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        // 必须左乘 RenderSystem.getModelViewMatrix()（含 GUI 的 z=-11000 偏移），否则会被 ortho(1000..21000) 裁切！
        SCRATCH_BASE_MV.set(RenderSystem.getModelViewMatrix()).mul(ctx.pose().last().pose());
        Matrix4f proj = RenderSystem.getProjectionMatrix();

        // 交互拖动/惯性滑行期间禁止 LRU 驱逐与精细 VBO 上传，但允许最多 1 个缺失粗略远景 VBO 补齐以防长时间空白
        int coarseUploadBudget = interactivePanning ? 1 : MAX_UPLOADS_PER_FRAME;
        int fineUploadBudget = interactivePanning ? 0 : MAX_UPLOADS_PER_FRAME;
        int uploads = 0;
        for (int vi = 0; vi < VISIBLE_SCRATCH.size(); vi++) {
            MapCache.RegionTile tile = VISIBLE_SCRATCH.get(vi);
            RegionEntry e = REGIONS.get(key(tile.rx, tile.rz));
            if (e == null) continue;
            // 先确保远景 LOD 就绪（体积小、生成快），放大后再升级为精细网格
            if (e.coarseVbo == null && !e.coarseEmpty) {
                MeshData md = e.coarseData;
                if (md != null && uploads < coarseUploadBudget) {
                    if (md.vertexCount == 0) {
                        e.coarseEmpty = true;
                    } else {
                        e.coarseVbo = upload(md);
                        uploads++;
                    }
                    e.coarseData = null;
                } else if (md == null) {
                    requestBuild(e, false);
                }
            }
            if (useFine && e.fineVbo == null && !e.fineEmpty) {
                MeshData md = e.fineData;
                if (md != null && uploads < fineUploadBudget) {
                    if (md.vertexCount == 0) {
                        e.fineEmpty = true;
                    } else {
                        e.fineVbo = upload(md);
                        uploads++;
                    }
                    e.fineData = null;
                } else if (md == null) {
                    requestBuild(e, true);
                }
            }
            VertexBuffer vbo = useFine && e.fineVbo != null ? e.fineVbo : e.coarseVbo;
            if (vbo == null) continue;
            e.lastDrawFrame = frameCounter;
            // 区域局部坐标 (x, h, z) -> 屏幕：平行斜投影，深度 = 高度（正 Z 越靠近镜头）
            float tx = (float) (mapCX + (tile.rx * 512.0 - viewCX) * zoomX);
            float ty = (float) (mapCY + (tile.rz * 512.0 - viewCZ) * zoomZ);
            SCRATCH_LOCAL.set(
                    (float) zoomX, 0f, 0f, 0f,
                    -kx, -ky, DEPTH_PER_BLOCK, 0f,
                    0f, (float) zoomZ, 0f, 0f,
                    tx, ty, 10f, 1f);
            SCRATCH_MV.set(SCRATCH_BASE_MV).mul(SCRATCH_LOCAL);
            RenderSystem.setShaderTexture(0, tile.loc);
            vbo.bind();
            vbo.drawWithShader(SCRATCH_MV, proj, GameRenderer.getPositionTexColorShader());
        }
        VertexBuffer.unbind();

        // 清掉深度，避免遮挡之后绘制的路线/图标/界面
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        RenderSystem.disableDepthTest();
        RenderSystem.enableCull();
        if (uploads > 0 && !interactivePanning) {
            evictGpu();
        }
        return true;
    }

    /** GPU 网格 LRU：超出上限时回收最久未绘制区域（CPU 高度网格保留，再次进入视野时后台重建）。 */
    private static void evictGpu() {
        int count = 0;
        for (RegionEntry e : REGIONS.values()) {
            if (e.fineVbo != null || e.coarseVbo != null) count++;
        }
        while (count > MAX_GPU_REGIONS) {
            RegionEntry oldest = null;
            for (RegionEntry e : REGIONS.values()) {
                if ((e.fineVbo != null || e.coarseVbo != null) && e.lastDrawFrame < frameCounter
                        && (oldest == null || e.lastDrawFrame < oldest.lastDrawFrame)) {
                    oldest = e;
                }
            }
            if (oldest == null) return;
            closeVbos(oldest);
            count--;
        }
        // 精细网格额外回收：不在本帧使用的精细 VBO 超过上限时释放
        int fineCount = 0;
        for (RegionEntry e : REGIONS.values()) {
            if (e.fineVbo != null) fineCount++;
        }
        while (fineCount > MAX_FINE_GPU_REGIONS) {
            RegionEntry oldest = null;
            for (RegionEntry e : REGIONS.values()) {
                if (e.fineVbo != null && e.lastDrawFrame < frameCounter
                        && (oldest == null || e.lastDrawFrame < oldest.lastDrawFrame)) {
                    oldest = e;
                }
            }
            if (oldest == null) return;
            oldest.fineVbo.close();
            oldest.fineVbo = null;
            fineCount--;
        }
    }
}
