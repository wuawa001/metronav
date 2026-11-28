package com.metronav.gui;

import com.metronav.MetroNavConfig;
import com.metronav.MtrBridge;
import com.metronav.map.MapCache;
import com.metronav.map.XaeroLiveBridge;
import com.metronav.map.XaeroMapSource;
import com.metronav.nav.NavReadout;
import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.metronav.nav.RailwayIndex;
import com.metronav.nav.RoutePlanner;
import com.metronav.nav.WalkPlanner;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;

public class MapScreen extends Screen {
    private static final int TOP = 26;
    private final MapCache mapCache = MapCache.get();
    private RailwayIndex index = new RailwayIndex();
    private double viewCX;
    private double viewCZ;
    private double zoom = 0.25;
    private double targetCX;
    private double targetCZ;
    private double targetZoom = 0.25;
    private double velX = 0.0;
    private double velZ = 0.0;
    private long lastFrameNano = 0L;
    private long lastDragNano = 0L;
    private double animTime = 0.0;
    private double lastMouseX = -1.0;
    private double lastMouseY = -1.0;
    private boolean follow = false;
    private boolean initialOverviewSet = false;
    private boolean pressed;
    private double pressX;
    private double pressY;
    private double[] destPos;
    private Long destStationId;
    private RoutePlanner.Plan previewPlan;
    private String statusText = "";
    private int refreshTimer = 0;
    private int lastRouteCount = -1;
    private final List<double[]> waypoints = new ArrayList<>();
    private boolean segmentMode = false;
    private RoutePlanner.Plan segmentPlan;

    public MapScreen() {
        super(Component.literal("MetroNav 地图导航"));
        Minecraft client = Minecraft.getInstance();
        this.mapCache.checkWorldChange(client);
        if (client != null && client.player != null) {
            this.viewCX = client.player.getX();
            this.viewCZ = client.player.getZ();
        }
        this.targetCX = this.viewCX;
        this.targetCZ = this.viewCZ;
        this.targetZoom = this.zoom;
        this.index = buildIndex();
        this.mapCache.setIndex(this.index);
        XaeroMapSource xaero = this.mapCache.getXaero();
        if (xaero == null) {
            xaero = XaeroMapSource.detect(client);
            this.mapCache.setXaero(xaero);
        }
        if (client != null) {
            this.mapCache.update(client);
        }
        if (xaero != null) {
            this.statusText = "全图已加载: Xaero(" + xaero.regionCount() + " 区域) | 车站 "
                    + this.index.stations.size() + " / 线路 " + this.index.routes.size();
        }
    }

    private static RailwayIndex buildIndex() {
        org.mtr.core.data.ClientData data = MtrBridge.getClientData();
        if (data == null) {
            return new RailwayIndex();
        }
        return RailwayIndex.build(data);
    }

    private double computeMinZoom() {
        if (this.mapCache.getXaero() != null) {
            return 0.03;
        }
        double fitTex = (double) Math.max(this.width, this.height - TOP) / (double) Math.max(512, this.mapCache.texSize());
        return Math.min(0.12, fitTex);
    }

    private void fitOverview() {
        fitOverview(true);
    }

    private void fitOverview(boolean animate) {
        Minecraft client = Minecraft.getInstance();
        double px = (client != null && client.player != null) ? client.player.getX() : 0.0;
        double pz = (client != null && client.player != null) ? client.player.getZ() : 0.0;

        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;

        if (this.index != null && !this.index.stations.isEmpty()) {
            for (RailwayIndex.StationNode st : this.index.stations.values()) {
                if (st.x < minX) minX = st.x;
                if (st.x > maxX) maxX = st.x;
                if (st.z < minZ) minZ = st.z;
                if (st.z > maxZ) maxZ = st.z;
            }
        }

        XaeroMapSource xaero = this.mapCache.getXaero();
        if (xaero != null && !xaero.getAllRegions().isEmpty()) {
            double refX = minX <= maxX ? (minX + maxX) * 0.5 : px;
            double refZ = minZ <= maxZ ? (minZ + maxZ) * 0.5 : pz;
            for (long[] reg : xaero.getAllRegions()) {
                double rx0 = reg[0] * 512.0;
                double rz0 = reg[1] * 512.0;
                if (Math.abs(rx0 + 256.0 - refX) <= 8192.0 && Math.abs(rz0 + 256.0 - refZ) <= 8192.0) {
                    if (rx0 < minX) minX = rx0;
                    if (rx0 + 512.0 > maxX) maxX = rx0 + 512.0;
                    if (rz0 < minZ) minZ = rz0;
                    if (rz0 + 512.0 > maxZ) maxZ = rz0 + 512.0;
                }
            }
        }

        double goalX;
        double goalZ;
        double goalZoom;
        if (minX <= maxX) {
            goalX = (minX + maxX) * 0.5;
            goalZ = (minZ + maxZ) * 0.5;
            this.follow = false;
            double spanX = Math.max(800.0, (maxX - minX) * 1.15);
            double spanZ = Math.max(800.0, (maxZ - minZ) * 1.15);
            int availW = Math.max(240, this.width - 32);
            int availH = Math.max(160, this.height - TOP - 28);
            double targetZ = Math.min(availW / spanX, availH / spanZ);
            goalZoom = Math.max(computeMinZoom(), Math.min(0.45, targetZ));
        } else {
            goalX = px;
            goalZ = pz;
            this.follow = false;
            goalZoom = Math.max(computeMinZoom(), 0.25);
        }
        this.velX = 0.0;
        this.velZ = 0.0;
        this.targetCX = goalX;
        this.targetCZ = goalZ;
        this.targetZoom = goalZoom;
        if (!animate) {
            this.viewCX = goalX;
            this.viewCZ = goalZ;
            this.zoom = goalZoom;
        }
    }

    @Override
    protected void init() {
        MtrBridge.requestFullData();
        if (!this.initialOverviewSet) {
            this.initialOverviewSet = true;
            fitOverview(false);
        }
        double minZoom = computeMinZoom();
        if (this.zoom < minZoom) {
            this.zoom = minZoom;
        }
        if (this.zoom > 8.0) {
            this.zoom = 8.0;
        }
        this.targetZoom = Math.max(minZoom, Math.min(8.0, this.targetZoom));

        int btnCount = 7;
        int availW = this.width - 12;
        int gap = 4;
        int btnW = Math.max(52, Math.min(82, (availW - gap * (btnCount - 1)) / btnCount));
        int bx = 6;
        bx = addTopButton(bx, btnW, "清除终点", b -> clearDestination());
        bx = addTopButton(bx, btnW, "车站列表", b -> {
            if (MtrBridge.available()) {
                Minecraft.getInstance().setScreen(new NavScreen());
            } else {
                Minecraft.getInstance().setScreen(new DownloadPromptScreen());
            }
        });
        bx = addTopButton(bx, btnW, "刷新数据", b -> refreshData());
        bx = addTopButton(bx, btnW, this.segmentMode ? "分段: 开" : "分段标点", b -> {
            toggleSegmentMode();
            b.setMessage(Component.literal(this.segmentMode ? "分段: 开" : "分段标点"));
        });
        bx = addTopButton(bx, btnW, "全图总览", b -> fitOverview());
        bx = addTopButton(bx, btnW, "回到玩家", b -> {
            this.follow = true;
            snapViewToPlayer();
        });
        addTopButton(bx, btnW, "关闭", b -> this.onClose());

        if (this.statusText.isEmpty()) {
            this.statusText = "已载入 " + this.index.stations.size() + " 个车站 / " + this.index.routes.size() + " 条线路";
        }
    }

    private int addTopButton(int x, int w, String label, Button.OnPress onPress) {
        Button btn = Button.builder(Component.literal(label), onPress)
                .bounds(x, 3, w, 20)
                .build();
        this.addRenderableWidget(btn);
        return x + w + 4;
    }

