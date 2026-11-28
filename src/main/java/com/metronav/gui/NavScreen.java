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
import java.util.List;
import java.util.Set;
import net.minecraft.world.entity.Entity;
import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;

public class NavScreen extends Screen {
    private static final int PAGE_SIZE = 8;
    private RailwayIndex index = new RailwayIndex();
    private String query = "";
    private String statusText = "正在读取 MTR 数据...";
    private String searchNote = "";
    private EditBox searchBox;
    private final List<Button> listButtons = new ArrayList<>();
    private int page = 0;
    private RailwayIndex.StationNode selected = null;
    private RoutePlanner.Plan plan = null;
    private Button startBtn;
    private Button stopBtn;
    private int refreshTimer = 0;
    private int lastRouteCount = -1;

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
                    + " | 线路 " + this.index.routes.size()
                    + " | 站台 " + data.platforms.size();
            if (this.index.routes.isEmpty()) {
                this.statusText = this.statusText + "（正在向服务器请求线路数据...）";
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
                refreshList();
            }
            if (this.index.routes.isEmpty()) {
                MtrBridge.requestFullData();
            }
        }
    }

    private int leftColX() {
        int totalW = Math.min(this.width - 16, 440);
        return (this.width - totalW) / 2;
    }

    private int leftColW() {
        int totalW = Math.min(this.width - 16, 440);
        return Math.max(150, (int) Math.round(totalW * 0.43));
    }

    private int rightColX() {
        return leftColX() + leftColW() + 8;
    }

    private int rightColW() {
        int totalW = Math.min(this.width - 16, 440);
        return totalW - leftColW() - 8;
    }

    private int dynamicPageSize() {
        int availH = Math.max(66, (this.height - 34) - 82 - 26);
        return Math.max(3, Math.min(PAGE_SIZE, availH / 21));
    }

    @Override
    protected void init() {
        MtrBridge.requestFullData();
        int lx = leftColX();
        int lw = leftColW();
        int rx = rightColX();
        int rw = rightColW();
        int cardBottom = this.height - 32;

        // Top-right button to switch back to Map view
        Button mapBtn = Button.builder(
                Component.literal("返回地图"),
                b -> Minecraft.getInstance().setScreen(new MapScreenImpl()))
                .bounds(rx + rw - 76, 6, 76, 20)
                .build();
        this.addRenderableWidget(mapBtn);

        // Search box in Left Column
        this.searchBox = new EditBox(this.font, lx, 56, lw, 18, Component.literal(""));
        this.searchBox.setMaxLength(40);
        this.searchBox.setHint(Component.literal("输入车站名称搜索..."));
        this.searchBox.setValue(this.query);
        this.searchBox.setResponder(q -> {
            this.query = q;
            this.page = 0;
            refreshList();
        });
        this.addRenderableWidget(this.searchBox);

        refreshList();

        // Pagination buttons at bottom of Left Column
        int pageBtnY = cardBottom - 22;
        Button prevBtn = Button.builder(
                Component.literal("上一页"),
                b -> {
                    this.page = Math.max(0, this.page - 1);
                    refreshList();
                })
                .bounds(lx, pageBtnY, 50, 18)
                .build();
        Button nextBtn = Button.builder(
                Component.literal("下一页"),
                b -> {
                    this.page++;
                    refreshList();
                })
                .bounds(lx + lw - 50, pageBtnY, 50, 18)
                .build();
        this.addRenderableWidget(prevBtn);
        this.addRenderableWidget(nextBtn);

        // Action buttons at bottom of Right Column
        NavigationSession session = NavigationSession.get();
        int actBtnY = cardBottom - 22;
        int actBtnW = (rw - 8) / 3;
        this.startBtn = Button.builder(
                Component.literal("开始导航"),
                b -> startNavigation())
                .bounds(rx, actBtnY, actBtnW, 18)
                .build();
        this.startBtn.active = (this.selected != null && this.plan != null && !this.plan.unreachable);

        this.stopBtn = Button.builder(
                Component.literal("停止导航"),
                b -> {
                    NavigationSession.get().stop();
                    rebuildWidgetsNow();
                })
                .bounds(rx + 4 + actBtnW, actBtnY, actBtnW, 18)
                .build();
        this.stopBtn.active = session.isActive();

        Button refreshBtn = Button.builder(
                Component.literal("刷新数据"),
                b -> {
                    rebuildIndex();
                    refreshList();
                })
                .bounds(rx + 8 + actBtnW * 2, actBtnY, rw - 8 - actBtnW * 2, 18)
                .build();

        this.addRenderableWidget(this.startBtn);
        this.addRenderableWidget(this.stopBtn);
        this.addRenderableWidget(refreshBtn);

        // Bottom Settings Strip (HUD / 3D Line / Beacon toggles)
        int botY = this.height - 25;
        int toggleW = 86;
        Button hudBtn = Button.builder(
                Component.literal("HUD: " + onOff(MetroNavConfig.get().hudEnabled)),
                b -> {
                    MetroNavConfig cfg = MetroNavConfig.get();
                    cfg.hudEnabled = !cfg.hudEnabled;
                    MetroNavConfig.save();
                    b.setMessage(Component.literal("HUD: " + onOff(cfg.hudEnabled)));
                })
                .bounds(rx + rw - toggleW * 3 - 8, botY, toggleW, 18)
                .build();

        Button lineBtn = Button.builder(
                Component.literal("指引线: " + onOff(MetroNavConfig.get().pathLineEnabled)),
                b -> {
                    MetroNavConfig cfg = MetroNavConfig.get();
                    cfg.pathLineEnabled = !cfg.pathLineEnabled;
                    MetroNavConfig.save();
                    b.setMessage(Component.literal("指引线: " + onOff(cfg.pathLineEnabled)));
                })
                .bounds(rx + rw - toggleW * 2 - 4, botY, toggleW, 18)
                .build();

        Button beaconBtn = Button.builder(
                Component.literal("信标: " + onOff(MetroNavConfig.get().beaconEnabled)),
                b -> {
                    MetroNavConfig cfg = MetroNavConfig.get();
                    cfg.beaconEnabled = !cfg.beaconEnabled;
                    MetroNavConfig.save();
                    b.setMessage(Component.literal("信标: " + onOff(cfg.beaconEnabled)));
                })
                .bounds(rx + rw - toggleW, botY, toggleW, 18)
                .build();

        this.addRenderableWidget(hudBtn);
        this.addRenderableWidget(lineBtn);
        this.addRenderableWidget(beaconBtn);
    }

    private void rebuildWidgetsNow() {
        this.clearWidgets();
        this.init();
    }

    private String onOff(boolean v) {
        return v ? "开" : "关";
    }

    private List<RailwayIndex.StationNode> listSource() {
        Minecraft client = Minecraft.getInstance();
        String q = this.query.trim().toLowerCase();
        List<RailwayIndex.StationNode> out = new ArrayList<>();
        if (q.isEmpty()) {
            out.addAll(this.index.stations.values());
            if (client.player != null) {
                out.sort(Comparator.comparingDouble(s -> dist2(s, client.player)));
            } else {
                out.sort(Comparator.comparing(s -> s.name));
            }
        } else {
            for (RailwayIndex.StationNode s : this.index.stations.values()) {
                if (s.name.toLowerCase().contains(q)) {
                    out.add(s);
                }
            }
            out.sort(Comparator.comparing(s -> s.name));
        }
        return out;
    }

    private double dist2(RailwayIndex.StationNode s, Entity e) {
        double dx = s.x - e.getX();
        double dz = s.z - e.getZ();
        return dx * dx + dz * dz;
    }

    private void refreshList() {
        for (Button b : this.listButtons) {
            this.removeWidget(b);
        }
        this.listButtons.clear();

        int lx = leftColX();
        int lw = leftColW();
        int pSize = dynamicPageSize();
        List<RailwayIndex.StationNode> src = listSource();
        int maxPage = Math.max(1, (src.size() + pSize - 1) / pSize);
        if (this.page >= maxPage) {
            this.page = maxPage - 1;
        }
        int start = this.page * pSize;
        int end = Math.min(src.size(), start + pSize);
        Minecraft client = Minecraft.getInstance();

        for (int i = start; i < end; i++) {
            RailwayIndex.StationNode st = src.get(i);
            boolean isSel = (this.selected != null && this.selected.id == st.id);
            String prefix = isSel ? "[已选] " : "";
            String label = prefix + st.name;
            if (client.player != null) {
                long d = Math.round(Math.sqrt(dist2(st, client.player)));
                label = label + " | " + d + "m";
            }
            Set<Long> rts = this.index.routesAtStation.get(st.id);
            if (rts != null && !rts.isEmpty()) {
                label = label + " (" + rts.size() + "线)";
            }
            String btnText = NavTheme.truncate(this.font, label, lw - 14);
            int rowY = 78 + (i - start) * 21;
            Button btn = Button.builder(
                    Component.literal(btnText),
                    b -> selectStation(st))
                    .bounds(lx, rowY, lw, 19)
                    .build();
            this.listButtons.add(btn);
            this.addRenderableWidget(btn);
        }
        this.searchNote = src.isEmpty() ? "没有找到匹配的车站" : "";
    }

    private void selectStation(RailwayIndex.StationNode st) {
        this.selected = st;
        this.query = st.name;
        this.searchBox.setValue(st.name);
        refreshList();
        computePlan();
    }

    private void computePlan() {
        this.plan = null;
        this.searchNote = "";
        if (this.selected == null) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            return;
        }
        double dx = this.selected.x - client.player.getX();
        double dz = this.selected.z - client.player.getZ();
        if (Math.hypot(dx, dz) < 4.0) {
            this.searchNote = "你已在 " + this.selected.name + " 附近";
            return;
        }
        this.plan = RoutePlanner.planMixed(
                this.index,
                client.level,
                client.player.getX(),
                client.player.getY(),
                client.player.getZ(),
                this.selected.x,
                this.selected.y,
                this.selected.z,
                MetroNavConfig.get()
        );
        if (this.plan.unreachable) {
            this.searchNote = "未找到可达路线";
        }
        if (this.startBtn != null) {
            this.startBtn.active = (this.plan != null && !this.plan.unreachable);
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
        rebuildWidgetsNow();
    }

    @Override
    public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        // IMPORTANT: Call super.render FIRST so Minecraft's dark screen background
        // is drawn underneath, and all cards/text drawn afterwards stay at 100% brightness!
        super.render(ctx, mouseX, mouseY, delta);

        int lx = leftColX();
        int lw = leftColW();
        int rx = rightColX();
        int rw = rightColW();
        int cardTop = 32;
        int cardBottom = this.height - 32;
        int rightCardH = Math.max(96, (cardBottom - 26) - cardTop);

        // Top App Header Banner (leaves top-right mapBtn uncovered)
        NavTheme.drawRoundedCard(ctx, lx, 6, (rx + rw - 82) - lx, 20, NavTheme.BG_APP_BAR, NavTheme.BORDER_SUBTLE);
        NavTheme.drawPillBadge(ctx, this.font, "MetroNav", lx + 4, 10, NavTheme.SIGN_BLUE);
        ctx.drawString(this.font, "地铁与步行出行规划", lx + 58, 12, NavTheme.TEXT_PRIMARY);
        int statusW = this.font.width(this.statusText);
        if (lx + 165 + statusW < rx + rw - 86) {
            ctx.drawString(this.font, this.statusText, rx + rw - 88 - statusW, 12, NavTheme.TEXT_SECONDARY);
        }

        // Left Column Origin Banner (above searchBox at y=56)
        NavTheme.drawRoundedCard(ctx, lx, cardTop, lw, 20, NavTheme.BG_CARD, NavTheme.BORDER_SUBTLE);
        Minecraft client = Minecraft.getInstance();
        String originText = "当前起点: ";
        if (client.player != null) {
            RailwayIndex.StationNode near = this.index.nearest(
                    client.player.getX(),
                    client.player.getY(),
                    client.player.getZ(),
                    300.0);
            originText += (near == null ? "当前位置（步行接驳）" : near.name);
        } else {
            originText += "未知";
        }
        ctx.drawString(this.font,
                NavTheme.truncate(this.font, originText, lw - 12),
                lx + 6, cardTop + 6, NavTheme.TEXT_GREEN);

        // Page indicator between prevBtn and nextBtn at bottom of Left Column
        int pSize = dynamicPageSize();
        int totalStations = listSource().size();
        int maxPage = Math.max(1, (totalStations + pSize - 1) / pSize);
        String pageStr = "第 " + (this.page + 1) + "/" + maxPage + " 页";
        ctx.drawCenteredString(this.font, pageStr, lx + lw / 2, cardBottom - 17, NavTheme.TEXT_PRIMARY);

        // Right Column Card (above startBtn/stopBtn/refreshBtn at cardBottom - 22)
        NavTheme.drawRoundedCard(ctx, rx, cardTop, rw, rightCardH, NavTheme.BG_CARD, NavTheme.BORDER_BRIGHT);
        ctx.fill(rx + 2, cardTop + 1, rx + rw - 2, cardTop + 4, NavTheme.SIGN_GREEN);

        String destHeader = this.selected == null
                ? "目的地: 请在左侧选择目的车站"
                : "目的地: " + this.selected.name;
        ctx.drawString(this.font,
                NavTheme.truncate(this.font, destHeader, rw - 16),
                rx + 8, cardTop + 8, NavTheme.TEXT_PRIMARY);

        if (!this.searchNote.isEmpty()) {
            ctx.drawString(this.font,
                    NavTheme.truncate(this.font, "提示: " + this.searchNote, rw - 16),
                    rx + 8, cardTop + 20, NavTheme.TEXT_AMBER);
        }

        NavigationSession session = NavigationSession.get();
        if (this.selected != null && this.plan != null) {
            renderPlan(ctx, rx + 8, cardTop + 22);
        } else if (session.isActive()) {
            renderProgress(ctx, rx + 8, cardTop + 26);
        } else {
            int ey = cardTop + 36;
            NavTheme.drawRoundedCard(ctx, rx + 8, ey, rw - 16, 62, NavTheme.BG_CARD_INNER, NavTheme.BORDER_SUBTLE);
            ctx.drawString(this.font, "出行路线规划指南", rx + 16, ey + 8, NavTheme.TEXT_GREEN);
            ctx.drawString(this.font, "1. 在左侧搜索框或列表中选择目的车站", rx + 16, ey + 23, NavTheme.TEXT_PRIMARY);
            ctx.drawString(this.font, "2. 自动计算最优步行与地铁换乘方案", rx + 16, ey + 36, NavTheme.TEXT_SECONDARY);
            ctx.drawString(this.font, "3. 或点击右上角「返回地图」在地图点选任意终点", rx + 16, ey + 49, NavTheme.TEXT_MUTED);
        }

        // Footer hint on bottom-left
        ctx.drawString(this.font, "按 N 打开地图点选导航", lx, this.height - 20, NavTheme.TEXT_SECONDARY);
    }

    private void renderPlan(GuiGraphics ctx, int x, int y) {
        if (this.selected == null || this.plan == null) {
            return;
        }
        int rw = rightColW() - 16;
        if (this.plan.unreachable) {
            ctx.drawString(this.font, "未找到可换乘路线", x, y + 6, NavTheme.TEXT_DANGER);
            return;
        }

        int transfers = Math.max(0, metroLegCount(this.plan) - 1);
        String etaClock = NavTheme.formatEtaClock(this.plan.estSeconds);
        NavTheme.drawRoundedCard(ctx, x, y, rw, 28, NavTheme.BG_CARD_INNER, NavTheme.BORDER_SUBTLE);
        String sum1 = "预计耗时: 约 " + NavText.duration(this.plan.estSeconds)
                + "  |  预计 " + etaClock + " 到达";
        String sum2 = "全程距离: " + NavText.distance(this.plan.totalDistance)
                + "  |  " + (transfers == 0 ? "直达免换乘" : "换乘 " + transfers + " 次");
        ctx.drawString(this.font, NavTheme.truncate(this.font, sum1, rw - 12), x + 6, y + 4, NavTheme.TEXT_GREEN);
        ctx.drawString(this.font, NavTheme.truncate(this.font, sum2, rw - 12), x + 6, y + 16, NavTheme.TEXT_PRIMARY);

        int curY = y + 34;
        int maxBottom = this.height - 64;
        int maxLegs = Math.min(this.plan.legs.size(), Math.max(2, (maxBottom - curY - 14) / 18));

        for (int i = 0; i < maxLegs; i++) {
            RoutePlanner.Leg leg = this.plan.legs.get(i);
            int legCol = leg.isMetro() ? (0xFF000000 | leg.color) : NavTheme.ACCENT_CYAN;

            ctx.fill(x + 4, curY + 1, x + 7, curY + 16, legCol);
            ctx.fill(x + 3, curY + 2, x + 8, curY + 7, 0xFFFFFFFF);

            if (leg.isMetro()) {
                int stops = Math.max(1, leg.points.size() - 1);
                String s0 = leg.stationNames.isEmpty() ? "?" : leg.stationNames.get(0);
                String s1 = leg.stationNames.size() < 2 ? "?" : leg.stationNames.get(leg.stationNames.size() - 1);
                String lName = NavText.lineName(leg.name, leg.express);
                int pw = NavTheme.drawPillBadge(ctx, this.font, lName, x + 12, curY, leg.color);
                String routeStr = s0 + " -> " + s1 + " | " + stops + "站 | " + Math.round(leg.distance) + "m";
                ctx.drawString(this.font,
                        NavTheme.truncate(this.font, routeStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.TEXT_PRIMARY);
            } else {
                int pw = NavTheme.drawPillBadge(ctx, this.font, "步行", x + 12, curY, 0x0284C7);
                String walkStr = leg.name + " | " + Math.round(leg.distance) + "m";
                ctx.drawString(this.font,
                        NavTheme.truncate(this.font, walkStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.TEXT_SECONDARY);
            }
            curY += 18;
        }

        if (this.plan.legs.size() > maxLegs && curY + 10 <= maxBottom) {
            ctx.drawString(this.font,
                    "... 共 " + this.plan.legs.size() + " 段行程",
                    x + 12, curY, NavTheme.TEXT_MUTED);
            curY += 12;
        }

        if (!this.plan.decisionNote.isEmpty() && curY + 10 <= maxBottom) {
            ctx.drawString(this.font,
                    NavTheme.truncate(this.font, "说明: " + this.plan.decisionNote, rw),
                    x, curY, NavTheme.TEXT_SECONDARY);
        }
    }

    private int metroLegCount(RoutePlanner.Plan plan) {
        int count = 0;
        for (RoutePlanner.Leg leg : plan.legs) {
            if (leg.isMetro()) {
                count++;
            }
        }
        return count;
    }

    private void renderProgress(GuiGraphics ctx, int x, int y) {
        NavigationSession session = NavigationSession.get();
        Minecraft client = Minecraft.getInstance();
        int rw = rightColW() - 16;

        if (session.isArrived()) {
            NavTheme.drawRoundedCard(ctx, x, y, rw, 34, NavTheme.BG_CARD_INNER, NavTheme.SIGN_GREEN);
            ctx.drawString(this.font,
                    "已到达目的地: " + session.destinationName(),
                    x + 8, y + 11, NavTheme.TEXT_GREEN);
            return;
        }

        NavigationSession.Waypoint target = session.currentTarget();
        if (target == null || client.player == null) {
            return;
        }

        double px = client.player.getX();
        double py = client.player.getY();
        double pz = client.player.getZ();
        NavReadout ro = NavReadout.of(session, px, py, pz);

        NavTheme.drawRoundedCard(ctx, x, y, rw, 70, NavTheme.BG_CARD_INNER, NavTheme.BORDER_BRIGHT);
        int pw = NavTheme.drawPillBadge(ctx, this.font, "导航中", x + 8, y + 8, NavTheme.SIGN_GREEN);
        ctx.drawString(this.font,
                NavTheme.truncate(this.font, session.destinationName(), rw - pw - 20),
                x + 12 + pw, y + 10, NavTheme.TEXT_PRIMARY);

        String action = (target.action == null || target.action.isEmpty())
                ? "前往 " + target.title : target.action;
        ctx.drawString(this.font,
                NavTheme.truncate(this.font, "当前: " + action, rw - 16),
                x + 8, y + 25, NavTheme.TEXT_PRIMARY);

        long remM = Math.round(session.remainingDistance(px, pz));
        double remSec = session.remainingSeconds(px, py, pz);
        long remMin = Math.max(1L, Math.round(remSec / 60.0));
        String etaStr = "剩余约 " + remM + " 米 | 约 " + remMin + " 分钟 (" + NavTheme.formatEtaClock(remSec) + " 到达)";
        ctx.drawString(this.font,
                NavTheme.truncate(this.font, etaStr, rw - 16),
                x + 8, y + 39, NavTheme.TEXT_GREEN);

        double prog = ro != null ? ro.progress : 0.0;
        NavTheme.drawProgressBar(ctx, x + 8, y + 55, rw - 16, 4, prog, target.lineColor);
    }
}
