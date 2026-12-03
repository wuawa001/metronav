package com.metronav.gui;

import com.metronav.MetroNavConfig;
import com.metronav.MtrBridge;
import com.metronav.nav.NavReadout;
import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.metronav.nav.RailwayIndex;
import com.metronav.nav.RoutePlanner;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Glassmorphic MetroNav Station Directory, Route Planner & Settings Screen (v21).
 * Replaces vanilla gray widgets with unified Apple Maps / Amap frosted-glass panels,
 * interactive station rows with line color badges, and Dark/Light theme toggle.
 */
public class NavScreen extends Screen {
    private static final int PAGE_SIZE = 9;
    private RailwayIndex index = new RailwayIndex();
    private String query = "";
    private String statusText = "正在读取 MTR 数据...";
    private String searchNote = "";
    private EditBox searchBox;
    private int page = 0;
    private RailwayIndex.StationNode selected = null;
    private RoutePlanner.Plan plan = null;
    private int refreshTimer = 0;
    private int lastRouteCount = -1;

    private List<RailwayIndex.StationNode> visiblePageStations = new ArrayList<>();

    public NavScreen() {
        super(Component.literal("MetroNav 地铁导航"));
        rebuildIndex();
    }

    private void rebuildIndex() {
        org.mtr.core.data.ClientData data = MtrBridge.getClientData();
        if (data == null) {
            this.statusText = "未检测到 MTR 模组数据";
            return;
        }
        this.index = RailwayIndex.build(data);
        if (data.stations.isEmpty()) {
            this.statusText = "MTR 数据尚未同步（请先进入安装了 MTR 的世界）";
        } else {
            this.statusText = "车站 " + this.index.stations.size()
                    + " · 线路 " + this.index.routes.size()
                    + " · 站台 " + data.platforms.size();
            if (this.index.routes.isEmpty()) {
                this.statusText = this.statusText + "（同步线路中...）";
            }
        }
        this.lastRouteCount = this.index.routes.size();
    }