    private void refreshData() {
        this.index = buildIndex();
        this.lastRouteCount = this.index.routes.size();
        this.mapCache.setIndex(this.index);
        this.statusText = "已载入 " + this.index.stations.size() + " 个车站 / " + this.index.routes.size() + " 条线路"
                + (this.index.routes.isEmpty() ? "（正在向服务器请求线路数据...）" : "");
    }

    private void snapViewToPlayer() {
        Minecraft client = Minecraft.getInstance();
        if (client != null && client.player != null) {
            this.velX = 0.0;
            this.velZ = 0.0;
            this.targetCX = client.player.getX();
            this.targetCZ = client.player.getZ();
        }
    }

    private void clearDestination() {
        this.destPos = null;
        this.destStationId = null;
        this.previewPlan = null;
        this.waypoints.clear();
        this.segmentPlan = null;
        NavigationSession.get().stop();
        this.statusText = "已清除目的地";
    }

    @Override
    public void tick() {
        Minecraft client = Minecraft.getInstance();
        if (this.follow && client.player != null) {
            this.targetCX = client.player.getX();
            this.targetCZ = client.player.getZ();
        }
        if (client.level != null) {
            this.mapCache.updateRegion(client.level, (int) Math.floor(this.viewCX), (int) Math.floor(this.viewCZ));
            this.mapCache.update(client);
        }
        clampView();
        if (++this.refreshTimer % 40 == 0) {
            RailwayIndex built = buildIndex();
            if (built.routes.size() != this.lastRouteCount || built.stations.size() != this.index.stations.size()) {
                this.index = built;
                this.lastRouteCount = built.routes.size();
                this.mapCache.setIndex(this.index);
                this.statusText = "已载入 " + this.index.stations.size() + " 个车站 / " + this.index.routes.size() + " 条线路"
                        + (this.index.routes.isEmpty() ? "（正在向服务器请求线路数据...）" : "");
            }
            if (this.index.routes.isEmpty()) {
                MtrBridge.requestFullData();
            }
        }
    }

    private void clampView() {
        double limit = 3.0E7;
        this.viewCX = Math.max(-limit, Math.min(limit, this.viewCX));
        this.viewCZ = Math.max(-limit, Math.min(limit, this.viewCZ));
        this.targetCX = Math.max(-limit, Math.min(limit, this.targetCX));
        this.targetCZ = Math.max(-limit, Math.min(limit, this.targetCZ));
    }

    private void updateAnimations(int mouseX, int mouseY) {
        this.lastMouseX = mouseX;
        this.lastMouseY = mouseY;
        long now = System.nanoTime();
        double dt = this.lastFrameNano == 0L ? (1.0 / 60.0) : (now - this.lastFrameNano) * 1.0e-9;
        this.lastFrameNano = now;
        dt = Math.max(0.001, Math.min(0.05, dt));
        this.animTime += dt;

        if (!this.pressed) {
            if (Math.hypot(this.velX, this.velZ) > 0.5) {
                this.targetCX += this.velX * dt;
                this.targetCZ += this.velZ * dt;
                double decay = Math.exp(-7.5 * dt);
                this.velX *= decay;
                this.velZ *= decay;
            } else {
                this.velX = 0.0;
                this.velZ = 0.0;
            }
        }

        double minZoom = computeMinZoom();
        this.targetZoom = Math.max(minZoom, Math.min(8.0, this.targetZoom));
        clampView();

        double posAlpha = 1.0 - Math.exp((this.pressed ? -32.0 : -12.0) * dt);
        double zoomAlpha = 1.0 - Math.exp(-16.0 * dt);

        if (Math.abs(this.targetCX - this.viewCX) < 1.0e-4) {
            this.viewCX = this.targetCX;
        } else {
            this.viewCX += (this.targetCX - this.viewCX) * posAlpha;
        }
        if (Math.abs(this.targetCZ - this.viewCZ) < 1.0e-4) {
            this.viewCZ = this.targetCZ;
        } else {
            this.viewCZ += (this.targetCZ - this.viewCZ) * posAlpha;
        }
        if (Math.abs(this.targetZoom - this.zoom) < 1.0e-5) {
            this.zoom = this.targetZoom;
        } else {
            this.zoom += (this.targetZoom - this.zoom) * zoomAlpha;
        }
    }

    private int mapCX() {
        return this.width / 2;
    }

    private int mapCY() {
        return TOP + (this.height - TOP) / 2;
    }

    private int sx(double wx) {
        return (int) Math.round(mapCX() + (wx - this.viewCX) * this.zoom);
    }

    private int sy(double wz) {
        return (int) Math.round(mapCY() + (wz - this.viewCZ) * this.zoom);
    }

    @Override
    public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        updateAnimations(mouseX, mouseY);
        // Call super.render FIRST so Minecraft's dark screen background is drawn underneath
        super.render(ctx, mouseX, mouseY, delta);

        // Top bar divider line
        ctx.fill(0, TOP - 1, this.width, TOP, NavTheme.BORDER_SUBTLE);

        // Dark map viewport background (revealed cleanly under transparent unexplored pixels)
        ctx.fill(0, TOP, this.width, this.height, 0xFF16202C);

        int cx = mapCX();
        int cy = mapCY();

        RailwayIndex.StationNode hoveredStation = null;
        ctx.enableScissor(0, TOP, this.width, this.height);
        try {
            if (this.mapCache.hasRegionTiles()) {
                // Draw every loaded 512x512 Xaero RegionTile with exact shared floating-point edges
                // so adjacent regions align bit-for-bit with zero 1px gaps, zero +1px stretch, and
                // exact registration with XaeroLiveBridge and station markers.
                Matrix4f mat = ctx.pose().last().pose();
                Tesselator tess = Tesselator.getInstance();
                BufferBuilder buf = tess.getBuilder();
                RenderSystem.setShader(GameRenderer::getPositionTexShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                for (MapCache.RegionTile tile : this.mapCache.getRegionTiles()) {
                    int rx0 = tile.rx * 512;
                    int rz0 = tile.rz * 512;
                    double ox = cx + (rx0 - this.viewCX) * this.zoom;
                    double oz = cy + (rz0 - this.viewCZ) * this.zoom;
                    double oxEnd = cx + (rx0 + 512.0 - this.viewCX) * this.zoom;
                    double ozEnd = cy + (rz0 + 512.0 - this.viewCZ) * this.zoom;
                    drawFloatTextureQuad(mat, buf, tile.loc, ox, oz, oxEnd, ozEnd);
                }
                RenderSystem.disableBlend();
                XaeroLiveBridge.drawLiveRegions(ctx, this.viewCX, this.viewCZ, this.zoom, cx, cy, this.width, this.height, TOP);
                drawAllNetworkRoutes(ctx);
            } else if (XaeroLiveBridge.isLiveUsable()) {
                // Brand-new multiplayer server before Xaero writes .xwmc to disk: render live GPU tiles directly
                XaeroLiveBridge.drawLiveRegions(ctx, this.viewCX, this.viewCZ, this.zoom, cx, cy, this.width, this.height, TOP);
                drawAllNetworkRoutes(ctx);
            } else if (this.mapCache.ready()) {
                int rx0 = this.mapCache.regionX0();
                int rz0 = this.mapCache.regionZ0();
                int ts = this.mapCache.texSize();
                double ox = cx + (rx0 - this.viewCX) * this.zoom;
                double oz = cy + (rz0 - this.viewCZ) * this.zoom;
                double oxEnd = cx + (rx0 + (double) ts - this.viewCX) * this.zoom;
                double ozEnd = cy + (rz0 + (double) ts - this.viewCZ) * this.zoom;
                Matrix4f mat = ctx.pose().last().pose();
                Tesselator tess = Tesselator.getInstance();
                BufferBuilder buf = tess.getBuilder();
                RenderSystem.setShader(GameRenderer::getPositionTexShader);
                RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                drawFloatTextureQuad(mat, buf, MapCache.BASE_LOC, ox, oz, oxEnd, ozEnd);
                drawFloatTextureQuad(mat, buf, MapCache.OVERLAY_LOC, ox, oz, oxEnd, ozEnd);
                RenderSystem.disableBlend();
            } else {
                drawMapGrid(ctx);
                ctx.drawCenteredString(this.font, "地图加载中...", cx, cy - 8, NavTheme.TEXT_PRIMARY);
            }

            // Draw routes, waypoints, stations, destination, and player clipped to map viewport
            if (this.previewPlan != null) {
                drawPlan(ctx);
            } else if (this.segmentPlan == null && NavigationSession.get().isActive()) {
                drawActiveSessionRoute(ctx);
            }
            drawSegmentPlan(ctx);
            drawWaypoints(ctx);
            final RailwayIndex.StationNode[] hoveredRef = new RailwayIndex.StationNode[1];
            ctx.drawManaged(() -> {
                hoveredRef[0] = drawStationsAndFindHover(ctx, mouseX, mouseY);
                drawDestination(ctx);
                drawPlayer(ctx);
            });
            hoveredStation = hoveredRef[0];
        } finally {
            ctx.disableScissor();
        }

        // Left Floating Route Itinerary / Active Guidance Card
        drawRouteItineraryCard(ctx);

        // Top-Right Compass Rose Widget
        Minecraft client = Minecraft.getInstance();
        float yaw = (client != null && client.player != null) ? client.player.getYRot() : 0.0f;
        int compCX = this.width - 24;
        int compCY = TOP + 24;
        NavTheme.drawCompassWidget(ctx, this.font, compCX, compCY, 16, yaw);

        // Floating Zoom [全] / [+] / [-] buttons drawn on top of map
        drawZoomButtons(ctx, mouseX, mouseY);

        // Bottom-Right Dynamic Scale Bar
        NavTheme.drawScaleBar(ctx, this.font, this.width - 8, this.height - 6, this.zoom);

        // Bottom-Left Status & Cursor World Coordinate Pill
        drawBottomStatusPill(ctx, mouseX, mouseY);

        // Hovered Station Detail Tooltip Card
        if (hoveredStation != null && mouseY > TOP + 2) {
            drawHoveredStationCard(ctx, hoveredStation, mouseX, mouseY);
        }
    }

