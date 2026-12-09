package com.metronav.gui;

import com.metronav.I18n;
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
    private String statusText = I18n.tr("metronav.navscreen.loading");
    private String searchNote = "";
    private EditBox searchBox;
    private int page = 0;
    private RailwayIndex.StationNode selected = null;
    private RoutePlanner.Plan plan = null;
    private int refreshTimer = 0;
    private int lastRouteCount = -1;
    private int lastDataGen = -1;
    private long lastDataFingerprint = 0L;

    private List<RailwayIndex.StationNode> visiblePageStations = new ArrayList<>();

    public NavScreen() {
        super(Component.literal(I18n.tr("metronav.navscreen.title")));
        rebuildIndex();
    }

    private void rebuildIndex() {
        if (!MtrBridge.available()) {
            this.statusText = I18n.tr("metronav.navscreen.no_mtr");
            return;
        }
        this.index = MtrBridge.buildRailwayIndex();
        this.lastDataGen = MtrBridge.dataGeneration();
        this.lastDataFingerprint = MtrBridge.dataFingerprint();
        if (this.index.stations.isEmpty()) {
            this.statusText = I18n.tr("metronav.navscreen.not_synced");
        } else {
            org.mtr.core.data.ClientData data = MtrBridge.getClientData();
            int platCount = data != null && data.platforms != null ? data.platforms.size() : 0;
            this.statusText = I18n.tr("metronav.navscreen.stats",
                    this.index.stations.size(), this.index.routes.size(), platCount);
            if (this.index.routes.isEmpty()) {
                this.statusText = this.statusText + I18n.tr("metronav.navscreen.syncing_suffix");
            }
        }
        this.lastRouteCount = this.index.routes.size();
    }

    @Override
    public void tick() {
        if (MtrBridge.available()) {
            int curGen = MtrBridge.dataGeneration();
            boolean genChanged = curGen != this.lastDataGen;
            if (genChanged || (++this.refreshTimer % 40 == 0)) {
                long curFp = MtrBridge.dataFingerprint();
                if (genChanged || curFp != this.lastDataFingerprint) {
                    this.lastDataGen = curGen;
                    this.lastDataFingerprint = curFp;
                    RailwayIndex built = MtrBridge.buildRailwayIndex();
                    if (genChanged || built.routes.size() != this.lastRouteCount || built.stations.size() != this.index.stations.size()) {
                        rebuildIndex();
                        refreshVisibleStations();
                    }
                }
                if (this.index.routes.isEmpty()) {
                    MtrBridge.requestFullData(false);
                }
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
        this.searchBox.setHint(Component.literal(I18n.tr("metronav.navscreen.search_hint")));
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
            this.searchNote = I18n.tr("metronav.navscreen.near_station", st.name);
            return;
        }
        this.plan = RoutePlanner.planMixed(
                this.index, client.level,
                client.player.getX(), client.player.getY(), client.player.getZ(),
                st.x, st.y, st.z, MetroNavConfig.get()
        );
        if (this.plan != null && this.plan.unreachable) {
            this.searchNote = I18n.tr("metronav.navscreen.no_route");
        }
    }

    private void startNavigation() {
        if (this.plan == null || this.plan.unreachable) {
            this.searchNote = I18n.tr("metronav.navscreen.no_route_short");
            return;
        }
        if (this.selected != null && (this.plan.destinationName == null || this.plan.destinationName.isEmpty())) {
            this.plan.destinationName = this.selected.name;
        }
        NavigationSession.get().startMixed(this.index, this.plan);
    }

    private static String onOff(boolean b) {
        return I18n.tr(b ? "metronav.common.on" : "metronav.common.off");
    }

    // Button geometry helpers
    private int btnW(String label, int minW) {
        int tw = this.font != null ? this.font.width(label) : label.length() * 6;
        return Math.max(minW, tw + 12);
    }

    private int[] rectMapBtn() {
        int w = btnW(I18n.tr("metronav.navscreen.btn_map"), 50);
        return new int[]{rightColX() + rightColW() - w, 9, w, 22};
    }

    private int[] rectThemeBtn() {
        int[] rMap = rectMapBtn();
        int w = btnW(I18n.tr(NavTheme.isLight() ? "metronav.navscreen.btn_light" : "metronav.navscreen.btn_dark"), 38);
        return new int[]{rMap[0] - 4 - w, 9, w, 22};
    }

    private int[] rectLangBtn() {
        int[] rTheme = rectThemeBtn();
        int w = btnW(I18n.buttonLabel(), 38);
        return new int[]{rTheme[0] - 4 - w, 9, w, 22};
    }

    private int[] rectModeBtn() {
        int[] rLang = rectLangBtn();
        int w = btnW(I18n.tr(MetroNavConfig.get().driveMode ? "metronav.navscreen.btn_drive" : "metronav.navscreen.btn_transit"), 48);
        return new int[]{rLang[0] - 4 - w, 9, w, 22};
    }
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
        int tw = Math.min(72, Math.max(50, (totalW() - 104) / 4));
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
        int[] rMode = rectModeBtn();
        int[] rLang = rectLangBtn();
        int[] rTheme = rectThemeBtn();
        int[] rMap = rectMapBtn();

        int headerW = rMode[0] - 4 - lx;
        NavTheme.drawGlassPanel(ctx, lx, 9, Math.max(110, headerW), 22, NavTheme.borderSubtle(), 0);
        NavTheme.drawPillBadge(ctx, this.font, "MetroNav", lx + 5, 14, NavTheme.SIGN_BLUE);
        String headerTitle = I18n.tr(MetroNavConfig.get().driveMode
                ? "metronav.navscreen.header_drive" : "metronav.navscreen.header_transit");
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, headerTitle, Math.max(40, headerW - 66)),
                lx + 62, 16, NavTheme.textPrimary());
        int stW = this.font.width(this.statusText);
        if (lx + 66 + this.font.width(headerTitle) + 10 + stW < lx + headerW - 6) {
            NavTheme.drawText(ctx, this.font, this.statusText, lx + headerW - 8 - stW, 16, NavTheme.textSecondary());
        }

        // Drive/Transit mode, Language, Theme & Return to Map buttons
        boolean driveMode = MetroNavConfig.get().driveMode;
        NavTheme.drawGlassButton(ctx, this.font, rMode[0], rMode[1], rMode[2], rMode[3],
                I18n.tr(driveMode ? "metronav.navscreen.btn_drive" : "metronav.navscreen.btn_transit"),
                hit(rMode, mouseX, mouseY), driveMode, NavTheme.SIGN_GREEN);

        boolean hovLang = hit(rLang, mouseX, mouseY);
        NavTheme.drawGlassButton(ctx, this.font, rLang[0], rLang[1], rLang[2], rLang[3],
                I18n.buttonLabel(), hovLang, I18n.isManualOverride(), NavTheme.SIGN_BLUE);

        boolean hovTheme = hit(rTheme, mouseX, mouseY);
        NavTheme.drawGlassButton(ctx, this.font, rTheme[0], rTheme[1], rTheme[2], rTheme[3],
                I18n.tr(NavTheme.isLight() ? "metronav.navscreen.btn_light" : "metronav.navscreen.btn_dark"),
                hovTheme, false, 0);

        boolean hovMap = hit(rMap, mouseX, mouseY);
        NavTheme.drawGlassButton(ctx, this.font, rMap[0], rMap[1], rMap[2], rMap[3],
                I18n.tr("metronav.navscreen.btn_map"), hovMap, true, NavTheme.SIGN_BLUE);

        // 2. Left Column Glass Panel (Origin + Search + Station List + Pagination)
        NavTheme.drawGlassPanel(ctx, lx, top, lw, panelH, NavTheme.borderSubtle(), NavTheme.SIGN_BLUE);

        // Origin badge inside left card
        Minecraft client = Minecraft.getInstance();
        String originName;
        if (client.player != null) {
            RailwayIndex.StationNode near = this.index.nearest(
                    client.player.getX(), client.player.getY(), client.player.getZ(), 300.0);
            originName = (near == null ? I18n.tr("metronav.navscreen.origin_walk_access") : near.name);
        } else {
            originName = I18n.tr("metronav.common.unknown");
        }
        String originText = I18n.tr("metronav.navscreen.origin_label", originName);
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
            NavTheme.drawCenteredText(ctx, this.font, I18n.tr("metronav.navscreen.no_match"), lx + lw / 2, ly + 22, NavTheme.textMuted());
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
                I18n.tr("metronav.navscreen.btn_prev"), hit(rPrev, mouseX, mouseY) && this.page > 0, false, 0);
        NavTheme.drawGlassButton(ctx, this.font, rNext[0], rNext[1], rNext[2], rNext[3],
                I18n.tr("metronav.navscreen.btn_next"), hit(rNext, mouseX, mouseY) && (this.page + 1 < maxPage), false, 0);
        NavTheme.drawCenteredText(ctx, this.font, (this.page + 1) + " / " + maxPage,
                lx + lw / 2, contentBottom() - 18, NavTheme.textSecondary());

        // 3. Right Column Glass Panel (Route Plan / Active Guidance)
        NavigationSession session = NavigationSession.get();
        int rightAccent = session.isActive() ? NavTheme.SIGN_GREEN : NavTheme.SIGN_BLUE;
        NavTheme.drawGlassPanel(ctx, rx, top, rw, panelH, NavTheme.borderBright(), rightAccent);

        String destHeader = this.selected == null
                ? I18n.tr("metronav.navscreen.select_dest")
                : I18n.tr("metronav.navscreen.dest_header", this.selected.name);
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, destHeader, rw - 18),
                rx + 10, top + 10, NavTheme.textPrimary());

        if (!this.searchNote.isEmpty()) {
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.note_prefix", this.searchNote), rw - 18),
                    rx + 10, top + 22, NavTheme.textAmber());
        }

        if (this.selected != null && this.plan != null) {
            renderPlan(ctx, rx + 10, top + 26);
        } else if (session.isActive()) {
            renderProgress(ctx, rx + 10, top + 28);
        } else {
            int ey = top + 36;
            NavTheme.drawRoundedCard(ctx, rx + 10, ey, rw - 20, 70, NavTheme.bgCardInner(), NavTheme.borderSubtle());
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.guide_title"), rw - 34), rx + 18, ey + 9, NavTheme.textGreen());
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.guide_1"), rw - 34), rx + 18, ey + 24, NavTheme.textPrimary());
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.guide_2"), rw - 34), rx + 18, ey + 38, NavTheme.textSecondary());
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.guide_3"), rw - 34), rx + 18, ey + 52, NavTheme.textMuted());
        }

        // Action buttons at bottom of Right Card
        int[] rStart = rectStartBtn();
        int[] rStop = rectStopBtn();
        int[] rRef = rectRefreshBtn();
        boolean canStart = this.selected != null && this.plan != null && !this.plan.unreachable;
        boolean canStop = session.isActive();

        NavTheme.drawGlassButton(ctx, this.font, rStart[0], rStart[1], rStart[2], rStart[3],
                I18n.tr("metronav.navscreen.btn_start"), hit(rStart, mouseX, mouseY) && canStart, canStart, NavTheme.SIGN_GREEN);
        NavTheme.drawGlassButton(ctx, this.font, rStop[0], rStop[1], rStop[2], rStop[3],
                I18n.tr("metronav.navscreen.btn_stop"), hit(rStop, mouseX, mouseY) && canStop, canStop, NavTheme.SIGN_RED);
        NavTheme.drawGlassButton(ctx, this.font, rRef[0], rRef[1], rRef[2], rRef[3],
                I18n.tr("metronav.navscreen.btn_refresh"), hit(rRef, mouseX, mouseY), false, 0);

        // 4. Bottom Settings Strip
        MetroNavConfig cfg = MetroNavConfig.get();
        int[] rt0 = rectToggleBtn(0);
        int[] rt1 = rectToggleBtn(1);
        int[] rt2 = rectToggleBtn(2);
        int[] rt3 = rectToggleBtn(3);
        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.footer_hint"), Math.max(40, rt0[0] - lx - 6)),
                lx, this.height - 20, NavTheme.textSecondary());
        NavTheme.drawGlassButton(ctx, this.font, rt0[0], rt0[1], rt0[2], rt0[3],
                I18n.tr("metronav.navscreen.toggle_avoid", onOff(cfg.autoRoad)), hit(rt0, mouseX, mouseY), cfg.autoRoad, NavTheme.SIGN_GREEN);
        NavTheme.drawGlassButton(ctx, this.font, rt1[0], rt1[1], rt1[2], rt1[3],
                I18n.tr("metronav.navscreen.toggle_hud", onOff(cfg.hudEnabled)), hit(rt1, mouseX, mouseY), cfg.hudEnabled, NavTheme.SIGN_BLUE);
        NavTheme.drawGlassButton(ctx, this.font, rt2[0], rt2[1], rt2[2], rt2[3],
                I18n.tr("metronav.navscreen.toggle_path", onOff(cfg.pathLineEnabled)), hit(rt2, mouseX, mouseY), cfg.pathLineEnabled, NavTheme.SIGN_BLUE);
        NavTheme.drawGlassButton(ctx, this.font, rt3[0], rt3[1], rt3[2], rt3[3],
                I18n.tr("metronav.navscreen.toggle_beacon", onOff(cfg.beaconEnabled)), hit(rt3, mouseX, mouseY), cfg.beaconEnabled, NavTheme.SIGN_BLUE);

        if (hovLang) {
            String langTip = I18n.tr("metronav.lang.tooltip", I18n.currentModeDisplay());
            int tw = this.font.width(langTip) + 12;
            int tx = Math.min(this.width - tw - 6, Math.max(6, rLang[0] + rLang[2] / 2 - tw / 2));
            NavTheme.drawGlassPanel(ctx, tx, rLang[1] + rLang[3] + 3, tw, 16, NavTheme.borderSubtle(), 0);
            NavTheme.drawText(ctx, this.font, langTip, tx + 6, rLang[1] + rLang[3] + 7, NavTheme.textPrimary());
        }
    }

    private void renderPlan(GuiGraphics ctx, int x, int y) {
        if (this.selected == null || this.plan == null) return;
        int rw = rightColW() - 20;
        if (this.plan.unreachable) {
            NavTheme.drawText(ctx, this.font, I18n.tr("metronav.navscreen.no_transfer_route"), x, y + 6, NavTheme.textDanger());
            return;
        }

        int transfers = Math.max(0, metroLegCount(this.plan) - 1);
        String etaClock = NavTheme.formatEtaClock(this.plan.estSeconds);
        NavTheme.drawRoundedCard(ctx, x, y, rw, 30, NavTheme.bgCardInner(), NavTheme.borderSubtle());
        String sum1 = I18n.tr("metronav.navscreen.plan_eta", NavText.duration(this.plan.estSeconds), etaClock);
        String xferStr = transfers == 0 ? I18n.tr("metronav.common.direct") : I18n.tr("metronav.common.transfers", transfers);
        String sum2 = I18n.tr("metronav.navscreen.plan_dist", NavText.distance(this.plan.totalDistance), xferStr);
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
                String routeStr = s0 + " -> " + s1 + " · " + I18n.tr("metronav.common.stops_short", stops) + " · " + Math.round(leg.distance) + "m";
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, routeStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.textPrimary());
            } else if (leg.isDrive()) {
                int pw = NavTheme.drawPillBadge(ctx, this.font, I18n.tr("metronav.common.drive"), x + 12, curY, 0x10B981);
                String driveStr = leg.name + " · " + Math.round(leg.distance) + "m";
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, driveStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.textPrimary());
            } else {
                int pw = NavTheme.drawPillBadge(ctx, this.font, I18n.tr("metronav.common.walk"), x + 12, curY, 0x0284C7);
                String walkStr = leg.name + " · " + Math.round(leg.distance) + "m";
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, walkStr, rw - pw - 16),
                        x + 16 + pw, curY + 2, NavTheme.textSecondary());
            }
            curY += 20;
        }

        if (this.plan.legs.size() > maxLegs && curY + 10 <= maxBottom) {
            NavTheme.drawText(ctx, this.font,
                    I18n.tr("metronav.navscreen.plan_more_legs", this.plan.legs.size()),
                    x + 12, curY, NavTheme.textMuted());
            curY += 12;
        }
        if (!this.plan.decisionNote.isEmpty() && curY + 10 <= maxBottom) {
            NavTheme.drawText(ctx, this.font,
                    NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.plan_note", this.plan.decisionNote), rw),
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
            NavTheme.drawText(ctx, this.font, I18n.tr("metronav.navscreen.arrived_dest", session.destinationName()),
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
        int pw = NavTheme.drawPillBadge(ctx, this.font, I18n.tr("metronav.navscreen.badge_navigating"), x + 8, y + 8, NavTheme.SIGN_GREEN);
        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, session.destinationName(), rw - pw - 20),
                x + 12 + pw, y + 10, NavTheme.textPrimary());

        String action = (target.action == null || target.action.isEmpty())
                ? I18n.tr("metronav.navscreen.go_to", target.title) : target.action;
        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, I18n.tr("metronav.navscreen.current_action", action), rw - 16),
                x + 8, y + 26, NavTheme.textPrimary());

        double remDist = session.remainingDistance(px, pz);
        double remSec = session.remainingSeconds(px, py, pz);
        String etaStr = I18n.tr("metronav.navscreen.remaining_eta",
                NavText.distance(remDist), NavText.duration(remSec), NavTheme.formatEtaClock(remSec));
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
        if (hit(rectLangBtn(), mouseX, mouseY)) {
            I18n.cycleLanguage();
            rebuildIndex();
            if (this.searchBox != null) {
                this.searchBox.setHint(Component.literal(I18n.tr("metronav.navscreen.search_hint")));
            }
            if (this.selected != null) {
                selectStation(this.selected);
            }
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
            MtrBridge.requestFullData(true);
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