    @Override
    public void tick() {
        if (++this.refreshTimer % 40 == 0 && MtrBridge.available()) {
            RailwayIndex built = RailwayIndex.build(MtrBridge.getClientData());
            if (built.routes.size() != this.lastRouteCount || built.stations.size() != this.index.stations.size()) {
                rebuildIndex();
                refreshVisibleStations();
            }
            if (this.index.routes.isEmpty()) {
                MtrBridge.requestFullData();
            }
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private int totalW() {
        return Math.min(this.width - 20, 476);
    }

    private int leftColX() {
        return (this.width - totalW()) / 2;
    }

    private int leftColW() {
        return Math.max(162, (int) Math.round(totalW() * 0.43));
    }

    private int rightColX() {
        return leftColX() + leftColW() + 10;
    }

    private int rightColW() {
        return totalW() - leftColW() - 10;
    }

    private int contentTop() { return 38; }
    private int contentBottom() { return this.height - 34; }
    private int listStartY() { return contentTop() + 56; }
    private int rowHeight() { return 23; }

    private int dynamicPageSize() {
        int availH = Math.max(69, (contentBottom() - 28) - listStartY());
        return Math.max(3, Math.min(PAGE_SIZE, availH / rowHeight()));
    }

    @Override
    protected void init() {
        MtrBridge.requestFullData();
        int lx = leftColX();
        int lw = leftColW();

        this.searchBox = new EditBox(this.font, lx + 26, contentTop() + 33, lw - 38, 12, Component.literal(""));
        this.searchBox.setBordered(false);
        this.searchBox.setMaxLength(40);
        this.searchBox.setHint(Component.literal("搜索车站名称..."));
        this.searchBox.setValue(this.query);
        this.searchBox.setTextColor(NavTheme.textPrimary());
        this.searchBox.setResponder(q -> {
            this.query = q;
            this.page = 0;
            refreshVisibleStations();
        });
        this.addWidget(this.searchBox);
        refreshVisibleStations();
    }

    private List<RailwayIndex.StationNode> listSource() {
        String q = this.query == null ? "" : this.query.trim().toLowerCase(Locale.ROOT);
        List<RailwayIndex.StationNode> out = new ArrayList<>();
        for (RailwayIndex.StationNode st : this.index.stations.values()) {
            if (q.isEmpty() || st.name.toLowerCase(Locale.ROOT).contains(q)) {
                out.add(st);
            }
        }
        Minecraft client = Minecraft.getInstance();
        if (client != null && client.player != null) {
            double px = client.player.getX();
            double pz = client.player.getZ();
            out.sort(Comparator.comparingDouble(s -> Math.hypot(s.x - px, s.z - pz)));
        } else {
            out.sort(Comparator.comparing(s -> s.name));
        }
        return out;
    }

    private void refreshVisibleStations() {
        List<RailwayIndex.StationNode> all = listSource();
        int pSize = dynamicPageSize();
        int maxPage = Math.max(0, (all.size() - 1) / pSize);
        if (this.page > maxPage) this.page = maxPage;
        if (this.page < 0) this.page = 0;
        int from = this.page * pSize;
        int to = Math.min(all.size(), from + pSize);
        this.visiblePageStations = from < to ? new ArrayList<>(all.subList(from, to)) : new ArrayList<>();
    }

    private void selectStation(RailwayIndex.StationNode st) {
        this.selected = st;
        this.searchNote = "";
        this.plan = null;
        if (st == null) return;
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) return;
        double dx = st.x - client.player.getX();
        double dz = st.z - client.player.getZ();
        if (Math.hypot(dx, dz) < 4.0) {
            this.searchNote = "你已在 " + st.name + " 附近";
            return;
        }
        this.plan = RoutePlanner.planMixed(
                this.index, client.level,
                client.player.getX(), client.player.getY(), client.player.getZ(),
                st.x, st.y, st.z, MetroNavConfig.get()
        );
        if (this.plan != null && this.plan.unreachable) {
            this.searchNote = "未找到可达路线";
        }
    }

    private void startNavigation() {
        if (this.plan == null || this.plan.unreachable) {
            this.searchNote = "未找到路线";
            return;
        }
        if (this.selected != null && (this.plan.destinationName == null || this.plan.destinationName.isEmpty())) {
            this.plan.destinationName = this.selected.name;
        }
        NavigationSession.get().startMixed(this.index, this.plan);
    }

    private static String onOff(boolean b) {
        return b ? "开" : "关";
    }

    // Button geometry helpers
    private int[] rectMapBtn() { return new int[]{rightColX() + rightColW() - 68, 9, 68, 22}; }
    private int[] rectThemeBtn() { return new int[]{rightColX() + rightColW() - 122, 9, 50, 22}; }
    private int[] rectModeBtn() { return new int[]{rightColX() + rightColW() - 186, 9, 60, 22}; }
    private int[] rectPrevBtn() { return new int[]{leftColX() + 8, contentBottom() - 23, 46, 17}; }
    private int[] rectNextBtn() { return new int[]{leftColX() + leftColW() - 54, contentBottom() - 23, 46, 17}; }
    private int[] rectStartBtn() {
        int rx = rightColX() + 8;
        int rw = rightColW() - 16;
        int w = (rw - 8) / 3;
        return new int[]{rx, contentBottom() - 23, w, 17};
    }
    private int[] rectStopBtn() {
        int[] s = rectStartBtn();
        return new int[]{s[0] + s[2] + 4, s[1], s[2], 17};
    }
    private int[] rectRefreshBtn() {
        int[] st = rectStopBtn();
        int rightEdge = rightColX() + rightColW() - 8;
        return new int[]{st[0] + st[2] + 4, st[1], rightEdge - (st[0] + st[2] + 4), 17};
    }
    private int[] rectToggleBtn(int idx) {
        int botY = this.height - 26;
        int tw = Math.min(62, Math.max(48, (totalW() - 112) / 4));
        int gap = 4;
        int rightEdge = rightColX() + rightColW();
        int x0 = rightEdge - (tw * 4 + gap * 3) + idx * (tw + gap);
        return new int[]{x0, botY, tw, 18};
    }

    private static boolean hit(int[] r, double mx, double my) {
        return r != null && mx >= r[0] && mx < r[0] + r[2] && my >= r[1] && my < r[1] + r[3];
    }

    @Override
    public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        super.render(ctx, mouseX, mouseY, delta);
        // Frosted screen backdrop gradient
        ctx.fillGradient(0, 0, this.width, this.height, NavTheme.screenBackdropTop(), NavTheme.screenBackdropBottom());

        int lx = leftColX();
        int lw = leftColW();
        int rx = rightColX();
        int rw = rightColW();
        int top = contentTop();
        int bot = contentBottom();
        int panelH = bot - top;

        // 1. Top Floating App Header Bar
        int headerW = (rightColX() + rightColW() - 192) - lx;
        NavTheme.drawGlassPanel(ctx, lx, 9, Math.max(120, headerW), 22, NavTheme.borderSubtle(), 0);
        NavTheme.drawPillBadge(ctx, this.font, "MetroNav", lx + 5, 14, NavTheme.SIGN_BLUE);
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font,
                MetroNavConfig.get().driveMode ? "车道级驾车导航" : "地铁与步行出行规划", Math.max(40, headerW - 66)),
                lx + 62, 16, NavTheme.textPrimary());
        int stW = this.font.width(this.statusText);
        if (lx + 158 + stW < lx + headerW - 6) {
            NavTheme.drawText(ctx, this.font, this.statusText, lx + headerW - 8 - stW, 16, NavTheme.textSecondary());
        }

        // Drive/Transit mode button, Theme toggle button & Return to Map button
        int[] rMode = rectModeBtn();
        boolean driveMode = MetroNavConfig.get().driveMode;
        NavTheme.drawGlassButton(ctx, this.font, rMode[0], rMode[1], rMode[2], rMode[3],
                driveMode ? "车道模式" : "地铁步行", hit(rMode, mouseX, mouseY), driveMode, NavTheme.SIGN_GREEN);

        int[] rTheme = rectThemeBtn();
        boolean hovTheme = hit(rTheme, mouseX, mouseY);
        NavTheme.drawGlassButton(ctx, this.font, rTheme[0], rTheme[1], rTheme[2], rTheme[3],
                NavTheme.isLight() ? "浅色" : "夜间", hovTheme, false, 0);

        int[] rMap = rectMapBtn();
        boolean hovMap = hit(rMap, mouseX, mouseY);
        NavTheme.drawGlassButton(ctx, this.font, rMap[0], rMap[1], rMap[2], rMap[3],
                "返回地图", hovMap, true, NavTheme.SIGN_BLUE);

        // 2. Left Column Glass Panel (Origin + Search + Station List + Pagination)
        NavTheme.drawGlassPanel(ctx, lx, top, lw, panelH, NavTheme.borderSubtle(), NavTheme.SIGN_BLUE);

        // Origin badge inside left card
        Minecraft client = Minecraft.getInstance();
        String originText = "当前起点: ";
        if (client.player != null) {
            RailwayIndex.StationNode near = this.index.nearest(
                    client.player.getX(), client.player.getY(), client.player.getZ(), 300.0);
            originText += (near == null ? "当前位置（步行接驳）" : near.name);
        } else {
            originText += "未知";
        }
        NavTheme.drawRoundedCard(ctx, lx + 8, top + 8, lw - 16, 16, NavTheme.bgCardInner(), 0);
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, originText, lw - 26),
                lx + 13, top + 12, NavTheme.textGreen());

        // Frosted Search Box container
        boolean sFocus = this.searchBox != null && this.searchBox.isFocused();
        NavTheme.drawRoundedCard(ctx, lx + 8, top + 28, lw - 16, 20, NavTheme.bgInput(),
                sFocus ? NavTheme.borderBright() : NavTheme.borderSubtle());
        NavTheme.drawIconMagnifier(ctx, lx + 17, top + 38, sFocus ? NavTheme.textAccent() : NavTheme.textMuted());
        if (this.searchBox != null) {
            this.searchBox.setTextColor(NavTheme.textPrimary());
            this.searchBox.render(ctx, mouseX, mouseY, delta);
        }

        // Custom Interactive Station List Rows
        int ly = listStartY();
        int rh = rowHeight();
        double px = (client != null && client.player != null) ? client.player.getX() : 0.0;
        double pz = (client != null && client.player != null) ? client.player.getZ() : 0.0;

        if (this.visiblePageStations.isEmpty()) {
            NavTheme.drawCenteredText(ctx, this.font, "未找到匹配车站", lx + lw / 2, ly + 22, NavTheme.textMuted());
        } else {
            for (int i = 0; i < this.visiblePageStations.size(); i++) {
                RailwayIndex.StationNode st = this.visiblePageStations.get(i);
                int ry = ly + i * rh;
                boolean isSel = this.selected != null && this.selected.id == st.id;
                boolean hov = mouseX >= lx + 8 && mouseX < lx + lw - 8 && mouseY >= ry && mouseY < ry + rh - 2;

                int rowBg = isSel ? NavTheme.withAlpha(NavTheme.SIGN_BLUE, NavTheme.isLight() ? 45 : 70)
                        : (hov ? NavTheme.bgCardHover() : NavTheme.bgCardInner());
                int rowBorder = isSel ? NavTheme.borderBright() : (hov ? NavTheme.borderSubtle() : 0);
                NavTheme.drawRoundedCard(ctx, lx + 8, ry, lw - 16, rh - 3, rowBg, rowBorder);

                // Station colored dot
                ctx.fill(lx + 14, ry + 7, lx + 20, ry + 13, NavTheme.opaque(st.color));

                // Right-aligned distance + line dots
                String distStr = client != null && client.player != null
                        ? NavText.distance(Math.hypot(st.x - px, st.z - pz))
                        : "";
                int dw = this.font.width(distStr);
                String nameStr = NavTheme.truncate(this.font, st.name, lw - dw - 44);
                NavTheme.drawText(ctx, this.font, nameStr, lx + 25, ry + 6,
                        isSel ? NavTheme.textAccent() : NavTheme.textPrimary());
                if (!distStr.isEmpty()) {
                    NavTheme.drawText(ctx, this.font, distStr, lx + lw - 14 - dw, ry + 6, NavTheme.textMuted());
                }
            }
        }

        // Pagination footer
        int pSize = dynamicPageSize();
        int totalStations = listSource().size();
        int maxPage = Math.max(1, (totalStations + pSize - 1) / pSize);
        int[] rPrev = rectPrevBtn();
        int[] rNext = rectNextBtn();
        NavTheme.drawGlassButton(ctx, this.font, rPrev[0], rPrev[1], rPrev[2], rPrev[3],
                "上一页", hit(rPrev, mouseX, mouseY) && this.page > 0, false, 0);
        NavTheme.drawGlassButton(ctx, this.font, rNext[0], rNext[1], rNext[2], rNext[3],
                "下一页", hit(rNext, mouseX, mouseY) && (this.page + 1 < maxPage), false, 0);
        NavTheme.drawCenteredText(ctx, this.font, (this.page + 1) + " / " + maxPage,
                lx + lw / 2, contentBottom() - 18, NavTheme.textSecondary());

        // 3. Right Column Glass Panel (Route Plan / Active Guidance)
        NavigationSession session = NavigationSession.get();
        int rightAccent = session.isActive() ? NavTheme.SIGN_GREEN : NavTheme.SIGN_BLUE;
        NavTheme.drawGlassPanel(ctx, rx, top, rw, panelH, NavTheme.borderBright(), rightAccent);

        String destHeader = this.selected == null
                ? "请在左侧选择目的车站"
                : "目的地 · " + this.selected.name;
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, destHeader, rw - 18),
                rx + 10, top + 10, NavTheme.textPrimary());

        if (!this.searchNote.isEmpty()) {
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, "提示: " + this.searchNote, rw - 18),
                    rx + 10, top + 22, NavTheme.textAmber());
        }

        if (this.selected != null && this.plan != null) {
            renderPlan(ctx, rx + 10, top + 26);
        } else if (session.isActive()) {
            renderProgress(ctx, rx + 10, top + 28);
        } else {
            int ey = top + 36;
            NavTheme.drawRoundedCard(ctx, rx + 10, ey, rw - 20, 70, NavTheme.bgCardInner(), NavTheme.borderSubtle());
            NavTheme.drawText(ctx, this.font, "出行路线规划指南", rx + 18, ey + 9, NavTheme.textGreen());
            NavTheme.drawText(ctx, this.font, "1. 在左侧搜索框或车站列表中点选目的地", rx + 18, ey + 24, NavTheme.textPrimary());
            NavTheme.drawText(ctx, this.font, "2. 自动计算最优步行接驳与地铁换乘方案", rx + 18, ey + 38, NavTheme.textSecondary());
            NavTheme.drawText(ctx, this.font, "3. 或点击「返回地图」在地图内直接搜站/筛选线路", rx + 18, ey + 52, NavTheme.textMuted());
        }

        // Action buttons at bottom of Right Card
        int[] rStart = rectStartBtn();
        int[] rStop = rectStopBtn();
        int[] rRef = rectRefreshBtn();
        boolean canStart = this.selected != null && this.plan != null && !this.plan.unreachable;
        boolean canStop = session.isActive();

        NavTheme.drawGlassButton(ctx, this.font, rStart[0], rStart[1], rStart[2], rStart[3],
                "开始导航", hit(rStart, mouseX, mouseY) && canStart, canStart, NavTheme.SIGN_GREEN);
        NavTheme.drawGlassButton(ctx, this.font, rStop[0], rStop[1], rStop[2], rStop[3],
                "停止导航", hit(rStop, mouseX, mouseY) && canStop, canStop, NavTheme.SIGN_RED);
        NavTheme.drawGlassButton(ctx, this.font, rRef[0], rRef[1], rRef[2], rRef[3],
                "刷新数据", hit(rRef, mouseX, mouseY), false, 0);

        // 4. Bottom Settings Strip
        NavTheme.drawText(ctx, this.font, "按 N 随时打开交互地图", lx, this.height - 20, NavTheme.textSecondary());

        MetroNavConfig cfg = MetroNavConfig.get();
        int[] rt0 = rectToggleBtn(0);
        int[] rt1 = rectToggleBtn(1);
        int[] rt2 = rectToggleBtn(2);
        int[] rt3 = rectToggleBtn(3);
        NavTheme.drawGlassButton(ctx, this.font, rt0[0], rt0[1], rt0[2], rt0[3],
                "避障: " + onOff(cfg.autoRoad), hit(rt0, mouseX, mouseY), cfg.autoRoad, NavTheme.SIGN_GREEN);
        NavTheme.drawGlassButton(ctx, this.font, rt1[0], rt1[1], rt1[2], rt1[3],
                "HUD: " + onOff(cfg.hudEnabled), hit(rt1, mouseX, mouseY), cfg.hudEnabled, NavTheme.SIGN_BLUE);
        NavTheme.drawGlassButton(ctx, this.font, rt2[0], rt2[1], rt2[2], rt2[3],
                "路径线: " + onOff(cfg.pathLineEnabled), hit(rt2, mouseX, mouseY), cfg.pathLineEnabled, NavTheme.SIGN_BLUE);
        NavTheme.drawGlassButton(ctx, this.font, rt3[0], rt3[1], rt3[2], rt3[3],
                "光柱: " + onOff(cfg.beaconEnabled), hit(rt3, mouseX, mouseY), cfg.beaconEnabled, NavTheme.SIGN_BLUE);
    }

    private void renderPlan(GuiGraphics ctx, int x, int y) {
        if (this.selected == null || this.plan == null) return;
        int rw = rightColW() - 20;
        if (this.plan.unreachable) {
            NavTheme.drawText(ctx, this.font, "未找到可换乘路线", x, y + 6, NavTheme.textDanger());
            return;
        }

        int transfers = Math.max(0, metroLegCount(this.plan) - 1);
        String etaClock = NavTheme.formatEtaClock(this.plan.estSeconds);
        NavTheme.drawRoundedCard(ctx, x, y, rw, 30, NavTheme.bgCardInner(), NavTheme.borderSubtle());
        String sum1 = "预计耗时: 约 " + NavText.duration(this.plan.estSeconds) + "  ·  " + etaClock + " 到达";
        String sum2 = "全程距离: " + NavText.distance(this.plan.totalDistance)
                + "  ·  " + (transfers == 0 ? "直达免换乘" : "换乘 " + transfers + " 次");
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, sum1, rw - 12), x + 7, y + 5, NavTheme.textGreen());
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, sum2, rw - 12), x + 7, y + 17, NavTheme.textPrimary());

        int curY = y + 36;
        int maxBottom = contentBottom() - 32;
        int maxLegs = Math.min(this.plan.legs.size(), Math.max(2, (maxBottom - curY - 14) / 20));

        for (int i = 0; i < maxLegs; i++) {
            RoutePlanner.Leg leg = this.plan.legs.get(i);
            int legCol = leg.isMetro() ? (0xFF000000 | leg.color) : NavTheme.ACCENT_CYAN;

            ctx.fill(x + 4, curY + 1, x + 7, curY + 17, legCol);
            ctx.fill(x + 3, curY + 2, x + 8, curY + 7, 0xFFFFFFFF);

            if (leg.isMetro()) {
                int stops = Math.max(1, leg.points.size() - 1);
                String s0 = leg.stationNames.isEmpty() ? "?" : leg.stationNames.get(0);
                String s1 = leg.stationNames.size() < 2 ? "?" : leg.stationNames.get(leg.stationNames.size() - 1);
                String lName = NavText.lineName(leg.name, leg.express);
                int pw = NavTheme.drawPillBadge(ctx, this.font, lName, x + 12, curY, leg.color);
                String routeStr = s0 + " -> " + s1 + " · " + stops + "站 · " + Math.round(leg.distance) + "m";
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, routeStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.textPrimary());
            } else if (leg.isDrive()) {
                int pw = NavTheme.drawPillBadge(ctx, this.font, "车道", x + 12, curY, 0x10B981);
                String driveStr = leg.name + " · " + Math.round(leg.distance) + "m";
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, driveStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.textPrimary());
            } else {
                int pw = NavTheme.drawPillBadge(ctx, this.font, "步行", x + 12, curY, 0x0284C7);
                String walkStr = leg.name + " · " + Math.round(leg.distance) + "m";
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, walkStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.textSecondary());
            }
            curY += 20;
        }

        if (this.plan.legs.size() > maxLegs && curY + 10 <= maxBottom) {
            NavTheme.drawText(ctx, this.font,
                    "... 共 " + this.plan.legs.size() + " 段行程",
                    x + 12, curY, NavTheme.textMuted());
            curY += 12;
        }
        if (!this.plan.decisionNote.isEmpty() && curY + 10 <= maxBottom) {
            NavTheme.drawText(ctx, this.font,
                    NavTheme.truncate(this.font, "说明: " + this.plan.decisionNote, rw),
                    x, curY, NavTheme.textSecondary());
        }
    }

    private int metroLegCount(RoutePlanner.Plan plan) {
        int count = 0;
        for (RoutePlanner.Leg leg : plan.legs) {
            if (leg.isMetro()) count++;
        }
        return count;
    }

    private void renderProgress(GuiGraphics ctx, int x, int y) {
        NavigationSession session = NavigationSession.get();
        Minecraft client = Minecraft.getInstance();
        int rw = rightColW() - 20;

        if (session.isArrived()) {
            NavTheme.drawRoundedCard(ctx, x, y, rw, 34, NavTheme.bgCardInner(), NavTheme.SIGN_GREEN);
            NavTheme.drawText(ctx, this.font, "已到达目的地: " + session.destinationName(),
                    x + 8, y + 12, NavTheme.textGreen());
            return;
        }

        NavigationSession.Waypoint target = session.currentTarget();
        if (target == null || client.player == null) return;

        double px = client.player.getX();
        double py = client.player.getY();
        double pz = client.player.getZ();
        NavReadout ro = NavReadout.of(session, px, py, pz);

        NavTheme.drawRoundedCard(ctx, x, y, rw, 74, NavTheme.bgCardInner(), NavTheme.borderBright());
        int pw = NavTheme.drawPillBadge(ctx, this.font, "导航中", x + 8, y + 8, NavTheme.SIGN_GREEN);
        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, session.destinationName(), rw - pw - 20),
                x + 12 + pw, y + 10, NavTheme.textPrimary());

        String action = (target.action == null || target.action.isEmpty())
                ? "前往 " + target.title : target.action;
        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, "当前: " + action, rw - 16),
                x + 8, y + 26, NavTheme.textPrimary());

        long remM = Math.round(session.remainingDistance(px, pz));
        double remSec = session.remainingSeconds(px, py, pz);
        long remMin = Math.max(1L, Math.round(remSec / 60.0));
        String etaStr = "剩余约 " + remM + " 米 · 约 " + remMin + " 分钟 (" + NavTheme.formatEtaClock(remSec) + " 到达)";
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, etaStr, rw - 16),
                x + 8, y + 40, NavTheme.textGreen());

        double prog = ro != null ? ro.progress : 0.0;
        NavTheme.drawProgressBar(ctx, x + 8, y + 57, rw - 16, 4, prog, target.lineColor);
    }

    // -------------------------------------------------------------------------
    // Input Handling
    // -------------------------------------------------------------------------

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (this.searchBox != null && this.searchBox.isFocused()) {
            if (keyCode == 256) {
                this.searchBox.setFocused(false);
                this.setFocused(null);
                return true;
            }
            if ((keyCode == 257 || keyCode == 335) && !this.visiblePageStations.isEmpty()) {
                selectStation(this.visiblePageStations.get(0));
                return true;
            }
            this.searchBox.keyPressed(keyCode, scanCode, modifiers);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (this.searchBox != null && this.searchBox.isFocused()) {
            return this.searchBox.charTyped(codePoint, modifiers);
        }
        return super.charTyped(codePoint, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != 0) {
            return super.mouseClicked(mouseX, mouseY, button);
        }
        int lx = leftColX();
        int lw = leftColW();
        int top = contentTop();

        // Search box focus
        if (mouseX >= lx + 8 && mouseX < lx + lw - 8 && mouseY >= top + 28 && mouseY < top + 48) {
            if (this.searchBox != null) {
                this.setFocused(this.searchBox);
                this.searchBox.setFocused(true);
                this.searchBox.mouseClicked(mouseX, mouseY, button);
            }
            return true;
        } else if (this.searchBox != null) {
            this.searchBox.setFocused(false);
            this.setFocused(null);
        }

        // Top buttons
        if (hit(rectMapBtn(), mouseX, mouseY)) {
            Minecraft.getInstance().setScreen(new MapScreenImpl());
            return true;
        }
        if (hit(rectThemeBtn(), mouseX, mouseY)) {
            NavTheme.toggleTheme();
            return true;
        }
        if (hit(rectModeBtn(), mouseX, mouseY)) {
            MetroNavConfig cfg = MetroNavConfig.get();
            cfg.driveMode = !cfg.driveMode;
            MetroNavConfig.save();
            if (this.selected != null) {
                selectStation(this.selected);
            }
            return true;
        }

        // Station rows
        int ly = listStartY();
        int rh = rowHeight();
        if (mouseX >= lx + 8 && mouseX < lx + lw - 8 && mouseY >= ly && mouseY < ly + this.visiblePageStations.size() * rh) {
            int row = (int) ((mouseY - ly) / rh);
            if (row >= 0 && row < this.visiblePageStations.size()) {
                selectStation(this.visiblePageStations.get(row));
                return true;
            }
        }

        // Pagination
        if (hit(rectPrevBtn(), mouseX, mouseY)) {
            this.page = Math.max(0, this.page - 1);
            refreshVisibleStations();
            return true;
        }
        if (hit(rectNextBtn(), mouseX, mouseY)) {
            this.page++;
            refreshVisibleStations();
            return true;
        }

        // Right column actions
        if (hit(rectStartBtn(), mouseX, mouseY)) {
            if (this.selected != null && this.plan != null && !this.plan.unreachable) {
                startNavigation();
            }
            return true;
        }
        if (hit(rectStopBtn(), mouseX, mouseY)) {
            if (NavigationSession.get().isActive()) {
                NavigationSession.get().stop();
            }
            return true;
        }
        if (hit(rectRefreshBtn(), mouseX, mouseY)) {
            rebuildIndex();
            refreshVisibleStations();
            return true;
        }

        // Bottom toggles
        MetroNavConfig cfg = MetroNavConfig.get();
        if (hit(rectToggleBtn(0), mouseX, mouseY)) {
            cfg.autoRoad = !cfg.autoRoad;
            MetroNavConfig.save();
            if (this.selected != null) {
                selectStation(this.selected);
            }
            return true;
        }
        if (hit(rectToggleBtn(1), mouseX, mouseY)) {
            cfg.hudEnabled = !cfg.hudEnabled;
            MetroNavConfig.save();
            return true;
        }
        if (hit(rectToggleBtn(2), mouseX, mouseY)) {
            cfg.pathLineEnabled = !cfg.pathLineEnabled;
            MetroNavConfig.save();
            return true;
        }
        if (hit(rectToggleBtn(3), mouseX, mouseY)) {
            cfg.beaconEnabled = !cfg.beaconEnabled;
            MetroNavConfig.save();
            return true;
        }

        return super.mouseClicked(mouseX, mouseY, button);
    }
}