    private void drawAllNetworkRoutes(GuiGraphics ctx) {
        if (this.index == null || this.index.routes.isEmpty()) {
            return;
        }
        Matrix4f mat = ctx.pose().last().pose();
        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        boolean started = false;
        Set<Long> drawnSegments = new HashSet<>();
        for (RailwayIndex.RouteNode route : this.index.routes.values()) {
            List<Long> sids = route.stationIds;
            if (sids == null || sids.size() < 2) {
                continue;
            }
            int col = 0xAA000000 | (route.color & 0xFFFFFF);
            for (int i = 0; i + 1 < sids.size(); i++) {
                long idA = sids.get(i);
                long idB = sids.get(i + 1);
                long segKey = (Math.min(idA, idB) * 31L) ^ Math.max(idA, idB) ^ ((long) (route.color & 0xFFFFFF) << 32);
                if (!drawnSegments.add(segKey)) {
                    continue;
                }
                RailwayIndex.StationNode a = this.index.stations.get(idA);
                RailwayIndex.StationNode b = this.index.stations.get(idB);
                if (a != null && b != null) {
                    started = appendWorldLineQuad(mat, buf, started, a.x, a.z, b.x, b.z, col, 2.0f);
                }
            }
            if (route.circular && sids.size() >= 2) {
                long idA = sids.get(sids.size() - 1);
                long idB = sids.get(0);
                long segKey = (Math.min(idA, idB) * 31L) ^ Math.max(idA, idB) ^ ((long) (route.color & 0xFFFFFF) << 32);
                if (drawnSegments.add(segKey)) {
                    RailwayIndex.StationNode a = this.index.stations.get(idA);
                    RailwayIndex.StationNode b = this.index.stations.get(idB);
                    if (a != null && b != null) {
                        started = appendWorldLineQuad(mat, buf, started, a.x, a.z, b.x, b.z, col, 2.0f);
                    }
                }
            }
        }
        if (started) {
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
            BufferUploader.drawWithShader(buf.end());
            RenderSystem.disableBlend();
        }
    }

    private void drawZoomButtons(GuiGraphics ctx, int mouseX, int mouseY) {
        int bx = this.width - 28;
        int byFit = this.height - 98;
        int byPlus = this.height - 76;
        int byMinus = this.height - 54;
        boolean hoverFit = mouseX >= bx && mouseX < bx + 20 && mouseY >= byFit && mouseY < byFit + 20;
        boolean hoverPlus = mouseX >= bx && mouseX < bx + 20 && mouseY >= byPlus && mouseY < byPlus + 20;
        boolean hoverMinus = mouseX >= bx && mouseX < bx + 20 && mouseY >= byMinus && mouseY < byMinus + 20;

        NavTheme.drawRoundedCard(ctx, bx, byFit, 20, 20,
                hoverFit ? NavTheme.SIGN_BLUE : NavTheme.BG_CARD, NavTheme.BORDER_SUBTLE);
        ctx.drawCenteredString(this.font, "全", bx + 10, byFit + 6, NavTheme.TEXT_PRIMARY);

        NavTheme.drawRoundedCard(ctx, bx, byPlus, 20, 20,
                hoverPlus ? NavTheme.SIGN_BLUE : NavTheme.BG_CARD, NavTheme.BORDER_SUBTLE);
        ctx.drawCenteredString(this.font, "+", bx + 10, byPlus + 6, NavTheme.TEXT_PRIMARY);

        NavTheme.drawRoundedCard(ctx, bx, byMinus, 20, 20,
                hoverMinus ? NavTheme.SIGN_BLUE : NavTheme.BG_CARD, NavTheme.BORDER_SUBTLE);
        ctx.drawCenteredString(this.font, "-", bx + 10, byMinus + 6, NavTheme.TEXT_PRIMARY);
    }

    private void drawMapGrid(GuiGraphics ctx) {
        int stepWorld = this.zoom < 0.15 ? 1000 : (this.zoom < 0.35 ? 500 : (this.zoom < 0.7 ? 250 : 100));
        int startX = ((int) Math.floor((this.viewCX - this.width / this.zoom) / stepWorld)) * stepWorld;
        int endX = ((int) Math.ceil((this.viewCX + this.width / this.zoom) / stepWorld)) * stepWorld;
        for (int wx = startX; wx <= endX; wx += stepWorld) {
            int x = sx(wx);
            if (x >= 0 && x < this.width) {
                ctx.fill(x, TOP, x + 1, this.height, 0x2293C5FD);
            }
        }
        int startZ = ((int) Math.floor((this.viewCZ - this.height / this.zoom) / stepWorld)) * stepWorld;
        int endZ = ((int) Math.ceil((this.viewCZ + this.height / this.zoom) / stepWorld)) * stepWorld;
        for (int wz = startZ; wz <= endZ; wz += stepWorld) {
            int y = sy(wz);
            if (y >= TOP && y < this.height) {
                ctx.fill(0, y, this.width, y + 1, 0x2293C5FD);
            }
        }
    }

    private void drawPlan(GuiGraphics ctx) {
        if (this.previewPlan == null) return;
        drawPlanObject(ctx, this.previewPlan);
    }

    private void drawPlanObject(GuiGraphics ctx, RoutePlanner.Plan plan) {
        if (plan == null || plan.legs == null) return;
        for (RoutePlanner.Leg leg : plan.legs) {
            int width = leg.isMetro() ? 5 : 4;
            for (int i = 0; i + 1 < leg.points.size(); i++) {
                double[] a = leg.points.get(i);
                double[] b = leg.points.get(i + 1);
                drawWorldLine(ctx, a[0], a[2], b[0], b[2], 0xCC0F172A, width);
            }
        }
        for (RoutePlanner.Leg leg : plan.legs) {
            int color = leg.isMetro() ? (0xFF000000 | leg.color) : NavTheme.ACCENT_CYAN;
            int width = leg.isMetro() ? 3 : 2;
            for (int i = 0; i + 1 < leg.points.size(); i++) {
                double[] a = leg.points.get(i);
                double[] b = leg.points.get(i + 1);
                if (leg.isMetro()) {
                    drawWorldLine(ctx, a[0], a[2], b[0], b[2], color, width);
                } else {
                    drawDashedLine(ctx, a[0], a[2], b[0], b[2], color);
                }
            }
            if (leg.isMetro() && !leg.points.isEmpty()) {
                double[] first = leg.points.get(0);
                double[] last = leg.points.get(leg.points.size() - 1);
                drawInterchangeDot(ctx, sx(first[0]), sy(first[2]), color);
                drawInterchangeDot(ctx, sx(last[0]), sy(last[2]), color);
            }
        }
    }

    private void drawActiveSessionRoute(GuiGraphics ctx) {
        NavigationSession session = NavigationSession.get();
        int count = session.waypointCount();
        int cur = session.currentIndex();
        if (count <= 0) return;

        Minecraft client = Minecraft.getInstance();
        NavigationSession.Waypoint target = session.currentTarget();
        if (client != null && client.player != null && target != null) {
            double px = client.player.getX();
            double pz = client.player.getZ();
            int c = target.isMetro() ? NavTheme.opaque(target.lineColor) : NavTheme.ACCENT_CYAN;
            drawWorldLine(ctx, px, pz, target.x, target.z, 0xCC0F172A, 4);
            drawWorldLine(ctx, px, pz, target.x, target.z, c, 2);
        }

        for (int i = 0; i + 1 < count; i++) {
            NavigationSession.Waypoint a = session.waypointAt(i);
            NavigationSession.Waypoint b = session.waypointAt(i + 1);
            if (a == null || b == null || a.legIndex != b.legIndex) continue;
            boolean passed = (i + 1) < cur;
            int baseCol = a.isMetro() ? NavTheme.opaque(a.lineColor) : NavTheme.ACCENT_CYAN;
            int col = passed ? NavTheme.withAlpha(baseCol, 100) : baseCol;
            if (!passed) {
                drawWorldLine(ctx, a.x, a.z, b.x, b.z, 0xCC0F172A, a.isMetro() ? 5 : 4);
            }
            drawWorldLine(ctx, a.x, a.z, b.x, b.z, col, a.isMetro() ? 3 : 2);
        }
    }

    private void drawInterchangeDot(GuiGraphics ctx, int x, int y, int color) {
        if (x < -10 || y < TOP - 5 || x > this.width + 10 || y > this.height + 10) return;
        ctx.fill(x - 4, y - 4, x + 5, y + 5, 0xFF0F172A);
        ctx.fill(x - 3, y - 3, x + 4, y + 4, 0xFFFFFFFF);
        ctx.fill(x - 2, y - 2, x + 3, y + 3, color);
    }

    private RailwayIndex.StationNode drawStationsAndFindHover(GuiGraphics ctx, int mouseX, int mouseY) {
        int labeledCount = 0;
        boolean showLabels = this.zoom >= 1.25;
        RailwayIndex.StationNode hovered = null;
        double bestHoverDist = 10.0;

        for (RailwayIndex.StationNode st : this.index.stations.values()) {
            int x = sx(st.x);
            int y = sy(st.z);
            if (x < -8 || y < TOP - 4 || x > this.width + 8 || y > this.height + 8) {
                continue;
            }
            double md = Math.hypot(mouseX - x, mouseY - y);
            boolean isHover = md < bestHoverDist && mouseY >= TOP;
            if (isHover) {
                bestHoverDist = md;
                hovered = st;
            }

            int stColor = 0xFF000000 | st.color;
            Set<Long> routeIds = this.index.routesAtStation.get(st.id);
            boolean isTransferHub = routeIds != null && routeIds.size() >= 2;

            if (isHover) {
                ctx.fill(x - 5, y - 5, x + 6, y + 6, NavTheme.ACCENT_CYAN);
            }
            if (isTransferHub) {
                ctx.fill(x - 4, y - 4, x + 5, y + 5, 0xEE0F172A);
                ctx.fill(x - 3, y - 3, x + 4, y + 4, 0xFFFFFFFF);
                ctx.fill(x - 2, y - 2, x + 3, y + 3, stColor);
            } else {
                ctx.fill(x - 3, y - 3, x + 4, y + 4, 0xEE0F172A);
                ctx.fill(x - 2, y - 2, x + 3, y + 3, stColor);
            }

            if (showLabels && labeledCount < 85) {
                int lw = this.font.width(st.name);
                int lx = x + 6;
                int ly = y - 5;
                ctx.fill(lx - 2, ly - 1, lx + lw + 2, ly + 9, 0x991E344E);
                ctx.drawString(this.font, st.name, lx, ly, isHover ? NavTheme.ACCENT_CYAN : NavTheme.TEXT_PRIMARY);
                labeledCount++;
            }
        }
        return hovered;
    }

    @SuppressWarnings("unused")
    private void drawStations(GuiGraphics ctx) {
        drawStationsAndFindHover(ctx, -999, -999);
    }

    private void drawDestination(GuiGraphics ctx) {
        double dx;
        double dz;
        String label = "目的地";
        if (this.destPos != null) {
            dx = this.destPos[0];
            dz = this.destPos[2];
            if (this.destStationId != null) {
                RailwayIndex.StationNode st = this.index.stations.get(this.destStationId);
                if (st != null) label = st.name;
            }
        } else if (NavigationSession.get().isActive()) {
            NavigationSession session = NavigationSession.get();
            int count = session.waypointCount();
            if (count <= 0) return;
            NavigationSession.Waypoint last = session.waypointAt(count - 1);
            if (last == null) return;
            dx = last.x;
            dz = last.z;
            label = session.destinationName();
        } else {
            return;
        }

        int x = sx(dx);
        int y = sy(dz);
        if (x < -30 || y < TOP - 10 || x > this.width + 30 || y > this.height + 30) {
            return;
        }
        double destPulse = (this.animTime * 1.2) % 1.0;
        int dpr = 6 + (int) Math.round(destPulse * 7.0);
        int dpa = (int) Math.round((1.0 - destPulse) * 120.0);
        if (dpa > 8) {
            ctx.fill(x - dpr, y - dpr, x + dpr + 1, y + dpr + 1, (dpa << 24) | 0xEF4444);
        }
        ctx.fill(x - 6, y - 6, x + 7, y + 7, 0x66EF4444);
        ctx.fill(x - 1, y - 10, x + 2, y + 10, 0xFFEF4444);
        ctx.fill(x - 10, y - 1, x + 10, y + 2, 0xFFEF4444);
        ctx.fill(x - 4, y - 4, x + 5, y + 5, 0xFFFFFFFF);
        ctx.fill(x - 2, y - 2, x + 3, y + 3, 0xFFDC2626);

        String tag = "[终点] " + label;
        int tw = this.font.width(tag);
        int px = x + 8;
        int py = y - 14;
        NavTheme.drawRoundedCard(ctx, px, py, tw + 10, 14, 0xEEB91C1C, 0xFFFCA5A5);
        ctx.drawString(this.font, tag, px + 5, py + 3, 0xFFFFFFFF);
    }

    private void drawPlayer(GuiGraphics ctx) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) {
            return;
        }
        int x = sx(client.player.getX());
        int y = sy(client.player.getZ());
        if (x < -16 || y < TOP - 10 || x > this.width + 16 || y > this.height + 16) {
            return;
        }
        double yawRad = Math.toRadians(client.player.getYRot());
        double vx = -Math.sin(yawRad);
        double vz = Math.cos(yawRad);
        for (int step = 4; step <= 11; step += 2) {
            int px = x + (int) Math.round(vx * step);
            int py = y + (int) Math.round(vz * step);
            ctx.fill(px - 1, py - 1, px + 2, py + 2, NavTheme.ACCENT_CYAN);
        }
        double playerPulse = (this.animTime * 1.4) % 1.0;
        int ppr = 7 + (int) Math.round(playerPulse * 7.0);
        int ppa = (int) Math.round((1.0 - playerPulse) * 110.0);
        if (ppa > 8) {
            ctx.fill(x - ppr, y - ppr, x + ppr + 1, y + ppr + 1, (ppa << 24) | 0x38BDF8);
        }
        ctx.fill(x - 7, y - 7, x + 8, y + 8, 0x4438BDF8);
        ctx.fill(x - 5, y - 5, x + 6, y + 6, 0xFFFFFFFF);
        ctx.fill(x - 3, y - 3, x + 4, y + 4, 0xFF2563EB);
        ctx.fill(x - 1, y - 1, x + 2, y + 2, NavTheme.ACCENT_CYAN);
    }

    private void drawRouteItineraryCard(GuiGraphics ctx) {
        RoutePlanner.Plan activePlan = this.segmentPlan != null ? this.segmentPlan : this.previewPlan;
        NavigationSession session = NavigationSession.get();
        boolean sessionActive = session.isActive();

        if (activePlan == null && !sessionActive) {
            return;
        }

        int cardX = 10;
        int cardY = TOP + 8;
        int cardW = Math.min(208, Math.max(165, this.width / 3));

        Minecraft client = Minecraft.getInstance();
        double px = (client != null && client.player != null) ? client.player.getX() : 0.0;
        double py = (client != null && client.player != null) ? client.player.getY() : 0.0;
        double pz = (client != null && client.player != null) ? client.player.getZ() : 0.0;

        if (activePlan != null && !activePlan.legs.isEmpty()) {
            int maxLegs = Math.min(activePlan.legs.size(), Math.max(2, (this.height - TOP - 130) / 22));
            int extraFooter = sessionActive ? 30 : 0;
            int cardH = 66 + maxLegs * 22 + (activePlan.legs.size() > maxLegs ? 14 : 0) + extraFooter;
            cardH = Math.min(cardH, this.height - cardY - 28);

            NavTheme.drawRoundedCard(ctx, cardX, cardY, cardW, cardH, NavTheme.BG_CARD, NavTheme.BORDER_BRIGHT);
            ctx.fill(cardX + 2, cardY + 1, cardX + cardW - 2, cardY + 4,
                    sessionActive ? NavTheme.SIGN_GREEN : NavTheme.SIGN_BLUE);

            String statusBadge = sessionActive ? "导航中" : (this.segmentMode ? "多段规划" : "推荐路线");
            int badgeCol = sessionActive ? NavTheme.SIGN_GREEN : NavTheme.SIGN_BLUE;
            int bw = NavTheme.drawPillBadge(ctx, this.font, statusBadge, cardX + 8, cardY + 7, badgeCol);

            String destTitle = activePlan.destinationName != null && !activePlan.destinationName.isEmpty()
                    ? activePlan.destinationName : (sessionActive ? session.destinationName() : "目标点");
            ctx.drawString(this.font,
                    NavTheme.truncate(this.font, destTitle, cardW - bw - 20),
                    cardX + 12 + bw, cardY + 9, NavTheme.TEXT_PRIMARY);

            double remSec = sessionActive ? session.remainingSeconds(px, py, pz) : activePlan.estSeconds;
            double remDist = sessionActive ? session.remainingDistance(px, pz) : activePlan.totalDistance;
            int transfers = Math.max(0, countMetroLegs(activePlan) - 1);
            String kpiLine1 = NavText.duration(remSec) + " | 预计 " + NavTheme.formatEtaClock(remSec) + " 到达";
            String kpiLine2 = "全程 " + NavText.distance(remDist) + " | " + (transfers == 0 ? "直达免换乘" : "换乘 " + transfers + " 次");
            ctx.drawString(this.font, kpiLine1, cardX + 8, cardY + 24, NavTheme.TEXT_GREEN);
            ctx.drawString(this.font, kpiLine2, cardX + 8, cardY + 36, NavTheme.TEXT_SECONDARY);

            ctx.fill(cardX + 8, cardY + 49, cardX + cardW - 8, cardY + 50, NavTheme.DIVIDER);

            int ly = cardY + 54;
            for (int i = 0; i < maxLegs; i++) {
                RoutePlanner.Leg leg = activePlan.legs.get(i);
                int legCol = leg.isMetro() ? NavTheme.opaque(leg.color) : NavTheme.ACCENT_CYAN;
                ctx.fill(cardX + 11, ly + 1, cardX + 14, ly + 19, legCol);
                ctx.fill(cardX + 10, ly + 2, cardX + 15, ly + 7, 0xFFFFFFFF);

                if (leg.isMetro()) {
                    String lName = NavText.lineName(leg.name, leg.express);
                    int pw = NavTheme.drawPillBadge(ctx, this.font, lName, cardX + 19, ly, leg.color);
                    int stops = Math.max(1, leg.points.size() - 1);
                    String s0 = leg.stationNames.isEmpty() ? "起点" : leg.stationNames.get(0);
                    String s1 = leg.stationNames.size() < 2 ? "终点" : leg.stationNames.get(leg.stationNames.size() - 1);
                    String desc = s0 + " -> " + s1;
                    ctx.drawString(this.font,
                            NavTheme.truncate(this.font, desc, cardW - pw - 28),
                            cardX + 23 + pw, ly + 2, NavTheme.TEXT_PRIMARY);
                    ctx.drawString(this.font,
                            "乘 " + stops + " 站 | " + Math.round(leg.distance) + "m",
                            cardX + 20, ly + 12, NavTheme.TEXT_MUTED);
                } else {
                    int pw = NavTheme.drawPillBadge(ctx, this.font, "步行", cardX + 19, ly, 0x0284C7);
                    String wDesc = (leg.name != null && !leg.name.isEmpty() ? leg.name : "步行前往")
                            + " | " + Math.round(leg.distance) + "m";
                    ctx.drawString(this.font,
                            NavTheme.truncate(this.font, wDesc, cardW - pw - 28),
                            cardX + 23 + pw, ly + 2, NavTheme.TEXT_SECONDARY);
                }
                ly += 22;
            }
            if (activePlan.legs.size() > maxLegs) {
                ctx.drawString(this.font,
                        "... 其余 " + (activePlan.legs.size() - maxLegs) + " 段行程",
                        cardX + 18, ly, NavTheme.TEXT_MUTED);
                ly += 14;
            }

            if (sessionActive) {
                NavReadout ro = NavReadout.of(session, px, py, pz);
                if (ro != null && ly + 20 <= cardY + cardH) {
                    ctx.fill(cardX + 8, ly + 1, cardX + cardW - 8, ly + 2, NavTheme.DIVIDER);
                    ctx.drawString(this.font,
                            NavTheme.truncate(this.font, "当前: " + ro.instruction, cardW - 16),
                            cardX + 8, ly + 5, NavTheme.TEXT_AMBER);
                    NavTheme.drawProgressBar(ctx, cardX + 8, ly + 17, cardW - 16, 3, ro.progress, ro.lineColor);
                }
            }
        } else if (sessionActive) {
            NavReadout ro = NavReadout.of(session, px, py, pz);
            if (ro == null) return;
            int cardH = 82;
            NavTheme.drawRoundedCard(ctx, cardX, cardY, cardW, cardH, NavTheme.BG_CARD, NavTheme.BORDER_BRIGHT);
            ctx.fill(cardX + 2, cardY + 1, cardX + cardW - 2, cardY + 4, NavTheme.SIGN_GREEN);

            int bw = NavTheme.drawPillBadge(ctx, this.font, "实时导航", cardX + 8, cardY + 7, NavTheme.SIGN_GREEN);
            ctx.drawString(this.font,
                    NavTheme.truncate(this.font, session.destinationName(), cardW - bw - 20),
                    cardX + 12 + bw, cardY + 9, NavTheme.TEXT_PRIMARY);

            double remSec = session.remainingSeconds(px, py, pz);
            String etaLine = NavText.duration(remSec) + " | " + NavTheme.formatEtaClock(remSec) + " 到达 | 剩 " + ro.distanceLabel;
            ctx.drawString(this.font, NavTheme.truncate(this.font, etaLine, cardW - 16),
                    cardX + 8, cardY + 25, NavTheme.TEXT_GREEN);
            ctx.drawString(this.font, NavTheme.truncate(this.font, ro.instruction, cardW - 16),
                    cardX + 8, cardY + 40, NavTheme.TEXT_PRIMARY);
            if (ro.nextLabel != null && !ro.nextLabel.isEmpty()) {
                ctx.drawString(this.font, NavTheme.truncate(this.font, ro.nextLabel, cardW - 16),
                        cardX + 8, cardY + 53, NavTheme.TEXT_SECONDARY);
            }
            NavTheme.drawProgressBar(ctx, cardX + 8, cardY + 69, cardW - 16, 4, ro.progress, ro.lineColor);
        }
    }

    private int countMetroLegs(RoutePlanner.Plan plan) {
        int c = 0;
        for (RoutePlanner.Leg l : plan.legs) {
            if (l.isMetro()) c++;
        }
        return c;
    }

    private void drawBottomStatusPill(GuiGraphics ctx, int mouseX, int mouseY) {
        double worldMouseX = this.viewCX + (mouseX - mapCX()) / this.zoom;
        double worldMouseZ = this.viewCZ + (mouseY - mapCY()) / this.zoom;
        String coordStr = String.format(Locale.ROOT, "坐标 (%d, %d)", Math.round(worldMouseX), Math.round(worldMouseZ));
        String msg = (this.statusText == null || this.statusText.isEmpty())
                ? "左键点选终点自动规划 | 拖拽平移 | 滚轮缩放"
                : this.statusText;
        String full = msg + " | " + coordStr;
        String trimmed = NavTheme.truncate(this.font, full, Math.max(120, this.width - 170));
        int tw = this.font.width(trimmed);
        int pillW = tw + 14;
        int pillH = 18;
        int x0 = 10;
        int y0 = this.height - pillH - 6;
        NavTheme.drawRoundedCard(ctx, x0, y0, pillW, pillH, NavTheme.BG_GLASS_PILL, NavTheme.BORDER_SUBTLE);
        ctx.drawString(this.font, trimmed, x0 + 7, y0 + 5, NavTheme.TEXT_PRIMARY);
    }

    private void drawHoveredStationCard(GuiGraphics ctx, RailwayIndex.StationNode st, int mouseX, int mouseY) {
        Minecraft client = Minecraft.getInstance();
        double dist = 0.0;
        if (client != null && client.player != null) {
            dist = Math.hypot(st.x - client.player.getX(), st.z - client.player.getZ());
        }
        Set<Long> rIds = this.index.routesAtStation.get(st.id);
        List<RailwayIndex.RouteNode> stationRoutes = new ArrayList<>();
        if (rIds != null) {
            for (Long rid : rIds) {
                RailwayIndex.RouteNode rn = this.index.routes.get(rid);
                if (rn != null) {
                    boolean dup = false;
                    String clean = NavText.lineName(rn.name, rn.express);
                    for (RailwayIndex.RouteNode existing : stationRoutes) {
                        if (NavText.lineName(existing.name, existing.express).equals(clean)) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) stationRoutes.add(rn);
                }
            }
        }

        int cardW = 164;
        int cardH = stationRoutes.isEmpty() ? 42 : 58;
        int cx = mouseX + 12;
        int cy = mouseY - 10;
        if (cx + cardW > this.width - 6) cx = mouseX - cardW - 8;
        if (cy + cardH > this.height - 6) cy = this.height - cardH - 6;
        if (cy < TOP + 4) cy = TOP + 4;

        NavTheme.drawRoundedCard(ctx, cx, cy, cardW, cardH, NavTheme.BG_CARD_HOVER, NavTheme.BORDER_BRIGHT);
        ctx.fill(cx + 2, cy + 1, cx + cardW - 2, cy + 4, NavTheme.opaque(st.color));

        ctx.drawString(this.font, "[车站] " + NavTheme.truncate(this.font, st.name, cardW - 44),
                cx + 7, cy + 7, NavTheme.TEXT_PRIMARY);
        ctx.drawString(this.font,
                "距您 " + NavText.distance(dist) + " | 左键设为终点",
                cx + 7, cy + 19, NavTheme.TEXT_GREEN);

        if (!stationRoutes.isEmpty()) {
            int px = cx + 7;
            int py = cy + 32;
            int maxShow = Math.min(3, stationRoutes.size());
            for (int i = 0; i < maxShow; i++) {
                RailwayIndex.RouteNode rn = stationRoutes.get(i);
                String ln = NavTheme.truncate(this.font, NavText.lineName(rn.name, rn.express), 44);
                int w = NavTheme.drawPillBadge(ctx, this.font, ln, px, py, rn.color);
                px += w + 4;
                if (px > cx + cardW - 24) break;
            }
        }
    }

    private void drawFloatTextureQuad(
            Matrix4f mat,
            BufferBuilder buf,
            ResourceLocation loc,
            double ox,
            double oz,
            double oxEnd,
            double ozEnd
    ) {
        if (oxEnd <= 0.0 || ox >= this.width || ozEnd <= TOP || oz >= this.height) {
            return;
        }
        double x0 = Math.max(0.0, ox);
        double x1 = Math.min(this.width, oxEnd);
        double y0 = Math.max(TOP, oz);
        double y1 = Math.min(this.height, ozEnd);
        if (x1 <= x0 || y1 <= y0) {
            return;
        }
        double w = oxEnd - ox;
        double h = ozEnd - oz;
        if (w <= 0.0 || h <= 0.0) {
            return;
        }
        float u0 = (float) ((x0 - ox) / w);
        float u1 = (float) ((x1 - ox) / w);
        float v0 = (float) ((y0 - oz) / h);
        float v1 = (float) ((y1 - oz) / h);
        float fx0 = (float) x0;
        float fx1 = (float) x1;
        float fy0 = (float) y0;
        float fy1 = (float) y1;

        RenderSystem.setShaderTexture(0, loc);
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
        buf.vertex(mat, fx0, fy1, 0.0F).uv(u0, v1).endVertex();
        buf.vertex(mat, fx1, fy1, 0.0F).uv(u1, v1).endVertex();
        buf.vertex(mat, fx1, fy0, 0.0F).uv(u1, v0).endVertex();
        buf.vertex(mat, fx0, fy0, 0.0F).uv(u0, v0).endVertex();
        BufferUploader.drawWithShader(buf.end());
    }

    private static boolean clipLineAxis(double p, double d, double minVal, double maxVal, double[] t) {
        if (d == 0.0) {
            return p >= minVal && p <= maxVal;
        }
        double t0 = (minVal - p) / d;
        double t1 = (maxVal - p) / d;
        if (d > 0.0) {
            t[0] = Math.max(t[0], t0);
            t[1] = Math.min(t[1], t1);
        } else {
            t[0] = Math.max(t[0], t1);
            t[1] = Math.min(t[1], t0);
        }
        return t[0] <= t[1];
    }

    private static void emitQuad(
            Matrix4f mat,
            BufferBuilder buf,
            float x0,
            float y0,
            float x1,
            float y1,
            float halfW,
            int r,
            int g,
            int b,
            int a
    ) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 1.0e-4f) {
            buf.vertex(mat, x0 - halfW, y0 + halfW, 0.0F).color(r, g, b, a).endVertex();
            buf.vertex(mat, x0 + halfW, y0 + halfW, 0.0F).color(r, g, b, a).endVertex();
            buf.vertex(mat, x0 + halfW, y0 - halfW, 0.0F).color(r, g, b, a).endVertex();
            buf.vertex(mat, x0 - halfW, y0 - halfW, 0.0F).color(r, g, b, a).endVertex();
            return;
        }
        float nx = -dy / len * halfW;
        float ny = dx / len * halfW;
        buf.vertex(mat, x0 + nx, y0 + ny, 0.0F).color(r, g, b, a).endVertex();
        buf.vertex(mat, x1 + nx, y1 + ny, 0.0F).color(r, g, b, a).endVertex();
        buf.vertex(mat, x1 - nx, y1 - ny, 0.0F).color(r, g, b, a).endVertex();
        buf.vertex(mat, x0 - nx, y0 - ny, 0.0F).color(r, g, b, a).endVertex();
    }

    private boolean appendWorldLineQuad(
            Matrix4f mat,
            BufferBuilder buf,
            boolean started,
            double x0,
            double z0,
            double x1,
            double z1,
            int color,
            float size
    ) {
        double sx0 = mapCX() + (x0 - this.viewCX) * this.zoom;
        double sy0 = mapCY() + (z0 - this.viewCZ) * this.zoom;
        double sx1 = mapCX() + (x1 - this.viewCX) * this.zoom;
        double sy1 = mapCY() + (z1 - this.viewCZ) * this.zoom;
        double dx = sx1 - sx0;
        double dy = sy1 - sy0;
        double[] t = new double[]{0.0, 1.0};
        if (!clipLineAxis(sx0, dx, -size, this.width + size, t)
                || !clipLineAxis(sy0, dy, TOP - size, this.height + size, t)) {
            return started;
        }
        if (!started) {
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            started = true;
        }
        int a = (color >>> 24) & 0xFF;
        int r = (color >>> 16) & 0xFF;
        int g = (color >>> 8) & 0xFF;
        int b = color & 0xFF;
        float cx0 = (float) (sx0 + dx * t[0]);
        float cy0 = (float) (sy0 + dy * t[0]);
        float cx1 = (float) (sx0 + dx * t[1]);
        float cy1 = (float) (sy0 + dy * t[1]);
        emitQuad(mat, buf, cx0, cy0, cx1, cy1, Math.max(0.5f, size * 0.5f), r, g, b, a);
        return true;
    }

    private void drawWorldLine(GuiGraphics ctx, double x0, double z0, double x1, double z1, int color, int size) {
        Matrix4f mat = ctx.pose().last().pose();
        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        if (appendWorldLineQuad(mat, buf, false, x0, z0, x1, z1, color, (float) size)) {
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
            BufferUploader.drawWithShader(buf.end());
            RenderSystem.disableBlend();
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (mouseY < TOP) {
            return false;
        }
        if (button == 0) {
            int bx = this.width - 28;
            int byFit = this.height - 98;
            int byPlus = this.height - 76;
            int byMinus = this.height - 54;
            if (mouseX >= bx && mouseX < bx + 20 && mouseY >= byFit && mouseY < byFit + 20) {
                fitOverview();
                return true;
            }
            if (mouseX >= bx && mouseX < bx + 20 && mouseY >= byPlus && mouseY < byPlus + 20) {
                applyZoomAround(1.0, mapCX(), mapCY());
                return true;
            }
            if (mouseX >= bx && mouseX < bx + 20 && mouseY >= byMinus && mouseY < byMinus + 20) {
                applyZoomAround(-1.0, mapCX(), mapCY());
                return true;
            }
            this.pressed = true;
            this.pressX = mouseX;
            this.pressY = mouseY;
            this.velX = 0.0;
            this.velZ = 0.0;
            this.targetCX = this.viewCX;
            this.targetCZ = this.viewCZ;
            this.lastDragNano = System.nanoTime();
            return true;
        }
        if (button == 1) {
            if (this.segmentMode && !this.waypoints.isEmpty()) {
                undoWaypoint();
            } else {
                clearDestination();
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == 0 && this.pressed) {
            this.pressed = false;
            double dragDist = Math.hypot(mouseX - this.pressX, mouseY - this.pressY);
            if (dragDist < 5.0) {
                this.velX = 0.0;
                this.velZ = 0.0;
                if (this.segmentMode) {
                    addWaypoint(this.pressX, this.pressY);
                } else {
                    clickSetDestination(this.pressX, this.pressY);
                }
            } else if (System.nanoTime() - this.lastDragNano > 100_000_000L) {
                this.velX = 0.0;
                this.velZ = 0.0;
            }
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (button == 0 && this.pressed) {
            double dwx = -deltaX / this.zoom;
            double dwz = -deltaY / this.zoom;
            this.targetCX += dwx;
            this.targetCZ += dwz;
            this.follow = false;
            long now = System.nanoTime();
            double dragDt = Math.max(0.004, Math.min(0.08, (now - this.lastDragNano) * 1.0e-9));
            this.lastDragNano = now;
            double maxSpeed = 4000.0 / Math.max(0.03, this.zoom);
            double instVX = Math.max(-maxSpeed, Math.min(maxSpeed, dwx / dragDt));
            double instVZ = Math.max(-maxSpeed, Math.min(maxSpeed, dwz / dragDt));
            this.velX = this.velX * 0.45 + instVX * 0.55;
            this.velZ = this.velZ * 0.45 + instVZ * 0.55;
            clampView();
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    protected void applyScroll(double verticalAmount) {
        if (this.lastMouseY >= TOP && this.lastMouseX >= 0.0 && this.lastMouseX <= this.width) {
            applyZoomAround(verticalAmount, this.lastMouseX, this.lastMouseY);
        } else {
            applyZoomAround(verticalAmount, mapCX(), mapCY());
        }
    }

    private void applyZoomAround(double verticalAmount, double pivotX, double pivotY) {
        double minZoom = computeMinZoom();
        double factor = verticalAmount > 0.0 ? 1.24 : (1.0 / 1.24);
        double oldTargetZoom = this.targetZoom;
        double newTargetZoom = Math.max(minZoom, Math.min(8.0, oldTargetZoom * factor));
        if (Math.abs(newTargetZoom - oldTargetZoom) > 1.0e-6) {
            double dxScreen = pivotX - mapCX();
            double dyScreen = pivotY - mapCY();
            double worldUnderX = this.targetCX + dxScreen / oldTargetZoom;
            double worldUnderZ = this.targetCZ + dyScreen / oldTargetZoom;
            this.targetZoom = newTargetZoom;
            this.targetCX = worldUnderX - dxScreen / newTargetZoom;
            this.targetCZ = worldUnderZ - dyScreen / newTargetZoom;
            clampView();
        }
    }

    private String planChain(RoutePlanner.Plan plan) {
        StringBuilder sb = new StringBuilder();
        for (RoutePlanner.Leg leg : plan.legs) {
            sb.append(" | ").append(leg.name).append(":");
            for (int i = 0; i < leg.stationNames.size(); i++) {
                sb.append(i == 0 ? "" : ">").append(leg.stationNames.get(i));
            }
            if (leg.stationNames.isEmpty() && !leg.points.isEmpty()) {
                double[] end = leg.points.get(leg.points.size() - 1);
                sb.append("到(").append(Math.round(end[0])).append(",").append(Math.round(end[2])).append(")");
            }
        }
        return sb.toString();
    }

    private void clickSetDestination(double mx, double my) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            return;
        }
        double wx = this.viewCX + (mx - mapCX()) / this.zoom;
        double wz = this.viewCZ + (my - mapCY()) / this.zoom;
        RailwayIndex.StationNode nearest = this.index.nearest(wx, client.player.getY(), wz, Math.max(24.0, 12.0 / this.zoom));
        double tx;
        double ty;
        double tz;
        String name;
        if (nearest != null) {
            this.destStationId = nearest.id;
            tx = nearest.x;
            ty = nearest.y;
            tz = nearest.z;
            name = nearest.name;
        } else {
            this.destStationId = null;
            ty = WalkPlanner.surfaceY(client.level, wx, wz, client.player.getY());
            tx = wx;
            tz = wz;
            name = null;
        }
        double dx = tx - client.player.getX();
        double dz = tz - client.player.getZ();
        if (Math.hypot(dx, dz) < 3.0) {
            this.statusText = "目标就在当前位置附近";
            return;
        }
        this.destPos = new double[]{tx, ty, tz};
        this.previewPlan = RoutePlanner.planMixed(
                this.index,
                client.level,
                client.player.getX(),
                client.player.getY(),
                client.player.getZ(),
                tx, ty, tz,
                MetroNavConfig.get()
        );
        if (this.previewPlan != null && !this.previewPlan.legs.isEmpty()) {
            if (name != null && (this.previewPlan.destinationName == null || this.previewPlan.destinationName.isEmpty())) {
                this.previewPlan.destinationName = name;
            }
            NavigationSession.get().startMixed(this.index, this.previewPlan);
            int mins = Math.max(1, (int) Math.ceil(this.previewPlan.estSeconds / 60.0));
            this.statusText = "已开始导航 -> " + (name != null ? name : "目标点")
                    + " | 约 " + mins + " 分钟 | " + Math.round(this.previewPlan.totalDistance) + "m"
                    + (this.previewPlan.decisionNote.isEmpty() ? "" : " | " + this.previewPlan.decisionNote)
                    + planChain(this.previewPlan);
        } else {
            this.statusText = "无法规划路线";
        }
    }

    private void toggleSegmentMode() {
        this.segmentMode = !this.segmentMode;
        if (this.segmentMode) {
            this.statusText = "分段标点：左键依次添加途经点，右键撤销上一点";
        } else if (this.waypoints.isEmpty()) {
            this.statusText = "分段标点已关闭";
        } else {
            this.statusText = "分段标点已关闭（已保留 " + this.waypoints.size() + " 个点，右键可清除）";
        }
    }

    private void addWaypoint(double mx, double my) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            return;
        }
        double wx = this.viewCX + (mx - mapCX()) / this.zoom;
        double wz = this.viewCZ + (my - mapCY()) / this.zoom;
        RailwayIndex.StationNode nearest = this.index.nearest(wx, client.player.getY(), wz, Math.max(24.0, 12.0 / this.zoom));
        double tx;
        double ty;
        double tz;
        String name;
        if (nearest != null) {
            tx = nearest.x;
            ty = nearest.y;
            tz = nearest.z;
            name = nearest.name;
        } else {
            tx = wx;
            tz = wz;
            ty = WalkPlanner.surfaceY(client.level, wx, wz, client.player.getY());
            name = "自定义点";
        }
        double[] prev = this.waypoints.isEmpty()
                ? new double[]{client.player.getX(), client.player.getY(), client.player.getZ()}
                : this.waypoints.get(this.waypoints.size() - 1);
        if (Math.hypot(tx - prev[0], tz - prev[2]) < 3.0) {
            this.statusText = "该点与上一点重合，已忽略";
            return;
        }
        this.waypoints.add(new double[]{tx, ty, tz});
        planSegments();
        this.statusText = "已添加第 " + this.waypoints.size() + " 段 -> " + name
                + (this.segmentPlan != null
                ? " | 总里程 " + Math.round(this.segmentPlan.totalDistance) + "m | 约 "
                  + Math.max(1, (int) Math.ceil(this.segmentPlan.estSeconds / 60.0)) + " 分钟"
                : " | 路径规划中...");
    }

    private void undoWaypoint() {
        if (!this.waypoints.isEmpty()) {
            this.waypoints.remove(this.waypoints.size() - 1);
        }
        if (this.waypoints.isEmpty()) {
            this.segmentPlan = null;
            this.statusText = "已清空所有途经点";
            return;
        }
        planSegments();
        this.statusText = "已撤销，剩 " + this.waypoints.size() + " 段";
    }

    private void planSegments() {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null || this.waypoints.isEmpty()) {
            this.segmentPlan = null;
            return;
        }
        RoutePlanner.Plan combined = new RoutePlanner.Plan();
        double sx = client.player.getX();
        double sy = client.player.getY();
        double sz = client.player.getZ();
        for (double[] wp : this.waypoints) {
            RoutePlanner.Plan sub = RoutePlanner.planMixed(
                    this.index, client.level, sx, sy, sz, wp[0], wp[1], wp[2], MetroNavConfig.get());
            if (sub != null && !sub.legs.isEmpty()) {
                combined.legs.addAll(sub.legs);
                combined.totalDistance += sub.totalDistance;
                combined.estSeconds += sub.estSeconds;
                sx = wp[0];
                sy = wp[1];
                sz = wp[2];
            }
        }
        this.segmentPlan = combined.legs.isEmpty() ? null : combined;
        if (this.segmentPlan != null) {
            this.segmentPlan.unreachable = false;
            int n = this.waypoints.size();
            this.segmentPlan.destinationName = "第 " + n + " 段终点";
            NavigationSession.get().startMixed(this.index, this.segmentPlan);
        }
    }

    private void drawSegmentPlan(GuiGraphics ctx) {
        if (this.segmentPlan == null) return;
        drawPlanObject(ctx, this.segmentPlan);
    }

    private void drawWaypoints(GuiGraphics ctx) {
        if (this.waypoints.isEmpty()) return;
        Minecraft client = Minecraft.getInstance();
        double px = (client != null && client.player != null) ? client.player.getX() : 0.0;
        double pz = (client != null && client.player != null) ? client.player.getZ() : 0.0;
        double lastX = px;
        double lastZ = pz;
        for (int i = 0; i < this.waypoints.size(); i++) {
            double[] wp = this.waypoints.get(i);
            drawDashedLine(ctx, lastX, lastZ, wp[0], wp[2], 0xFFFFC107);
            lastX = wp[0];
            lastZ = wp[2];
            int sx = sx(wp[0]);
            int sy = sy(wp[2]);
            if (sx >= -20 && sy >= TOP - 6 && sx <= this.width + 20 && sy <= this.height + 20) {
                ctx.fill(sx - 5, sy - 5, sx + 6, sy + 6, 0xEE0F172A);
                ctx.fill(sx - 4, sy - 4, sx + 5, sy + 5, 0xFFFFC107);
                String num = String.valueOf(i + 1);
                ctx.drawString(this.font, num,
                        sx - this.font.width(num) / 2, sy - 3, 0xFF0F172A);
            }
        }
    }

    private void drawDashedLine(GuiGraphics ctx, double x0, double z0, double x1, double z1, int color) {
        double sx0 = mapCX() + (x0 - this.viewCX) * this.zoom;
        double sy0 = mapCY() + (z0 - this.viewCZ) * this.zoom;
        double sx1 = mapCX() + (x1 - this.viewCX) * this.zoom;
        double sy1 = mapCY() + (z1 - this.viewCZ) * this.zoom;
        double dx = sx1 - sx0;
        double dy = sy1 - sy0;
        double[] t = new double[]{0.0, 1.0};
        if (!clipLineAxis(sx0, dx, -4.0, this.width + 4.0, t)
                || !clipLineAxis(sy0, dy, TOP - 4.0, this.height + 4.0, t)) {
            return;
        }
        double totalLen = Math.hypot(dx, dy);
        if (totalLen < 1.0) {
            return;
        }
        double startDist = t[0] * totalLen;
        double endDist = t[1] * totalLen;
        double ux = dx / totalLen;
        double uy = dy / totalLen;
        double period = 7.0;
        double dashLen = 4.0;
        double flow = (this.animTime * 18.0) % period;
        double d = Math.floor((startDist - flow) / period) * period + flow;

        Matrix4f mat = ctx.pose().last().pose();
        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        int a = (color >>> 24) & 0xFF;
        int r = (color >>> 16) & 0xFF;
        int g = (color >>> 8) & 0xFF;
        int b = color & 0xFF;
        boolean started = false;
        while (d < endDist) {
            double s0 = Math.max(startDist, d);
            double s1 = Math.min(endDist, d + dashLen);
            if (s1 > s0) {
                if (!started) {
                    buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
                    started = true;
                }
                emitQuad(mat, buf,
                        (float) (sx0 + ux * s0), (float) (sy0 + uy * s0),
                        (float) (sx0 + ux * s1), (float) (sy0 + uy * s1),
                        1.0f, r, g, b, a);
            }
            d += period;
        }
        if (started) {
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
            BufferUploader.drawWithShader(buf.end());
            RenderSystem.disableBlend();
        }
    }
}
