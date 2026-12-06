package com.metronav.gui;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import com.metronav.MtrBridge;
import com.metronav.map.Map3DBuildings;
import com.metronav.map.MapCache;
import com.metronav.map.MapPlaceStore;
import com.metronav.map.PersonalPlaceStore;
import com.metronav.map.ServerMapSync;
import com.metronav.map.XaeroLiveBridge;
import com.metronav.map.XaeroMapSource;
import com.metronav.nav.NavReadout;
import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.metronav.nav.PinyinMatcher;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;

/**
 * Full-bleed Apple Maps / Amap style interactive metro & world map screen (v21).
 * Features: floating frosted-glass search bar with live station/line autocomplete,
 * collapsible metro line legend & filter panel, floating right-side control dock
 * (+/-/locate/overview/dark-light theme/close), and interactive route itinerary card.
 */
public class MapScreen extends Screen {
    private static final int TOP = 0;

    private final MapCache mapCache = MapCache.get();
    private RailwayIndex index = new RailwayIndex();
    private double viewCX;
    private double viewCZ;
    private double zoom = 0.25;
    private double targetCX;
    private double targetCZ;
    private double targetZoom = 0.25;
    /** 3D 地图倾斜过渡系数：0.0=纯平面 2D，1.0=52° 倾斜真 3D 城市视图。 */
    private double mapTilt = MetroNavConfig.get().map3dBuildings ? 1.0 : 0.0;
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
    private boolean previewStarted = false;
    private String statusText = "";
    private int refreshTimer = 0;
    private int lastRouteCount = -1;
    private final List<double[]> waypoints = new ArrayList<>();
    private boolean segmentMode = false;
    private RoutePlanner.Plan segmentPlan;

    // Floating Search Bar + Autocomplete Dropdown
    private EditBox searchBox;
    private String searchQuery = "";
    private boolean searchOpen = false;
    private final List<SearchItem> searchMatches = new ArrayList<>();

    // Admin Map Place Labels (地名标注模式 + 内联悬浮输入框)
    private boolean placeEditMode = false;
    private boolean placeEditorOpen = false;
    private String placeEditId = null;
    private int placeEditWorldX = 0;
    private int placeEditWorldZ = 0;
    private int placeEditColor = 0;
    private int placeEditorScreenX = 0;
    private int placeEditorScreenY = 0;
    private String placeEditText = "";
    private EditBox placeNameBox;
    private int[] rectPlaceEditor = null;
    private int[] rectPlaceSaveBtn = null;
    private int[] rectPlaceDeleteBtn = null;
    private int[] rectPlaceCancelBtn = null;
    private final int[][] rectPlaceColorBtns = new int[MapPlaceStore.PALETTE.length][];
    private final List<RenderedPlace> renderedPlaces = new ArrayList<>();
    private MapPlaceStore.Place hoveredPlace = null;
    private int lastPlaceCount = -1;

    private static final int PERSONAL_NONE = 0;
    private static final int PERSONAL_HOME = 1;
    private static final int PERSONAL_SET_HOME = 2;
    private static final int PERSONAL_FAV = 3;
    private static final int PERSONAL_RECENT = 4;

    private static final class SearchItem {
        final RailwayIndex.StationNode station;
        final MapPlaceStore.Place place;
        final PersonalPlaceStore.Entry personal;
        final int personalKind;
        final int matchScore;

        SearchItem(RailwayIndex.StationNode station, int matchScore) {
            this.station = station;
            this.place = null;
            this.personal = null;
            this.personalKind = PERSONAL_NONE;
            this.matchScore = matchScore;
        }

        SearchItem(MapPlaceStore.Place place, int matchScore) {
            this.station = null;
            this.place = place;
            this.personal = null;
            this.personalKind = PERSONAL_NONE;
            this.matchScore = matchScore;
        }

        SearchItem(PersonalPlaceStore.Entry personal, int personalKind, int matchScore) {
            this.station = null;
            this.place = null;
            this.personal = personal;
            this.personalKind = personalKind;
            this.matchScore = matchScore;
        }

        String name() {
            if (this.personalKind == PERSONAL_SET_HOME) return I18n.tr("metronav.map.search_set_home");
            if (this.personal != null) return this.personal.name;
            return this.station != null ? this.station.name : this.place.name;
        }

        double x() {
            if (this.personal != null) return this.personal.x;
            return this.station != null ? this.station.x : (this.place != null ? this.place.x : 0.0);
        }

        double z() {
            if (this.personal != null) return this.personal.z;
            return this.station != null ? this.station.z : (this.place != null ? this.place.z : 0.0);
        }
    }

    private static final class RenderedPlace {
        final MapPlaceStore.Place place;
        final int x, y, w, h;

        RenderedPlace(MapPlaceStore.Place place, int x, int y, int w, int h) {
            this.place = place;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }
    }

    // Collapsible Line Legend & Filter Panel
    private boolean lineFilterOpen = false;
    private int lineFilterScroll = 0;
    private final Set<String> filteredLineKeys = new HashSet<>();
    private final List<LineEntry> lineEntries = new ArrayList<>();
    private final Map<Long, String> routeIdToLineKey = new HashMap<>();

    // Cached dynamic button bounds for hit-testing (updated every frame in render)
    private int[] rectStartBtn = null;
    private int[] rectFavBtn = null;
    private int[] rectHomeBtn = null;
    private int[] rectClearBtn = null;
    private int[] rectFilterPanel = null;
    private int[] rectFilterResetBtn = null;
    private int[] rectItineraryCard = null;

    private static final class LineEntry {
        final String key;
        final String displayName;
        final int color;
        final Set<Long> routeIds = new HashSet<>();
        final Set<Long> stationIds = new HashSet<>();

        LineEntry(String key, String displayName, int color) {
            this.key = key;
            this.displayName = displayName;
            this.color = color;
        }
    }

    public MapScreen() {
        super(Component.literal(I18n.tr("metronav.map.title")));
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
        rebuildLineEntries();
        this.mapCache.setIndex(this.index);
        XaeroMapSource xaero = this.mapCache.getXaero();
        if (xaero == null) {
            xaero = XaeroMapSource.detect(client);
            this.mapCache.setXaero(xaero);
        }
        if (client != null) {
            this.mapCache.update(client);
            MapPlaceStore.get().sync(client, true);
        }
        if (xaero != null) {
            this.statusText = I18n.tr("metronav.map.status_xaero",
                    xaero.regionCount(), this.index.stations.size(), this.lineEntries.size());
        } else {
            this.statusText = I18n.tr("metronav.map.status_basic",
                    this.index.stations.size(), this.lineEntries.size());
        }
    }

    private static RailwayIndex buildIndex() {
        org.mtr.core.data.ClientData data = MtrBridge.getClientData();
        if (data == null) {
            return new RailwayIndex();
        }
        return RailwayIndex.build(data);
    }

    private void rebuildLineEntries() {
        this.lineEntries.clear();
        this.routeIdToLineKey.clear();
        if (this.index == null || this.index.routes.isEmpty()) {
            return;
        }
        Map<String, LineEntry> grouped = new LinkedHashMap<>();
        for (RailwayIndex.RouteNode rn : this.index.routes.values()) {
            String display = NavText.lineName(rn.name, rn.express);
            if (display == null || display.isEmpty()) {
                display = I18n.tr("metronav.common.line_fallback", rn.id);
            }
            String key = display + "|" + (rn.color & 0xFFFFFF);
            LineEntry entry = grouped.get(key);
            if (entry == null) {
                entry = new LineEntry(key, display, rn.color & 0xFFFFFF);
                grouped.put(key, entry);
            }
            entry.routeIds.add(rn.id);
            if (rn.stationIds != null) {
                entry.stationIds.addAll(rn.stationIds);
            }
            this.routeIdToLineKey.put(rn.id, key);
        }
        this.lineEntries.addAll(grouped.values());
        this.lineEntries.sort((a, b) -> {
            int na = extractLeadingNumber(a.displayName);
            int nb = extractLeadingNumber(b.displayName);
            if (na != nb) return Integer.compare(na, nb);
            return a.displayName.compareToIgnoreCase(b.displayName);
        });
        // Prune stale filtered keys
        Set<String> validKeys = grouped.keySet();
        this.filteredLineKeys.retainAll(validKeys);
        this.lineFilterScroll = Math.max(0, Math.min(this.lineFilterScroll, Math.max(0, this.lineEntries.size() - 1)));
    }

    private static int extractLeadingNumber(String s) {
        if (s == null || s.isEmpty()) return Integer.MAX_VALUE;
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) {
            i++;
        }
        if (i >= s.length()) return Integer.MAX_VALUE;
        int val = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) {
            val = val * 10 + (s.charAt(i) - '0');
            if (val > 100000) break;
            i++;
        }
        return val;
    }

    private boolean isStationMatchingFilter(RailwayIndex.StationNode st) {
        if (this.filteredLineKeys.isEmpty()) return true;
        Set<Long> rIds = this.index.routesAtStation.get(st.id);
        if (rIds == null || rIds.isEmpty()) return false;
        for (Long rid : rIds) {
            String key = this.routeIdToLineKey.get(rid);
            if (key != null && this.filteredLineKeys.contains(key)) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Layout Helpers
    // -------------------------------------------------------------------------

    private int searchBarX() { return 10; }
    private int searchBarY() { return 10; }
    private int searchBarH() { return 24; }
    private int searchBarW() {
        return Math.min(214, Math.max(126, this.width - 244));
    }

    private int toolbarStartX() {
        return searchBarX() + searchBarW() + 6;
    }

    private int dockX() { return this.width - 34; }
    private int dockW() { return 24; }

    private int dockBottomY() { return this.height - 34; }
    private int btnCloseY() { return dockBottomY() - 22; }
    private int btnLangY() { return btnCloseY() - 25; }
    private int btnThemeY() { return btnLangY() - 25; }
    private int btnOverviewY() { return btnThemeY() - 25; }
    private int btnLocateY() { return btnOverviewY() - 25; }
    private int zoomGroupY() { return btnLocateY() - 52; } // 47px tall + 5px gap
    private int btn3dY() { return zoomGroupY() - 27; }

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
                if (!this.filteredLineKeys.isEmpty() && !isStationMatchingFilter(st)) continue;
                minX = Math.min(minX, st.x);
                maxX = Math.max(maxX, st.x);
                minZ = Math.min(minZ, st.z);
                maxZ = Math.max(maxZ, st.z);
            }
            if (!Double.isFinite(minX)) {
                for (RailwayIndex.StationNode st : this.index.stations.values()) {
                    minX = Math.min(minX, st.x);
                    maxX = Math.max(maxX, st.x);
                    minZ = Math.min(minZ, st.z);
                    maxZ = Math.max(maxZ, st.z);
                }
            }
        }

        XaeroMapSource xaero = this.mapCache.getXaero();
        if (this.filteredLineKeys.isEmpty() && xaero != null && !xaero.getAllRegions().isEmpty()) {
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
            int viewW = Math.max(200, this.width - 64);
            int viewH = Math.max(140, this.height - 64);
            double fitZ = Math.min(viewW / spanX, viewH / spanZ);
            goalZoom = Math.max(computeMinZoom(), Math.min(this.filteredLineKeys.isEmpty() ? 0.55 : 1.2, fitZ));
        } else {
            goalX = px;
            goalZ = pz;
            this.follow = false;
            goalZoom = Math.max(computeMinZoom(), 0.25);
        }

        this.targetZoom = goalZoom;
        this.targetCX = goalX;
        this.targetCZ = goalZ;
        this.velX = 0.0;
        this.velZ = 0.0;
        if (!animate) {
            this.zoom = goalZoom;
            this.viewCX = goalX;
            this.viewCZ = goalZ;
        }
        clampView();
    }

    private void clampView() {
        double minZ = computeMinZoom();
        if (this.zoom < minZ) this.zoom = minZ;
        if (this.zoom > 8.0) this.zoom = 8.0;
        if (this.targetZoom < minZ) this.targetZoom = minZ;
        if (this.targetZoom > 8.0) this.targetZoom = 8.0;

        double limit = 3.0E7;
        this.viewCX = Math.max(-limit, Math.min(limit, this.viewCX));
        this.viewCZ = Math.max(-limit, Math.min(limit, this.viewCZ));
        this.targetCX = Math.max(-limit, Math.min(limit, this.targetCX));
        this.targetCZ = Math.max(-limit, Math.min(limit, this.targetCZ));
    }

    @Override
    protected void init() {
        MtrBridge.requestFullData();

        int sx = searchBarX();
        int sy = searchBarY();
        int sw = searchBarW();
        this.searchBox = new EditBox(this.font, sx + 22, sy + 8, Math.max(60, sw - 40), 12, Component.literal(""));
        this.searchBox.setBordered(false);
        this.searchBox.setMaxLength(40);
        this.searchBox.setValue(this.searchQuery);
        this.searchBox.setTextColor(NavTheme.textPrimary());
        this.searchBox.setResponder(q -> {
            this.searchQuery = q;
            this.searchOpen = true;
            updateSearchMatches();
        });
        this.addWidget(this.searchBox);

        this.placeNameBox = new EditBox(this.font, 0, 0, 180, 14, Component.literal(""));
        this.placeNameBox.setBordered(false);
        this.placeNameBox.setMaxLength(24);
        this.placeNameBox.setTextColor(NavTheme.textPrimary());
        this.placeNameBox.setValue(this.placeEditText);
        this.placeNameBox.setResponder(v -> this.placeEditText = v);
        this.addWidget(this.placeNameBox);
        if (this.placeEditorOpen) {
            this.placeNameBox.setFocused(true);
            this.setFocused(this.placeNameBox);
        }

        MapPlaceStore.get().sync(Minecraft.getInstance(), true);
        this.lastPlaceCount = MapPlaceStore.get().all().size();
        updateSearchMatches();

        if (!this.initialOverviewSet) {
            fitOverview(false);
            this.initialOverviewSet = true;
        }
    }

    private void updateSearchMatches() {
        this.searchMatches.clear();
        String q = this.searchQuery == null ? "" : this.searchQuery.trim().toLowerCase(Locale.ROOT);
        Minecraft client = Minecraft.getInstance();
        double px = (client != null && client.player != null) ? client.player.getX() : this.viewCX;
        double pz = (client != null && client.player != null) ? client.player.getZ() : this.viewCZ;

        PersonalPlaceStore personalStore = PersonalPlaceStore.get();
        PersonalPlaceStore.Entry home = personalStore.getHome(client);
        List<PersonalPlaceStore.Entry> favs = personalStore.getFavorites(client);
        List<PersonalPlaceStore.Entry> recents = personalStore.getRecents(client);

        if (q.isEmpty()) {
            // 空查询时置顶展示：一键回家 / 设家 -> 收藏夹 -> 最近去过 -> 附近车站与地名
            if (home != null) {
                this.searchMatches.add(new SearchItem(home, PERSONAL_HOME, 0));
            } else if (client != null && client.player != null) {
                this.searchMatches.add(new SearchItem(null, PERSONAL_SET_HOME, 0));
            }
            for (int i = 0; i < favs.size() && this.searchMatches.size() < 4; i++) {
                this.searchMatches.add(new SearchItem(favs.get(i), PERSONAL_FAV, 0));
            }
            for (int i = 0; i < recents.size() && this.searchMatches.size() < 6; i++) {
                PersonalPlaceStore.Entry r = recents.get(i);
                if (home != null && Math.hypot(r.x - home.x, r.z - home.z) <= 18.0) continue;
                boolean dupFav = false;
                for (PersonalPlaceStore.Entry f : favs) {
                    if (Math.hypot(r.x - f.x, r.z - f.z) <= 18.0) { dupFav = true; break; }
                }
                if (!dupFav) {
                    this.searchMatches.add(new SearchItem(r, PERSONAL_RECENT, 0));
                }
            }
        }

        List<SearchItem> candidates = new ArrayList<>();
        if (!q.isEmpty()) {
            if (home != null) {
                int hs = 99;
                for (String alias : new String[]{"家", "回家 " + home.name, "home", "自宅", I18n.tr("metronav.personal.home")}) {
                    if (PinyinMatcher.matches(alias, q)) {
                        int sc = PinyinMatcher.score(alias, q);
                        if (sc >= 0 && sc < hs) hs = sc;
                    }
                }
                int ns = PinyinMatcher.score(home.name, q);
                if (ns >= 0 && ns < hs) hs = ns;
                if (hs < 99) {
                    candidates.add(new SearchItem(home, PERSONAL_HOME, hs));
                }
            }
            for (PersonalPlaceStore.Entry f : favs) {
                int fs = PinyinMatcher.score(f.name, q);
                if (fs >= 0) {
                    candidates.add(new SearchItem(f, PERSONAL_FAV, fs));
                }
            }
            for (PersonalPlaceStore.Entry r : recents) {
                int rs = PinyinMatcher.score(r.name, q);
                if (rs >= 0) {
                    candidates.add(new SearchItem(r, PERSONAL_RECENT, rs));
                }
            }
        }
        if (this.index != null && !this.index.stations.isEmpty()) {
            for (RailwayIndex.StationNode st : this.index.stations.values()) {
                if (q.isEmpty()) {
                    candidates.add(new SearchItem(st, 0));
                } else {
                    int s = PinyinMatcher.score(st.name, q);
                    int rs = stationRouteMatchScore(st, q);
                    int best = (s >= 0 && rs >= 0) ? Math.min(s, rs) : (s >= 0 ? s : rs);
                    if (best >= 0) {
                        candidates.add(new SearchItem(st, best));
                    }
                }
            }
        }
        for (MapPlaceStore.Place pl : MapPlaceStore.get().all()) {
            if (q.isEmpty()) {
                candidates.add(new SearchItem(pl, 0));
            } else {
                int ps = PinyinMatcher.score(pl.name, q);
                if (ps >= 0) {
                    candidates.add(new SearchItem(pl, ps));
                }
            }
        }
        candidates.sort((a, b) -> {
            if (!q.isEmpty()) {
                if (a.matchScore != b.matchScore) return Integer.compare(a.matchScore, b.matchScore);
                int ka = a.personalKind == PERSONAL_HOME ? 0 : (a.personalKind == PERSONAL_FAV ? 1 : 2);
                int kb = b.personalKind == PERSONAL_HOME ? 0 : (b.personalKind == PERSONAL_FAV ? 1 : 2);
                if (ka != kb) return Integer.compare(ka, kb);
            }
            double da = Math.hypot(a.x() - px, a.z() - pz);
            double db = Math.hypot(b.x() - px, b.z() - pz);
            return Double.compare(da, db);
        });
        for (SearchItem item : candidates) {
            if (this.searchMatches.size() >= 7) break;
            this.searchMatches.add(item);
        }
    }

    private int stationRouteMatchScore(RailwayIndex.StationNode st, String q) {
        Set<Long> rIds = this.index.routesAtStation.get(st.id);
        if (rIds == null) return -1;
        int best = -1;
        for (Long rid : rIds) {
            RailwayIndex.RouteNode rn = this.index.routes.get(rid);
            if (rn != null) {
                int s1 = PinyinMatcher.score(NavText.lineName(rn.name, rn.express), q);
                int s2 = PinyinMatcher.score(rn.name, q);
                int s = (s1 >= 0 && s2 >= 0) ? Math.min(s1, s2) : (s1 >= 0 ? s1 : s2);
                if (s >= 0 && (best < 0 || s < best)) {
                    best = s;
                }
            }
        }
        return best;
    }

    private void selectSearchItem(SearchItem item) {
        if (item == null) return;
        if (item.personalKind == PERSONAL_SET_HOME) {
            Minecraft client = Minecraft.getInstance();
            if (client != null && client.player != null) {
                PersonalPlaceStore.get().setHome(client, I18n.tr("metronav.personal.my_home"),
                        client.player.getX(), client.player.getY(), client.player.getZ(), 0L);
                this.statusText = I18n.tr("metronav.map.status.home_set");
                updateSearchMatches();
            }
            return;
        }
        if (item.personal != null) {
            selectPersonalFromSearch(item.personal, item.personalKind == PERSONAL_HOME);
            return;
        }
        if (item.station != null) {
            selectStationFromSearch(item.station);
        } else if (item.place != null) {
            selectPlaceFromSearch(item.place);
        }
    }

    private void selectPersonalFromSearch(PersonalPlaceStore.Entry entry, boolean startImmediately) {
        if (entry == null) return;
        this.searchOpen = false;
        if (this.searchBox != null) {
            this.searchBox.setFocused(false);
        }
        this.setFocused(null);

        this.follow = false;
        this.targetCX = entry.x;
        this.targetCZ = entry.z;
        this.targetZoom = Math.max(this.targetZoom, 0.72);
        this.velX = 0.0;
        this.velZ = 0.0;
        clampView();

        Minecraft client = Minecraft.getInstance();
        this.destStationId = entry.stationId != 0L ? entry.stationId : null;
        this.previewStarted = false;
        if (client != null && client.player != null && client.level != null) {
            double ty = WalkPlanner.surfaceY(client.level, entry.x, entry.z, entry.y);
            this.destPos = new double[]{entry.x, ty, entry.z};
            double dist = Math.hypot(entry.x - client.player.getX(), entry.z - client.player.getZ());
            if (dist < 4.0) {
                this.previewPlan = null;
                this.statusText = I18n.tr("metronav.map.status.near_personal", entry.name);
                return;
            }
            this.previewPlan = RoutePlanner.planMixed(
                    this.index, client.level,
                    client.player.getX(), client.player.getY(), client.player.getZ(),
                    entry.x, ty, entry.z, MetroNavConfig.get()
            );
            if (this.previewPlan != null && !this.previewPlan.legs.isEmpty()) {
                this.previewPlan.destinationName = entry.name;
                if (startImmediately) {
                    startPreviewNavigation();
                } else {
                    this.statusText = I18n.tr("metronav.map.status.selected_plan",
                            entry.name, NavText.duration(this.previewPlan.estSeconds), NavText.distance(this.previewPlan.totalDistance));
                }
            } else {
                this.statusText = I18n.tr("metronav.map.status.located", entry.name);
            }
        } else {
            this.destPos = new double[]{entry.x, entry.y, entry.z};
            this.statusText = I18n.tr("metronav.map.status.located", entry.name);
        }
    }

    private void selectPlaceFromSearch(MapPlaceStore.Place pl) {
        if (pl == null) return;
        this.searchOpen = false;
        if (this.searchBox != null) {
            this.searchBox.setFocused(false);
        }
        this.setFocused(null);

        this.follow = false;
        this.targetCX = pl.x;
        this.targetCZ = pl.z;
        this.targetZoom = Math.max(this.targetZoom, 0.72);
        this.velX = 0.0;
        this.velZ = 0.0;
        clampView();

        Minecraft client = Minecraft.getInstance();
        this.destStationId = null;
        this.previewStarted = false;
        if (client != null && client.player != null && client.level != null) {
            double ty = WalkPlanner.surfaceY(client.level, pl.x, pl.z, client.player.getY());
            this.destPos = new double[]{pl.x, ty, pl.z};
            double dist = Math.hypot(pl.x - client.player.getX(), pl.z - client.player.getZ());
            if (dist < 4.0) {
                this.previewPlan = null;
                this.statusText = I18n.tr("metronav.map.status.near_place", pl.name);
                return;
            }
            this.previewPlan = RoutePlanner.planMixed(
                    this.index, client.level,
                    client.player.getX(), client.player.getY(), client.player.getZ(),
                    pl.x, ty, pl.z, MetroNavConfig.get()
            );
            if (this.previewPlan != null && !this.previewPlan.legs.isEmpty()) {
                this.previewPlan.destinationName = pl.name;
                this.statusText = I18n.tr("metronav.map.status.selected_place",
                        pl.name, NavText.duration(this.previewPlan.estSeconds), NavText.distance(this.previewPlan.totalDistance));
            } else {
                this.statusText = I18n.tr("metronav.map.status.located_place", pl.name);
            }
        } else {
            this.destPos = new double[]{pl.x, 64.0, pl.z};
            this.statusText = I18n.tr("metronav.map.status.located_place", pl.name);
        }
    }

    private void selectStationFromSearch(RailwayIndex.StationNode st) {
        if (st == null) return;
        this.searchOpen = false;
        if (this.searchBox != null) {
            this.searchBox.setFocused(false);
        }
        this.setFocused(null);

        // Smooth camera flight to selected station
        this.follow = false;
        this.targetCX = st.x;
        this.targetCZ = st.z;
        this.targetZoom = Math.max(this.targetZoom, 0.72);
        this.velX = 0.0;
        this.velZ = 0.0;
        clampView();

        // Compute mixed preview plan
        Minecraft client = Minecraft.getInstance();
        this.destStationId = st.id;
        this.destPos = new double[]{st.x, st.y, st.z};
        this.previewStarted = false;
        if (client != null && client.player != null && client.level != null) {
            double dist = Math.hypot(st.x - client.player.getX(), st.z - client.player.getZ());
            if (dist < 4.0) {
                this.previewPlan = null;
                this.statusText = I18n.tr("metronav.map.status.near_station", st.name);
                return;
            }
            this.previewPlan = RoutePlanner.planMixed(
                    this.index, client.level,
                    client.player.getX(), client.player.getY(), client.player.getZ(),
                    st.x, st.y, st.z, MetroNavConfig.get()
            );
            if (this.previewPlan != null && !this.previewPlan.legs.isEmpty()) {
                if (this.previewPlan.destinationName == null || this.previewPlan.destinationName.isEmpty()) {
                    this.previewPlan.destinationName = st.name;
                }
                this.statusText = I18n.tr("metronav.map.status.selected_plan",
                        st.name, NavText.duration(this.previewPlan.estSeconds), NavText.distance(this.previewPlan.totalDistance));
            } else {
                this.statusText = I18n.tr("metronav.map.status.located_no_route", st.name);
            }
        } else {
            this.statusText = I18n.tr("metronav.map.status.located", st.name);
        }
    }

    private void startPreviewNavigation() {
        RoutePlanner.Plan p = this.segmentPlan != null ? this.segmentPlan : this.previewPlan;
        if (p == null || p.unreachable || p.legs.isEmpty()) return;
        NavigationSession.get().startMixed(this.index, p);
        this.previewStarted = true;
        this.statusText = I18n.tr("metronav.map.status.started",
                p.destinationName != null ? p.destinationName : I18n.tr("metronav.common.destination"),
                NavText.duration(p.estSeconds), Math.round(p.totalDistance));
    }

    private void clearDestination() {
        this.destPos = null;
        this.destStationId = null;
        this.previewPlan = null;
        this.previewStarted = false;
        this.waypoints.clear();
        this.segmentPlan = null;
        this.segmentMode = false;
        NavigationSession.get().stop();
        this.statusText = I18n.tr("metronav.map.status.cleared");
    }

    private void manualRefresh() {
        Minecraft client = Minecraft.getInstance();
        MtrBridge.requestFullData();
        this.index = buildIndex();
        this.lastRouteCount = this.index.routes.size();
        rebuildLineEntries();
        this.mapCache.setIndex(this.index);
        if (client != null) {
            XaeroMapSource xaero = XaeroMapSource.detect(client);
            this.mapCache.setXaero(xaero);
            this.mapCache.update(client);
        }
        updateSearchMatches();
        this.statusText = I18n.tr("metronav.map.status.refreshed", this.index.stations.size(), this.lineEntries.size());
    }

    private void toggleFollowPlayer() {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) return;
        this.follow = !this.follow;
        this.targetCX = client.player.getX();
        this.targetCZ = client.player.getZ();
        if (this.targetZoom < 0.45) {
            this.targetZoom = 0.65;
        }
        this.velX = 0.0;
        this.velZ = 0.0;
        clampView();
        this.statusText = I18n.tr(this.follow ? "metronav.map.status.follow_on" : "metronav.map.status.follow_off");
    }

    @Override
    public void tick() {
        Minecraft client = Minecraft.getInstance();
        if (client != null) {
            if (this.follow && client.player != null) {
                this.targetCX = client.player.getX();
                this.targetCZ = client.player.getZ();
                this.velX = 0.0;
                this.velZ = 0.0;
            }
            if (client.level != null) {
                this.mapCache.updateRegion(client.level, (int) Math.floor(this.viewCX), (int) Math.floor(this.viewCZ));
                this.mapCache.update(client);
                MapPlaceStore.get().sync(client, false);
                int pc = MapPlaceStore.get().all().size();
                if (pc != this.lastPlaceCount) {
                    this.lastPlaceCount = pc;
                    updateSearchMatches();
                }
            }
        }
        clampView();
        if (++this.refreshTimer % 40 == 0 && MtrBridge.available()) {
            RailwayIndex built = buildIndex();
            if (built.routes.size() != this.lastRouteCount || built.stations.size() != this.index.stations.size()) {
                this.index = built;
                this.lastRouteCount = built.routes.size();
                rebuildLineEntries();
                this.mapCache.setIndex(built);
                updateSearchMatches();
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

    private void updateAnimations(int mouseX, int mouseY) {
        this.lastMouseX = mouseX;
        this.lastMouseY = mouseY;

        long now = System.nanoTime();
        double dt;
        if (this.lastFrameNano == 0L) {
            dt = 1.0 / 60.0;
        } else {
            dt = Math.max(0.001, Math.min(0.05, (now - this.lastFrameNano) * 1.0e-9));
        }
        this.lastFrameNano = now;
        this.animTime += dt;

        Minecraft client = Minecraft.getInstance();
        if (this.follow && client != null && client.player != null) {
            this.targetCX = client.player.getX();
            this.targetCZ = client.player.getZ();
            this.velX = 0.0;
            this.velZ = 0.0;
        } else if (!this.pressed && (Math.abs(this.velX) > 1.0e-3 || Math.abs(this.velZ) > 1.0e-3)) {
            this.targetCX += this.velX * dt;
            this.targetCZ += this.velZ * dt;
            double damping = Math.exp(-7.5 * dt);
            this.velX *= damping;
            this.velZ *= damping;
            if (Math.hypot(this.velX, this.velZ) < 0.4) {
                this.velX = 0.0;
                this.velZ = 0.0;
            }
            clampView();
        }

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
        double targetTilt = MetroNavConfig.get().map3dBuildings ? 1.0 : 0.0;
        if (Math.abs(targetTilt - this.mapTilt) < 1.0e-4) {
            this.mapTilt = targetTilt;
        } else {
            this.mapTilt += (targetTilt - this.mapTilt) * (1.0 - Math.exp(-10.0 * dt));
        }
    }

    private double tiltScaleY() {
        // 保持 1:1 真实地图比例，不纵向压扁底图；立体感由真 3D 视差建筑拉伸呈现
        return 1.0;
    }

    private double zoomZ() {
        return this.zoom * tiltScaleY();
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
        return (int) Math.round(mapCY() + (wz - this.viewCZ) * zoomZ());
    }

    // -------------------------------------------------------------------------
    // Main Render Pipeline
    // -------------------------------------------------------------------------

    @Override
    public void render(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        updateAnimations(mouseX, mouseY);
        super.render(ctx, mouseX, mouseY, delta);

        // Full-bleed adaptive map backdrop
        ctx.fill(0, TOP, this.width, this.height, NavTheme.mapBackdrop());

        int cx = mapCX();
        int cy = mapCY();

        RailwayIndex.StationNode hoveredStation = null;
        boolean pointerOverUi = isPointOverFloatingUi(mouseX, mouseY);

        ctx.enableScissor(0, TOP, this.width, this.height);
        try {
            double zZ = zoomZ();
            if (this.mapCache.hasRegionTiles()) {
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
                    double oz = cy + (rz0 - this.viewCZ) * zZ;
                    double oxEnd = cx + (rx0 + 512.0 - this.viewCX) * this.zoom;
                    double ozEnd = cy + (rz0 + 512.0 - this.viewCZ) * zZ;
                    drawFloatTextureQuad(mat, buf, tile.loc, ox, oz, oxEnd, ozEnd);
                }
                RenderSystem.disableBlend();
                XaeroLiveBridge.drawLiveRegions(ctx, this.viewCX, this.viewCZ, this.zoom, zZ, cx, cy, this.width, this.height, TOP);
                Map3DBuildings.render(ctx, this.viewCX, this.viewCZ, this.zoom, zZ, this.mapTilt, cx, cy, this.width, this.height, TOP);
                drawAllNetworkRoutes(ctx);
            } else if (XaeroLiveBridge.isLiveUsable()) {
                XaeroLiveBridge.drawLiveRegions(ctx, this.viewCX, this.viewCZ, this.zoom, zZ, cx, cy, this.width, this.height, TOP);
                Map3DBuildings.render(ctx, this.viewCX, this.viewCZ, this.zoom, zZ, this.mapTilt, cx, cy, this.width, this.height, TOP);
                drawAllNetworkRoutes(ctx);
            } else if (this.mapCache.ready()) {
                int rx0 = this.mapCache.regionX0();
                int rz0 = this.mapCache.regionZ0();
                int ts = this.mapCache.texSize();
                double ox = cx + (rx0 - this.viewCX) * this.zoom;
                double oz = cy + (rz0 - this.viewCZ) * zZ;
                double oxEnd = cx + (rx0 + (double) ts - this.viewCX) * this.zoom;
                double ozEnd = cy + (rz0 + (double) ts - this.viewCZ) * zZ;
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
                Map3DBuildings.render(ctx, this.viewCX, this.viewCZ, this.zoom, zZ, this.mapTilt, cx, cy, this.width, this.height, TOP);
                drawAllNetworkRoutes(ctx);
            } else {
                drawMapGrid(ctx);
                NavTheme.drawCenteredText(ctx, this.font, I18n.tr("metronav.map.loading"), cx, cy - 8, NavTheme.textPrimary());
            }

            // Active / Preview / Segment Routes
            if (this.previewPlan != null) {
                drawPlan(ctx);
            } else if (this.segmentPlan == null && NavigationSession.get().isActive()) {
                drawActiveSessionRoute(ctx);
            }
            drawSegmentPlan(ctx);
            drawWaypoints(ctx);

            final RailwayIndex.StationNode[] hoveredRef = new RailwayIndex.StationNode[1];
            final int hmx = pointerOverUi ? -9999 : mouseX;
            final int hmy = pointerOverUi ? -9999 : mouseY;
            ctx.drawManaged(() -> {
                drawPlaceLabels(ctx, hmx, hmy);
                hoveredRef[0] = drawStationsAndFindHover(ctx, hmx, hmy);
                drawDestination(ctx);
                drawPlayer(ctx);
            });
            hoveredStation = hoveredRef[0];
        } finally {
            ctx.disableScissor();
        }

        // Floating HUD Overlays (Apple Maps / Amap glass layers)
        drawRouteItineraryCard(ctx, mouseX, mouseY);
        drawTopFloatingControls(ctx, mouseX, mouseY, delta);

        // Top-Right Compass Rose
        Minecraft client = Minecraft.getInstance();
        float yaw = (client != null && client.player != null) ? client.player.getYRot() : 0.0f;
        NavTheme.drawCompassWidget(ctx, this.font, this.width - 22, 22, 14, yaw);

        // Collapsible Floating Line Legend & Filter Card
        if (this.lineFilterOpen) {
            drawLineFilterPanel(ctx, mouseX, mouseY);
        } else {
            this.rectFilterPanel = null;
            this.rectFilterResetBtn = null;
        }

        // Right-Side Floating Glass Control Dock (+/-/Locate/Overview/Theme/Close)
        drawRightControlDock(ctx, mouseX, mouseY);

        // Bottom-Right Dynamic Scale Bar
        NavTheme.drawScaleBar(ctx, this.font, this.width - 10, this.height - 6, this.zoom);

        // Bottom-Left Status & Cursor Coords Pill
        drawBottomStatusPill(ctx, mouseX, mouseY);

        // Search Autocomplete Dropdown drawn LAST on top of itinerary card
        if (shouldShowSearchDropdown()) {
            drawSearchDropdown(ctx, mouseX, mouseY);
        }

        // Inline Floating Admin Place Label Editor Popup
        if (this.placeEditorOpen) {
            drawPlaceEditorPopup(ctx, mouseX, mouseY, delta);
        } else {
            this.rectPlaceEditor = null;
        }

        // Hovered Station Detail Tooltip Card (only when cursor is on open map)
        if (hoveredStation != null && !pointerOverUi && !shouldShowSearchDropdown() && !this.placeEditorOpen) {
            drawHoveredStationCard(ctx, hoveredStation, mouseX, mouseY);
        }
    }

    private boolean shouldShowSearchDropdown() {
        return this.searchOpen && !this.searchMatches.isEmpty()
                && ((this.searchBox != null && this.searchBox.isFocused()) || (this.searchQuery != null && !this.searchQuery.isEmpty()));
    }

    private boolean isPointOverFloatingUi(int mx, int my) {
        // Top search bar + toolbar strip
        int sx = searchBarX();
        int sy = searchBarY();
        if (my >= sy - 2 && my <= sy + searchBarH() + 2 && mx >= sx - 2 && mx <= toolbarEndX() + 4) {
            return true;
        }
        // Search dropdown
        if (shouldShowSearchDropdown()) {
            int dy = sy + searchBarH() + 4;
            int dh = this.searchMatches.size() * 24 + 8;
            if (mx >= sx && mx <= sx + searchBarW() && my >= dy && my <= dy + dh) {
                return true;
            }
        }
        // Inline place editor popup
        if (this.placeEditorOpen && this.rectPlaceEditor != null && hitRect(this.rectPlaceEditor, mx, my)) {
            return true;
        }
        // Line filter panel
        if (this.rectFilterPanel != null && hitRect(this.rectFilterPanel, mx, my)) {
            return true;
        }
        // Left itinerary card
        if (this.rectItineraryCard != null && hitRect(this.rectItineraryCard, mx, my)) {
            return true;
        }
        // Right dock & compass
        if (mx >= dockX() - 4 && mx <= this.width - 4 && my >= 6 && my <= this.height - 4) {
            return true;
        }
        // Bottom-left status pill
        if (my >= this.height - 28 && mx <= this.width - 120) {
            return true;
        }
        return false;
    }

    private static boolean hitRect(int[] r, double mx, double my) {
        return r != null && mx >= r[0] && mx < r[0] + r[2] && my >= r[1] && my < r[1] + r[3];
    }

    // -------------------------------------------------------------------------
    // Floating Top Bar: Glass Search Bar + Utility Pills
    // -------------------------------------------------------------------------

    private boolean canEditPlaces() {
        return MapPlaceStore.get().canEdit(Minecraft.getInstance());
    }

    private int pillWidth(String lbl, int pad, int minW) {
        int tw = this.font != null ? this.font.width(lbl) : lbl.length() * 6;
        return Math.max(minW, tw + pad);
    }

    private int[] toolbarPillBounds(int index) {
        int x = toolbarStartX();
        int y = searchBarY();
        int h = searchBarH();
        int w0 = pillWidth(I18n.tr("metronav.map.btn.stations"), 24, 44);
        int filterCount = this.filteredLineKeys.size();
        String lineLbl = filterCount > 0 ? I18n.tr("metronav.map.btn.lines_count", filterCount) : I18n.tr("metronav.map.btn.lines");
        int w1 = pillWidth(lineLbl, 24, filterCount > 0 ? 54 : 44);
        int w2 = pillWidth(I18n.tr("metronav.map.btn.segment"), 24, 44);
        String modeLbl = I18n.tr(MetroNavConfig.get().driveMode ? "metronav.map.btn.drive" : "metronav.map.btn.walk");
        int w3 = pillWidth(modeLbl, 14, 44);
        boolean showPlaceBtn = canEditPlaces();
        int w4 = showPlaceBtn ? pillWidth(I18n.tr("metronav.map.btn.places"), 14, 44) : 0;
        int w5 = 24;
        int x1 = x + w0 + 4;
        int x2 = x1 + w1 + 4;
        int x3 = x2 + w2 + 4;
        int x4 = x3 + w3 + 4;
        int x5 = showPlaceBtn ? (x4 + w4 + 4) : x4;
        if (index == 0) return new int[]{x, y, w0, h};
        if (index == 1) return new int[]{x1, y, w1, h};
        if (index == 2) return new int[]{x2, y, w2, h};
        if (index == 3) return new int[]{x3, y, w3, h};
        if (index == 5) return showPlaceBtn ? new int[]{x4, y, w4, h} : null;
        return new int[]{x5, y, w5, h}; // index 4 = 刷新
    }

    private int toolbarEndX() {
        int[] r = toolbarPillBounds(4);
        return r[0] + r[2];
    }

    /** 自绘浅色模式无阴影输入框文字与占位符（消除原版 EditBox 强制 dropShadow 导致的浅底重影发虚）。 */
    private void renderCleanEditBox(GuiGraphics ctx, EditBox box, int x, int y, int maxW, String placeholder,
                                    int mouseX, int mouseY, float delta) {
        if (box == null) {
            return;
        }
        String val = box.getValue();
        boolean focused = box.isFocused();
        if (val == null || val.isEmpty()) {
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, placeholder, maxW), x, y, NavTheme.textMuted());
            if (focused && ((System.currentTimeMillis() / 480L) & 1L) == 0L) {
                ctx.fill(x, y - 1, x + 1, y + 9, NavTheme.textAccent());
            }
            return;
        }
        if (NavTheme.isLight()) {
            String shown = val;
            int cursor = Math.max(0, Math.min(box.getCursorPosition(), val.length()));
            while (this.font.width(shown) > maxW && shown.length() > 1) {
                shown = shown.substring(1);
                if (cursor > 0) {
                    cursor--;
                }
            }
            NavTheme.drawText(ctx, this.font, shown, x, y, NavTheme.textPrimary());
            if (focused && ((System.currentTimeMillis() / 480L) & 1L) == 0L) {
                int cx = x + this.font.width(shown.substring(0, Math.min(cursor, shown.length())));
                ctx.fill(cx, y - 1, cx + 1, y + 9, NavTheme.textAccent());
            }
        } else {
            box.setTextColor(NavTheme.textPrimary());
            box.render(ctx, mouseX, mouseY, delta);
        }
    }

    private void drawTopFloatingControls(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        // 1. Floating Glass Search Capsule
        int sx = searchBarX();
        int sy = searchBarY();
        int sw = searchBarW();
        int sh = searchBarH();
        boolean focused = this.searchBox != null && this.searchBox.isFocused();
        NavTheme.drawGlassPanel(ctx, sx, sy, sw, sh,
                focused ? NavTheme.borderBright() : NavTheme.borderSubtle(), 0);

        NavTheme.drawIconMagnifier(ctx, sx + 11, sy + 12,
                focused ? NavTheme.textAccent() : NavTheme.textMuted());

        if (this.searchBox != null) {
            int bx = sx + 22;
            int by = sy + 8;
            int bw = Math.max(60, sw - 40);
            this.searchBox.setX(bx);
            this.searchBox.setY(by);
            this.searchBox.setWidth(bw);
            renderCleanEditBox(ctx, this.searchBox, bx, by, bw, I18n.tr("metronav.map.search_placeholder"), mouseX, mouseY, delta);
        }

        // Clear X button inside search bar when non-empty
        if (this.searchQuery != null && !this.searchQuery.isEmpty()) {
            int cx = sx + sw - 16;
            int cy = sy + 5;
            boolean hovClear = mouseX >= cx - 2 && mouseX < cx + 14 && mouseY >= cy - 2 && mouseY < cy + 16;
            if (hovClear) {
                NavTheme.fillRoundedRect(ctx, cx - 1, cy, 14, 14, NavTheme.bgCardHover());
            }
            NavTheme.drawIconClose(ctx, cx + 5, cy + 7, hovClear ? NavTheme.textPrimary() : NavTheme.textMuted());
        }

        // 2. Utility Glass Pills (hide overflow gracefully if window extremely narrow)
        int maxPillRight = this.width - 42;

        // Pill 0: Station Directory (车站)
        int[] r0 = toolbarPillBounds(0);
        if (r0[0] + r0[2] <= maxPillRight) {
            boolean hov = hitRect(r0, mouseX, mouseY);
            NavTheme.drawGlassButton(ctx, this.font, r0[0], r0[1], r0[2], r0[3], "", hov, false, 0);
            int ic = hov ? NavTheme.textAccent() : NavTheme.textPrimary();
            NavTheme.drawIconList(ctx, r0[0] + 10, r0[1] + 12, ic);
            NavTheme.drawText(ctx, this.font, I18n.tr("metronav.map.btn.stations"), r0[0] + 19, r0[1] + 8, hov ? NavTheme.textPrimary() : NavTheme.textSecondary());
        }

        // Pill 1: Line Legend & Filter (线路)
        int[] r1 = toolbarPillBounds(1);
        if (r1[0] + r1[2] <= maxPillRight) {
            boolean hov = hitRect(r1, mouseX, mouseY);
            int fc = this.filteredLineKeys.size();
            boolean active = this.lineFilterOpen || fc > 0;
            String lbl = fc > 0 ? I18n.tr("metronav.map.btn.lines_count", fc) : I18n.tr("metronav.map.btn.lines");
            NavTheme.drawGlassButton(ctx, this.font, r1[0], r1[1], r1[2], r1[3], "", hov, active, NavTheme.SIGN_BLUE);
            int ic = active ? 0xFFFFFFFF : (hov ? NavTheme.textAccent() : NavTheme.textPrimary());
            NavTheme.drawIconLayers(ctx, r1[0] + 10, r1[1] + 12, ic);
            if (active) {
                NavTheme.drawTextOnColor(ctx, this.font, lbl, r1[0] + 18, r1[1] + 8, NavTheme.SIGN_BLUE);
            } else {
                NavTheme.drawText(ctx, this.font, lbl, r1[0] + 18, r1[1] + 8, hov ? NavTheme.textPrimary() : NavTheme.textSecondary());
            }
        }

        // Pill 2: Segment Mode (分段)
        int[] r2 = toolbarPillBounds(2);
        if (r2[0] + r2[2] <= maxPillRight) {
            boolean hov = hitRect(r2, mouseX, mouseY);
            NavTheme.drawGlassButton(ctx, this.font, r2[0], r2[1], r2[2], r2[3], "", hov, this.segmentMode, NavTheme.SIGN_AMBER);
            int ic = this.segmentMode ? NavTheme.idealTextColor(NavTheme.SIGN_AMBER) : (hov ? NavTheme.textAmber() : NavTheme.textPrimary());
            NavTheme.drawIconPin(ctx, r2[0] + 10, r2[1] + 12, ic);
            String segLbl = I18n.tr("metronav.map.btn.segment");
            if (this.segmentMode) {
                NavTheme.drawTextOnColor(ctx, this.font, segLbl, r2[0] + 18, r2[1] + 8, NavTheme.SIGN_AMBER);
            } else {
                NavTheme.drawText(ctx, this.font, segLbl, r2[0] + 18, r2[1] + 8, hov ? NavTheme.textPrimary() : NavTheme.textSecondary());
            }
        }

        // Pill 3: Drive Lane Mode Toggle (车道 / 步行)
        int[] r3 = toolbarPillBounds(3);
        if (r3[0] + r3[2] <= maxPillRight) {
            boolean hov = hitRect(r3, mouseX, mouseY);
            boolean drive = MetroNavConfig.get().driveMode;
            NavTheme.drawGlassButton(ctx, this.font, r3[0], r3[1], r3[2], r3[3],
                    I18n.tr(drive ? "metronav.map.btn.drive" : "metronav.map.btn.walk"), hov, drive, NavTheme.SIGN_GREEN);
        }

        // Pill 5 (Admin only): Place Label Edit Mode (地名)
        int[] r5 = toolbarPillBounds(5);
        if (r5 != null && r5[0] + r5[2] <= maxPillRight) {
            boolean hov = hitRect(r5, mouseX, mouseY);
            NavTheme.drawGlassButton(ctx, this.font, r5[0], r5[1], r5[2], r5[3],
                    I18n.tr("metronav.map.btn.places"), hov, this.placeEditMode, NavTheme.SIGN_BLUE);
        }

        // Pill 4: Refresh Icon Button
        int[] r4 = toolbarPillBounds(4);
        if (r4[0] + r4[2] <= maxPillRight) {
            boolean hov = hitRect(r4, mouseX, mouseY);
            NavTheme.drawGlassButton(ctx, this.font, r4[0], r4[1], r4[2], r4[3], "", hov, false, 0);
            NavTheme.drawIconRefresh(ctx, r4[0] + 12, r4[1] + 12, hov ? NavTheme.textAccent() : NavTheme.textPrimary());
        }
    }

    private void drawSearchDropdown(GuiGraphics ctx, int mouseX, int mouseY) {
        int sx = searchBarX();
        int sy = searchBarY() + searchBarH() + 4;
        int sw = Math.max(searchBarW(), 204);
        int rowH = 24;
        int maxRows = Math.min(this.searchMatches.size(), Math.max(2, (this.height - sy - 36) / rowH));
        int dh = maxRows * rowH + 8;

        NavTheme.drawGlassPanel(ctx, sx, sy, sw, dh, NavTheme.borderBright(), 0);

        Minecraft client = Minecraft.getInstance();
        double px = (client != null && client.player != null) ? client.player.getX() : this.viewCX;
        double pz = (client != null && client.player != null) ? client.player.getZ() : this.viewCZ;

        for (int i = 0; i < maxRows; i++) {
            SearchItem item = this.searchMatches.get(i);
            int ry = sy + 4 + i * rowH;
            boolean hov = mouseX >= sx + 3 && mouseX < sx + sw - 3 && mouseY >= ry && mouseY < ry + rowH;
            if (hov) {
                NavTheme.fillRoundedRect(ctx, sx + 4, ry + 1, sw - 8, rowH - 2, NavTheme.bgCardHover());
            }
            if (i > 0) {
                ctx.fill(sx + 10, ry, sx + sw - 10, ry + 1, NavTheme.divider());
            }

            if (item.personalKind != PERSONAL_NONE) {
                int dotCol = item.personalKind == PERSONAL_HOME ? 0xFFF59E0B
                        : (item.personalKind == PERSONAL_SET_HOME ? 0xFF10B981
                        : (item.personalKind == PERSONAL_FAV ? 0xFFFBBF24 : 0xFF38BDF8));
                ctx.fill(sx + 10, ry + 8, sx + 17, ry + 15, NavTheme.isLight() ? 0xFFFFFFFF : 0xFF0F172A);
                ctx.fill(sx + 11, ry + 9, sx + 16, ry + 14, dotCol);

                if (item.personalKind == PERSONAL_SET_HOME) {
                    NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.map.search_set_home"), sw - 30), sx + 22, ry + 4,
                            hov ? NavTheme.textAccent() : NavTheme.textPrimary());
                    NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, I18n.tr("metronav.map.search_set_home_sub"), sw - 30), sx + 22, ry + 14, NavTheme.textMuted());
                } else {
                    PersonalPlaceStore.Entry pe = item.personal;
                    double dist = Math.hypot(pe.x - px, pe.z - pz);
                    String distStr = NavText.distance(dist);
                    int dw = this.font.width(distStr);
                    String title = item.personalKind == PERSONAL_HOME ? I18n.tr("metronav.map.search_home_title", pe.name) : pe.name;
                    NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, title, sw - dw - 34),
                            sx + 22, ry + 4, hov ? NavTheme.textAccent() : NavTheme.textPrimary());
                    NavTheme.drawText(ctx, this.font, distStr, sx + sw - 8 - dw, ry + 4, NavTheme.textGreen());
                    String tag = I18n.tr(item.personalKind == PERSONAL_HOME ? "metronav.map.search_tag_home"
                            : (item.personalKind == PERSONAL_FAV ? "metronav.map.search_tag_fav" : "metronav.map.search_tag_recent"));
                    NavTheme.drawText(ctx, this.font,
                            NavTheme.truncate(this.font, tag + " · (" + Math.round(pe.x) + ", " + Math.round(pe.z) + ")", sw - 30),
                            sx + 22, ry + 14, NavTheme.textMuted());
                }
                continue;
            }

            if (item.place != null) {
                MapPlaceStore.Place pl = item.place;
                int plCol = NavTheme.opaque(pl.rgb());
                ctx.fill(sx + 10, ry + 8, sx + 17, ry + 15, NavTheme.isLight() ? 0xFFFFFFFF : 0xFF0F172A);
                ctx.fill(sx + 11, ry + 9, sx + 16, ry + 14, plCol);

                double dist = Math.hypot(pl.x - px, pl.z - pz);
                String distStr = NavText.distance(dist);
                int dw = this.font.width(distStr);

                String name = NavTheme.truncate(this.font, pl.name, sw - dw - 34);
                NavTheme.drawText(ctx, this.font, name, sx + 22, ry + 4,
                        hov ? NavTheme.textAccent() : NavTheme.textPrimary());
                NavTheme.drawText(ctx, this.font, distStr, sx + sw - 8 - dw, ry + 4, NavTheme.textGreen());
                String cat = MapPlaceStore.categoryName(pl.colorIndex);
                NavTheme.drawText(ctx, this.font,
                        NavTheme.truncate(this.font, I18n.tr("metronav.map.search_place_sub", cat, pl.x, pl.z), sw - 30),
                        sx + 22, ry + 14, NavTheme.textMuted());
                continue;
            }

            RailwayIndex.StationNode st = item.station;
            // Station colored ring dot
            int stCol = NavTheme.opaque(st.color);
            ctx.fill(sx + 10, ry + 8, sx + 17, ry + 15, NavTheme.isLight() ? 0xFFFFFFFF : 0xFF0F172A);
            ctx.fill(sx + 11, ry + 9, sx + 16, ry + 14, stCol);

            double dist = Math.hypot(st.x - px, st.z - pz);
            String distStr = NavText.distance(dist);
            int dw = this.font.width(distStr);

            // Station name (top line) & mini line color bars
            String name = NavTheme.truncate(this.font, st.name, sw - dw - 34);
            NavTheme.drawText(ctx, this.font, name, sx + 22, ry + 4,
                    hov ? NavTheme.textAccent() : NavTheme.textPrimary());
            NavTheme.drawText(ctx, this.font, distStr, sx + sw - 8 - dw, ry + 4, NavTheme.textGreen());

            // Line subtitle pills / color dots on bottom half of row
            List<LineEntry> stLines = getStationLineEntries(st.id);
            if (!stLines.isEmpty()) {
                int lx = sx + 22;
                int ly = ry + 14;
                int shown = 0;
                for (LineEntry le : stLines) {
                    if (shown >= 3) break;
                    ctx.fill(lx, ly + 1, lx + 4, ly + 5, NavTheme.opaque(le.color));
                    String shortLn = NavTheme.truncate(this.font, le.displayName, 44);
                    NavTheme.drawText(ctx, this.font, shortLn, lx + 6, ly - 1, NavTheme.textMuted());
                    lx += 10 + this.font.width(shortLn);
                    if (lx > sx + sw - 26) break;
                    shown++;
                }
            } else {
                NavTheme.drawText(ctx, this.font, I18n.tr("metronav.map.search_click_plan"), sx + 22, ry + 14, NavTheme.textMuted());
            }
        }
    }

    private List<LineEntry> getStationLineEntries(long stationId) {
        List<LineEntry> result = new ArrayList<>();
        Set<Long> rIds = this.index.routesAtStation.get(stationId);
        if (rIds == null || rIds.isEmpty()) return result;
        Set<String> seen = new HashSet<>();
        for (Long rid : rIds) {
            String key = this.routeIdToLineKey.get(rid);
            if (key != null && seen.add(key)) {
                for (LineEntry le : this.lineEntries) {
                    if (le.key.equals(key)) {
                        result.add(le);
                        break;
                    }
                }
            }
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // Collapsible Line Legend & Filter Panel
    // -------------------------------------------------------------------------

    private void drawLineFilterPanel(GuiGraphics ctx, int mouseX, int mouseY) {
        int panelW = Math.min(186, Math.max(146, this.width / 3));
        int panelX = dockX() - panelW - 8;
        int panelY = 40;
        int rowH = 20;
        int maxVisible = Math.max(3, Math.min(10, (this.height - panelY - 46 - 30) / rowH));
        int itemCount = this.lineEntries.size();
        int visibleRows = Math.min(Math.max(1, itemCount), maxVisible);
        int panelH = 30 + visibleRows * rowH + (itemCount > maxVisible ? 12 : 4);

        this.rectFilterPanel = new int[]{panelX, panelY, panelW, panelH};
        NavTheme.drawGlassPanel(ctx, panelX, panelY, panelW, panelH, NavTheme.borderBright(), NavTheme.SIGN_BLUE);

        String title = I18n.tr("metronav.map.filter.title", itemCount);
        NavTheme.drawText(ctx, this.font, title, panelX + 8, panelY + 9, NavTheme.textPrimary());

        // Reset "全部" pill button when filtering
        if (!this.filteredLineKeys.isEmpty()) {
            String allLbl = I18n.tr("metronav.map.filter.all");
            int rw = Math.max(36, this.font.width(allLbl) + 12);
            int rx = panelX + panelW - rw - 6;
            int ry = panelY + 6;
            this.rectFilterResetBtn = new int[]{rx, ry, rw, 15};
            boolean hov = hitRect(this.rectFilterResetBtn, mouseX, mouseY);
            NavTheme.drawGlassButton(ctx, this.font, rx, ry, rw, 15, allLbl, hov, true, NavTheme.SIGN_BLUE);
        } else {
            this.rectFilterResetBtn = null;
        }

        ctx.fill(panelX + 8, panelY + 24, panelX + panelW - 8, panelY + 25, NavTheme.divider());

        if (itemCount == 0) {
            NavTheme.drawText(ctx, this.font, I18n.tr("metronav.map.filter.empty"), panelX + 10, panelY + 32, NavTheme.textMuted());
            return;
        }

        int maxScroll = Math.max(0, itemCount - maxVisible);
        if (this.lineFilterScroll > maxScroll) this.lineFilterScroll = maxScroll;
        if (this.lineFilterScroll < 0) this.lineFilterScroll = 0;

        int listY = panelY + 28;
        for (int i = 0; i < visibleRows; i++) {
            int idx = this.lineFilterScroll + i;
            if (idx >= itemCount) break;
            LineEntry le = this.lineEntries.get(idx);
            int ry = listY + i * rowH;
            boolean selected = this.filteredLineKeys.contains(le.key);
            boolean hov = mouseX >= panelX + 4 && mouseX < panelX + panelW - 4 && mouseY >= ry && mouseY < ry + rowH;

            if (selected) {
                NavTheme.fillRoundedRect(ctx, panelX + 5, ry + 1, panelW - 10, rowH - 2,
                        NavTheme.withAlpha(le.color, NavTheme.isLight() ? 42 : 60));
            } else if (hov) {
                NavTheme.fillRoundedRect(ctx, panelX + 5, ry + 1, panelW - 10, rowH - 2, NavTheme.bgCardHover());
            }

            // Left active indicator bar
            int indCol = selected ? NavTheme.opaque(le.color) : (this.filteredLineKeys.isEmpty() ? NavTheme.opaque(le.color) : NavTheme.divider());
            ctx.fill(panelX + 8, ry + 4, panelX + 11, ry + rowH - 4, indCol);

            // Colored Line Pill Badge
            String pillLabel = NavTheme.truncate(this.font, le.displayName, panelW - 64);
            int pillAlpha = (this.filteredLineKeys.isEmpty() || selected) ? 255 : 120;
            NavTheme.drawPillBadge(ctx, this.font, pillLabel, panelX + 15, ry + 4, le.color, selected, pillAlpha);

            // Right station count
            String cntStr = I18n.tr("metronav.common.stops_short", le.stationIds.size());
            int cw = this.font.width(cntStr);
            NavTheme.drawText(ctx, this.font, cntStr, panelX + panelW - 8 - cw, ry + 6,
                    selected ? NavTheme.textPrimary() : NavTheme.textMuted());
        }

        if (itemCount > maxVisible) {
            String scrollHint = I18n.tr("metronav.map.filter.scroll",
                    this.lineFilterScroll + 1, Math.min(itemCount, this.lineFilterScroll + visibleRows), itemCount);
            NavTheme.drawCenteredText(ctx, this.font, scrollHint, panelX + panelW / 2, panelY + panelH - 11, NavTheme.textMuted());
        }
    }

    // -------------------------------------------------------------------------
    // Right-Side Floating Glass Control Dock
    // -------------------------------------------------------------------------

    private void drawRightControlDock(GuiGraphics ctx, int mouseX, int mouseY) {
        int bx = dockX();
        int bw = dockW();
        String tooltip = null;
        int tipY = 0;

        // 0. 3D Buildings Toggle Button (above Zoom capsule)
        int b3y = btn3dY();
        boolean hov3d = mouseX >= bx && mouseX < bx + bw && mouseY >= b3y && mouseY < b3y + 22;
        boolean on3d = MetroNavConfig.get().map3dBuildings;
        NavTheme.drawGlassButton(ctx, this.font, bx, b3y, bw, 22, "3D", hov3d, on3d, NavTheme.SIGN_BLUE);
        if (hov3d) {
            tooltip = I18n.tr(on3d ? "metronav.map.dock.3d_on" : "metronav.map.dock.3d_off");
            tipY = b3y + 3;
        }

        // 1. Unified Zoom [+ / -] Glass Capsule
        int zy = zoomGroupY();
        NavTheme.drawGlassPanel(ctx, bx, zy, bw, 47, NavTheme.borderSubtle(), 0);
        boolean hovPlus = mouseX >= bx && mouseX < bx + bw && mouseY >= zy && mouseY < zy + 23;
        boolean hovMinus = mouseX >= bx && mouseX < bx + bw && mouseY >= zy + 24 && mouseY < zy + 47;
        if (hovPlus) {
            NavTheme.fillRoundedRect(ctx, bx + 2, zy + 2, bw - 4, 20, NavTheme.bgButtonHover());
            tooltip = I18n.tr("metronav.map.dock.zoom_in");
            tipY = zy + 4;
        }
        if (hovMinus) {
            NavTheme.fillRoundedRect(ctx, bx + 2, zy + 25, bw - 4, 20, NavTheme.bgButtonHover());
            tooltip = I18n.tr("metronav.map.dock.zoom_out");
            tipY = zy + 27;
        }
        ctx.fill(bx + 4, zy + 23, bx + bw - 4, zy + 24, NavTheme.divider());
        NavTheme.drawIconPlus(ctx, bx + bw / 2, zy + 11, hovPlus ? NavTheme.textAccent() : NavTheme.textPrimary());
        NavTheme.drawIconMinus(ctx, bx + bw / 2, zy + 35, hovMinus ? NavTheme.textAccent() : NavTheme.textPrimary());

        // 2. Locate Player Button
        int ly = btnLocateY();
        boolean hovLoc = mouseX >= bx && mouseX < bx + bw && mouseY >= ly && mouseY < ly + 22;
        NavTheme.drawGlassButton(ctx, this.font, bx, ly, bw, 22, "", hovLoc, this.follow, NavTheme.SIGN_BLUE);
        NavTheme.drawIconLocate(ctx, bx + bw / 2, ly + 11,
                this.follow ? 0xFFFFFFFF : (hovLoc ? NavTheme.textAccent() : NavTheme.textPrimary()));
        if (hovLoc) { tooltip = I18n.tr(this.follow ? "metronav.map.dock.follow_on" : "metronav.map.dock.locate"); tipY = ly + 3; }

        // 3. Fit Overview Button
        int oy = btnOverviewY();
        boolean hovOv = mouseX >= bx && mouseX < bx + bw && mouseY >= oy && mouseY < oy + 22;
        NavTheme.drawGlassButton(ctx, this.font, bx, oy, bw, 22, "", hovOv, false, 0);
        NavTheme.drawIconOverview(ctx, bx + bw / 2, oy + 11, hovOv ? NavTheme.textAccent() : NavTheme.textPrimary());
        if (hovOv) { tooltip = I18n.tr("metronav.map.dock.overview"); tipY = oy + 3; }

        // 4. Dark / Light Theme Toggle Button
        int ty = btnThemeY();
        boolean hovTheme = mouseX >= bx && mouseX < bx + bw && mouseY >= ty && mouseY < ty + 22;
        boolean light = NavTheme.isLight();
        NavTheme.drawGlassButton(ctx, this.font, bx, ty, bw, 22, "", hovTheme, false, 0);
        NavTheme.drawIconTheme(ctx, bx + bw / 2, ty + 11, light,
                hovTheme ? NavTheme.textAmber() : (light ? 0xFF334155 : 0xFFFBBF24));
        if (hovTheme) { tooltip = I18n.tr(light ? "metronav.map.dock.theme_dark" : "metronav.map.dock.theme_light"); tipY = ty + 3; }

        // 4.5. Language Switcher Button
        int lgy = btnLangY();
        boolean hovLang = mouseX >= bx && mouseX < bx + bw && mouseY >= lgy && mouseY < lgy + 22;
        NavTheme.drawGlassButton(ctx, this.font, bx, lgy, bw, 22,
                I18n.shortBadge(), hovLang, I18n.isManualOverride(), NavTheme.SIGN_BLUE);
        if (hovLang) {
            tooltip = I18n.tr("metronav.lang.tooltip", I18n.currentModeDisplay());
            tipY = lgy + 3;
        }

        // 5. Close Map Button
        int cy = btnCloseY();
        boolean hovClose = mouseX >= bx && mouseX < bx + bw && mouseY >= cy && mouseY < cy + 22;
        NavTheme.drawGlassButton(ctx, this.font, bx, cy, bw, 22, "", hovClose, hovClose, NavTheme.SIGN_RED);
        NavTheme.drawIconClose(ctx, bx + bw / 2, cy + 11, hovClose ? 0xFFFFFFFF : NavTheme.textSecondary());
        if (hovClose) { tooltip = I18n.tr("metronav.map.dock.close"); tipY = cy + 3; }

        // Floating tooltip to the left of hovered dock button
        if (tooltip != null) {
            int tw = this.font.width(tooltip) + 12;
            int tx = bx - tw - 6;
            NavTheme.drawGlassPanel(ctx, tx, tipY, tw, 16, NavTheme.borderSubtle(), 0);
            NavTheme.drawText(ctx, this.font, tooltip, tx + 6, tipY + 4, NavTheme.textPrimary());
        }
    }

    // -------------------------------------------------------------------------
    // Metro Network & Route Rendering (with Line Filter Support)
    // -------------------------------------------------------------------------

    private void drawAllNetworkRoutes(GuiGraphics ctx) {
        if (this.index == null || this.index.routes.isEmpty()) {
            return;
        }
        boolean hasFilter = !this.filteredLineKeys.isEmpty();
        if (!hasFilter) {
            drawRoutePass(ctx, false, false, 0xBB, 2.2f);
        } else {
            // Pass 1: Dimmed non-selected lines
            drawRoutePass(ctx, true, false, 0x2A, 1.5f);
            // Pass 2: Crisp halo behind highlighted lines
            drawRouteHaloPass(ctx, 5.0f);
            // Pass 3: Bold vibrant selected lines
            drawRoutePass(ctx, true, true, 0xFF, 3.2f);
        }
    }

    private void drawRouteHaloPass(GuiGraphics ctx, float width) {
        Matrix4f mat = ctx.pose().last().pose();
        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        boolean started = false;
        Set<Long> drawnSegments = new HashSet<>();
        int haloCol = NavTheme.isLight() ? 0xCCFFFFFF : 0xCC09101C;
        for (RailwayIndex.RouteNode route : this.index.routes.values()) {
            String key = this.routeIdToLineKey.get(route.id);
            if (key == null || !this.filteredLineKeys.contains(key)) continue;
            started = emitRouteSegments(mat, buf, started, drawnSegments, route, haloCol, width);
        }
        flushColorBuffer(buf, started);
    }

    private void drawRoutePass(GuiGraphics ctx, boolean useFilter, boolean wantSelected, int alpha, float width) {
        Matrix4f mat = ctx.pose().last().pose();
        BufferBuilder buf = Tesselator.getInstance().getBuilder();
        boolean started = false;
        Set<Long> drawnSegments = new HashSet<>();
        for (RailwayIndex.RouteNode route : this.index.routes.values()) {
            if (useFilter) {
                String key = this.routeIdToLineKey.get(route.id);
                boolean sel = key != null && this.filteredLineKeys.contains(key);
                if (sel != wantSelected) continue;
            }
            int col = ((alpha & 0xFF) << 24) | (route.color & 0xFFFFFF);
            started = emitRouteSegments(mat, buf, started, drawnSegments, route, col, width);
        }
        flushColorBuffer(buf, started);
    }

    private boolean emitRouteSegments(
            Matrix4f mat, BufferBuilder buf, boolean started, Set<Long> drawnSegments,
            RailwayIndex.RouteNode route, int col, float width
    ) {
        List<Long> sids = route.stationIds;
        if (sids == null || sids.size() < 2) return started;
        for (int i = 0; i + 1 < sids.size(); i++) {
            long idA = sids.get(i);
            long idB = sids.get(i + 1);
            long segKey = (Math.min(idA, idB) * 31L) ^ Math.max(idA, idB) ^ ((long) (route.color & 0xFFFFFF) << 32);
            if (!drawnSegments.add(segKey)) continue;
            RailwayIndex.StationNode a = this.index.stations.get(idA);
            RailwayIndex.StationNode b = this.index.stations.get(idB);
            if (a != null && b != null) {
                started = appendWorldLineQuad(mat, buf, started, a.x, a.z, b.x, b.z, col, width);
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
                    started = appendWorldLineQuad(mat, buf, started, a.x, a.z, b.x, b.z, col, width);
                }
            }
        }
        return started;
    }

    private static void flushColorBuffer(BufferBuilder buf, boolean started) {
        if (!started) return;
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        BufferUploader.drawWithShader(buf.end());
        RenderSystem.disableBlend();
    }

    private void drawMapGrid(GuiGraphics ctx) {
        int stepWorld = this.zoom < 0.15 ? 1000 : (this.zoom < 0.35 ? 500 : (this.zoom < 0.7 ? 250 : 100));
        int gc = NavTheme.gridColor();
        int startX = ((int) Math.floor((this.viewCX - this.width / this.zoom) / stepWorld)) * stepWorld;
        int endX = ((int) Math.ceil((this.viewCX + this.width / this.zoom) / stepWorld)) * stepWorld;
        for (int wx = startX; wx <= endX; wx += stepWorld) {
            int x = sx(wx);
            if (x >= 0 && x < this.width) {
                ctx.fill(x, TOP, x + 1, this.height, gc);
            }
        }
        int startZ = ((int) Math.floor((this.viewCZ - this.height / zoomZ()) / stepWorld)) * stepWorld;
        int endZ = ((int) Math.ceil((this.viewCZ + this.height / zoomZ()) / stepWorld)) * stepWorld;
        for (int wz = startZ; wz <= endZ; wz += stepWorld) {
            int y = sy(wz);
            if (y >= TOP && y < this.height) {
                ctx.fill(0, y, this.width, y + 1, gc);
            }
        }
    }

    private void drawPlan(GuiGraphics ctx) {
        if (this.previewPlan == null) return;
        drawPlanObject(ctx, this.previewPlan);
    }

    private void drawPlanObject(GuiGraphics ctx, RoutePlanner.Plan plan) {
        if (plan == null || plan.legs == null) return;
        int halo = NavTheme.isLight() ? 0xDDFFFFFF : 0xCC0F172A;
        for (RoutePlanner.Leg leg : plan.legs) {
            int width = (leg.isMetro() || leg.isDrive()) ? 6 : 4;
            for (int i = 0; i + 1 < leg.points.size(); i++) {
                double[] a = leg.points.get(i);
                double[] b = leg.points.get(i + 1);
                drawWorldLine(ctx, a[0], a[2], b[0], b[2], halo, width);
            }
        }
        for (RoutePlanner.Leg leg : plan.legs) {
            int color = leg.isMetro() ? (0xFF000000 | leg.color) : (leg.isDrive() ? 0xFF10B981 : NavTheme.ACCENT_CYAN);
            int width = (leg.isMetro() || leg.isDrive()) ? 3 : 2;
            for (int i = 0; i + 1 < leg.points.size(); i++) {
                double[] a = leg.points.get(i);
                double[] b = leg.points.get(i + 1);
                if (leg.isMetro() || leg.isDrive()) {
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

        int halo = NavTheme.isLight() ? 0xDDFFFFFF : 0xCC0F172A;
        Minecraft client = Minecraft.getInstance();
        NavigationSession.Waypoint target = session.currentTarget();
        if (client != null && client.player != null && target != null) {
            double px = client.player.getX();
            double pz = client.player.getZ();
            int c = target.isMetro() ? NavTheme.opaque(target.lineColor) : (target.isDrive() ? 0xFF10B981 : NavTheme.ACCENT_CYAN);
            drawWorldLine(ctx, px, pz, target.x, target.z, halo, target.isDrive() ? 6 : 4);
            drawWorldLine(ctx, px, pz, target.x, target.z, c, target.isDrive() ? 3 : 2);
        }

        for (int i = 0; i + 1 < count; i++) {
            NavigationSession.Waypoint a = session.waypointAt(i);
            NavigationSession.Waypoint b = session.waypointAt(i + 1);
            if (a == null || b == null || a.legIndex != b.legIndex) continue;
            boolean passed = (i + 1) < cur;
            int baseCol = a.isMetro() ? NavTheme.opaque(a.lineColor) : (a.isDrive() ? 0xFF10B981 : NavTheme.ACCENT_CYAN);
            int col = passed ? NavTheme.withAlpha(baseCol, 100) : baseCol;
            if (!passed) {
                drawWorldLine(ctx, a.x, a.z, b.x, b.z, halo, (a.isMetro() || a.isDrive()) ? 6 : 4);
            }
            drawWorldLine(ctx, a.x, a.z, b.x, b.z, col, (a.isMetro() || a.isDrive()) ? 3 : 2);
        }
    }

    private void drawInterchangeDot(GuiGraphics ctx, int x, int y, int color) {
        if (x < -10 || y < TOP - 5 || x > this.width + 10 || y > this.height + 10) return;
        ctx.fill(x - 4, y - 4, x + 5, y + 5, 0xFF0F172A);
        ctx.fill(x - 3, y - 3, x + 4, y + 4, 0xFFFFFFFF);
        ctx.fill(x - 2, y - 2, x + 3, y + 3, color);
    }

    private void drawPlaceLabels(GuiGraphics ctx, int mouseX, int mouseY) {
        this.renderedPlaces.clear();
        this.hoveredPlace = null;
        List<MapPlaceStore.Place> list = MapPlaceStore.get().all();
        if (list.isEmpty()) {
            return;
        }
        int cx = mapCX();
        int cy = mapCY();
        double zZ = zoomZ();
        boolean light = NavTheme.isLight();
        List<int[]> occupied = new ArrayList<>();

        for (MapPlaceStore.Place pl : list) {
            int sx = (int) Math.round(cx + (pl.x - this.viewCX) * this.zoom);
            int sy = (int) Math.round(cy + (pl.z - this.viewCZ) * zZ);
            if (sx < -120 || sx > this.width + 120 || sy < TOP - 30 || sy > this.height + 30) {
                continue;
            }
            int tw = this.font.width(pl.name);
            int pw = tw + 15;
            int ph = 14;
            int px = sx - pw / 2;
            int py = sy - ph - 4;

            boolean hov = mouseX >= px - 2 && mouseX <= px + pw + 2 && mouseY >= py - 2 && mouseY <= sy + 4;
            boolean overlaps = false;
            if (!hov) {
                for (int[] r : occupied) {
                    if (px < r[0] + r[2] + 4 && px + pw + 4 > r[0] && py < r[1] + r[3] + 3 && py + ph + 3 > r[1]) {
                        overlaps = true;
                        break;
                    }
                }
            }
            int col = NavTheme.opaque(pl.rgb());
            // Pin dot at exact world coordinate
            ctx.fill(sx - 3, sy - 3, sx + 3, sy + 3, light ? 0xFFFFFFFF : 0xFF0F172A);
            ctx.fill(sx - 2, sy - 2, sx + 2, sy + 2, col);

            if (overlaps && !this.placeEditMode) {
                this.renderedPlaces.add(new RenderedPlace(pl, sx - 5, sy - 5, 10, 10));
                continue;
            }
            occupied.add(new int[]{px, py, pw, ph});

            int bg = hov
                    ? (light ? 0xF5FFFFFF : 0xF21E293B)
                    : (light ? 0xE6F8FAFC : 0xD80F172A);
            int border = (hov || this.placeEditMode) ? col : (light ? 0x6694A3B8 : 0x55475569);
            NavTheme.fillRoundedRect(ctx, px, py, pw, ph, bg);
            ctx.fill(px + 1, py, px + pw - 1, py + 1, border);
            ctx.fill(px + 1, py + ph - 1, px + pw - 1, py + ph, border);
            ctx.fill(px, py + 1, px + 1, py + ph - 1, border);
            ctx.fill(px + pw - 1, py + 1, px + pw, py + ph - 1, border);

            // Colored accent bar + crisp label
            ctx.fill(px + 3, py + 3, px + 6, py + ph - 3, col);
            int txtCol = light ? 0xFF0F172A : 0xFFF8FAFC;
            NavTheme.drawText(ctx, this.font, pl.name, px + 9, py + 3, txtCol);

            // Small downward pointer tick
            ctx.fill(sx - 1, py + ph, sx + 1, py + ph + 2, border);

            this.renderedPlaces.add(new RenderedPlace(pl, px, py, pw, ph + 6));
            if (hov) {
                this.hoveredPlace = pl;
            }
        }
    }

    private MapPlaceStore.Place findPlaceAtScreen(double mx, double my) {
        for (int i = this.renderedPlaces.size() - 1; i >= 0; i--) {
            RenderedPlace rp = this.renderedPlaces.get(i);
            if (mx >= rp.x - 2 && mx <= rp.x + rp.w + 2 && my >= rp.y - 2 && my <= rp.y + rp.h + 2) {
                return rp.place;
            }
        }
        return null;
    }

    private void openPlaceEditor(MapPlaceStore.Place existing, int worldX, int worldZ, double clickX, double clickY) {
        this.placeEditorOpen = true;
        this.placeEditId = existing != null ? existing.id : null;
        this.placeEditWorldX = existing != null ? existing.x : worldX;
        this.placeEditWorldZ = existing != null ? existing.z : worldZ;
        this.placeEditColor = existing != null ? existing.colorIndex : this.placeEditColor;

        int pw = 216;
        int ph = 104;
        int ex = (int) Math.round(clickX) + 12;
        int ey = (int) Math.round(clickY) - 24;
        if (ex + pw > this.width - 42) ex = (int) Math.round(clickX) - pw - 12;
        if (ex < 12) ex = 12;
        if (ey + ph > this.height - 32) ey = this.height - ph - 32;
        if (ey < 44) ey = 44;
        this.placeEditorScreenX = ex;
        this.placeEditorScreenY = ey;

        if (this.searchBox != null) {
            this.searchBox.setFocused(false);
            this.searchOpen = false;
        }
        this.placeEditText = existing != null ? existing.name : "";
        if (this.placeNameBox != null) {
            this.placeNameBox.setX(ex + 14);
            this.placeNameBox.setY(ey + 30);
            this.placeNameBox.setWidth(pw - 28);
            this.placeNameBox.setValue(this.placeEditText);
            this.placeNameBox.setFocused(true);
            this.setFocused(this.placeNameBox);
        }
    }

    private void closePlaceEditor() {
        this.placeEditorOpen = false;
        this.placeEditId = null;
        this.placeEditText = "";
        this.rectPlaceEditor = null;
        if (this.placeNameBox != null) {
            this.placeNameBox.setFocused(false);
        }
        this.setFocused(null);
    }

    private void submitPlaceEditor() {
        if (!this.placeEditorOpen || this.placeNameBox == null) {
            return;
        }
        String raw = this.placeNameBox.getValue();
        String saved = MapPlaceStore.get().savePlace(
                Minecraft.getInstance(),
                this.placeEditId,
                this.placeEditWorldX,
                this.placeEditWorldZ,
                this.placeEditColor,
                raw
        );
        if (saved == null) {
            this.statusText = I18n.tr("metronav.map.place.err_empty");
            return;
        }
        boolean synced = MapPlaceStore.get().isServerSynced();
        String syncTag = I18n.tr(synced ? "metronav.map.place.synced" : "metronav.map.place.saved_local");
        this.statusText = I18n.tr(this.placeEditId != null ? "metronav.map.place.updated" : "metronav.map.place.added",
                saved, this.placeEditWorldX, this.placeEditWorldZ, syncTag);
        this.lastPlaceCount = MapPlaceStore.get().all().size();
        updateSearchMatches();
        closePlaceEditor();
    }

    private void drawPlaceEditorPopup(GuiGraphics ctx, int mouseX, int mouseY, float delta) {
        int pw = 228;
        int ph = 104;
        int ex = this.placeEditorScreenX;
        int ey = this.placeEditorScreenY;
        this.rectPlaceEditor = new int[]{ex, ey, pw, ph};

        NavTheme.drawGlassPanel(ctx, ex, ey, pw, ph, NavTheme.borderBright(), 0);

        String title = I18n.tr(this.placeEditId != null ? "metronav.map.place.title_edit" : "metronav.map.place.title_add",
                this.placeEditWorldX, this.placeEditWorldZ);
        NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, title, pw - 22), ex + 10, ey + 9, NavTheme.textPrimary());

        // Input field box
        int ix = ex + 10;
        int iy = ey + 25;
        int iw = pw - 20;
        int ih = 20;
        NavTheme.fillRoundedRect(ctx, ix, iy, iw, ih, NavTheme.isLight() ? 0xFFF1F5F9 : 0xFF0B1220);
        ctx.fill(ix + 1, iy, ix + iw - 1, iy + 1, NavTheme.borderBright());
        ctx.fill(ix + 1, iy + ih - 1, ix + iw - 1, iy + ih, NavTheme.borderBright());
        if (this.placeNameBox != null) {
            this.placeNameBox.setX(ix + 5);
            this.placeNameBox.setY(iy + 6);
            this.placeNameBox.setWidth(iw - 10);
            renderCleanEditBox(ctx, this.placeNameBox, ix + 5, iy + 6, iw - 10, I18n.tr("metronav.map.place.input_hint"), mouseX, mouseY, delta);
        }

        // 5 Color category selector pills
        int cy = ey + 52;
        int cw = (pw - 20 - 16) / MapPlaceStore.PALETTE.length;
        for (int i = 0; i < MapPlaceStore.PALETTE.length; i++) {
            int cx = ex + 10 + i * (cw + 4);
            int[] cr = new int[]{cx, cy, cw, 18};
            this.rectPlaceColorBtns[i] = cr;
            boolean sel = this.placeEditColor == i;
            boolean hov = hitRect(cr, mouseX, mouseY);
            int col = MapPlaceStore.PALETTE[i];
            NavTheme.drawGlassButton(ctx, this.font, cx, cy, cw, 18,
                    MapPlaceStore.categoryName(i), hov, sel, col);
        }

        // Bottom action buttons: 保存 / 删除(编辑时) / 取消
        int by = ey + 77;
        int bh = 20;
        if (this.placeEditId != null) {
            this.rectPlaceSaveBtn = new int[]{ex + 10, by, 76, bh};
            this.rectPlaceDeleteBtn = new int[]{ex + 90, by, 62, bh};
            this.rectPlaceCancelBtn = new int[]{ex + 156, by, 62, bh};
            NavTheme.drawGlassButton(ctx, this.font, this.rectPlaceSaveBtn[0], by, 76, bh,
                    I18n.tr("metronav.map.place.btn_save"), hitRect(this.rectPlaceSaveBtn, mouseX, mouseY), true, NavTheme.SIGN_GREEN);
            NavTheme.drawGlassButton(ctx, this.font, this.rectPlaceDeleteBtn[0], by, 62, bh,
                    I18n.tr("metronav.map.place.btn_delete"), hitRect(this.rectPlaceDeleteBtn, mouseX, mouseY), true, NavTheme.SIGN_RED);
            NavTheme.drawGlassButton(ctx, this.font, this.rectPlaceCancelBtn[0], by, 62, bh,
                    I18n.tr("metronav.map.place.btn_cancel"), hitRect(this.rectPlaceCancelBtn, mouseX, mouseY), false, 0);
        } else {
            this.rectPlaceSaveBtn = new int[]{ex + 10, by, 132, bh};
            this.rectPlaceDeleteBtn = null;
            this.rectPlaceCancelBtn = new int[]{ex + 148, by, 70, bh};
            NavTheme.drawGlassButton(ctx, this.font, this.rectPlaceSaveBtn[0], by, 132, bh,
                    I18n.tr("metronav.map.place.btn_save_enter"), hitRect(this.rectPlaceSaveBtn, mouseX, mouseY), true, NavTheme.SIGN_GREEN);
            NavTheme.drawGlassButton(ctx, this.font, this.rectPlaceCancelBtn[0], by, 70, bh,
                    I18n.tr("metronav.map.place.btn_cancel"), hitRect(this.rectPlaceCancelBtn, mouseX, mouseY), false, 0);
        }
    }

    private RailwayIndex.StationNode drawStationsAndFindHover(GuiGraphics ctx, int mouseX, int mouseY) {
        int labeledCount = 0;
        boolean hasFilter = !this.filteredLineKeys.isEmpty();
        boolean showAllLabels = this.zoom >= 1.2;
        boolean showFilteredLabels = hasFilter && this.zoom >= 0.65;
        RailwayIndex.StationNode hovered = null;
        double bestHoverDist = 11.0;

        for (RailwayIndex.StationNode st : this.index.stations.values()) {
            int x = sx(st.x);
            int y = sy(st.z);
            if (x < -8 || y < TOP - 4 || x > this.width + 8 || y > this.height + 8) {
                continue;
            }
            boolean matchFilter = isStationMatchingFilter(st);
            double md = Math.hypot(mouseX - x, mouseY - y);
            boolean isHover = md < bestHoverDist && mouseY >= TOP;
            if (isHover) {
                bestHoverDist = md;
                hovered = st;
            }

            int alpha = (!hasFilter || matchFilter || isHover) ? 255 : 85;
            int stColor = NavTheme.withAlpha(st.color, alpha);
            int ringOuter = NavTheme.withAlpha(0x0F172A, Math.min(235, alpha));
            int ringInner = NavTheme.withAlpha(0xFFFFFF, alpha);

            Set<Long> routeIds = this.index.routesAtStation.get(st.id);
            boolean isTransferHub = routeIds != null && routeIds.size() >= 2;

            if (isHover) {
                ctx.fill(x - 6, y - 6, x + 7, y + 7, NavTheme.withAlpha(NavTheme.ACCENT_CYAN, 170));
            }
            if (isTransferHub || (hasFilter && matchFilter)) {
                ctx.fill(x - 4, y - 4, x + 5, y + 5, ringOuter);
                ctx.fill(x - 3, y - 3, x + 4, y + 4, ringInner);
                ctx.fill(x - 2, y - 2, x + 3, y + 3, stColor);
            } else {
                ctx.fill(x - 3, y - 3, x + 4, y + 4, ringOuter);
                ctx.fill(x - 2, y - 2, x + 3, y + 3, stColor);
            }

            boolean shouldLabel = (showAllLabels && (!hasFilter || matchFilter)) || (showFilteredLabels && matchFilter);
            if (shouldLabel && labeledCount < 85) {
                int lw = this.font.width(st.name);
                int lx = x + 6;
                int ly = y - 5;
                int tagBg = NavTheme.isLight() ? 0xD8FFFFFF : 0xB80F172A;
                NavTheme.fillRoundedRect(ctx, lx - 3, ly - 1, lw + 6, 11, tagBg);
                NavTheme.drawText(ctx, this.font, st.name, lx, ly,
                        isHover ? NavTheme.textAccent() : NavTheme.textPrimary());
                labeledCount++;
            }
        }
        return hovered;
    }

    private void drawDestination(GuiGraphics ctx) {
        double dx;
        double dz;
        String label = I18n.tr("metronav.common.destination");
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
        int dpr = 6 + (int) Math.round(destPulse * 8.0);
        int dpa = (int) Math.round((1.0 - destPulse) * 130.0);
        if (dpa > 8) {
            ctx.fill(x - dpr, y - dpr, x + dpr + 1, y + dpr + 1, (dpa << 24) | 0xEF4444);
        }
        ctx.fill(x - 6, y - 6, x + 7, y + 7, 0x66EF4444);
        ctx.fill(x - 1, y - 10, x + 2, y + 10, 0xFFEF4444);
        ctx.fill(x - 10, y - 1, x + 10, y + 2, 0xFFEF4444);
        ctx.fill(x - 4, y - 4, x + 5, y + 5, 0xFFFFFFFF);
        ctx.fill(x - 2, y - 2, x + 3, y + 3, 0xFFDC2626);

        String tag = I18n.tr("metronav.map.dest.tag", label);
        int tw = this.font.width(tag);
        int px = x + 9;
        int py = y - 15;
        NavTheme.fillGlossyRoundedRect(ctx, px, py, tw + 12, 15, 0xDC2626);
        ctx.drawString(this.font, tag, px + 6, py + 4, 0xFFFFFFFF, true);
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
        int ppr = 7 + (int) Math.round(playerPulse * 8.0);
        int ppa = (int) Math.round((1.0 - playerPulse) * 120.0);
        if (ppa > 8) {
            ctx.fill(x - ppr, y - ppr, x + ppr + 1, y + ppr + 1, (ppa << 24) | 0x38BDF8);
        }
        ctx.fill(x - 7, y - 7, x + 8, y + 8, 0x4438BDF8);
        ctx.fill(x - 5, y - 5, x + 6, y + 6, 0xFFFFFFFF);
        ctx.fill(x - 3, y - 3, x + 4, y + 4, 0xFF2563EB);
        ctx.fill(x - 1, y - 1, x + 2, y + 2, NavTheme.ACCENT_CYAN);
    }

    // -------------------------------------------------------------------------
    // Floating Left Route Itinerary Card (with Inline Start/Stop/Clear Controls)
    // -------------------------------------------------------------------------

    private void drawRouteItineraryCard(GuiGraphics ctx, int mouseX, int mouseY) {
        RoutePlanner.Plan activePlan = this.segmentPlan != null ? this.segmentPlan : this.previewPlan;
        NavigationSession session = NavigationSession.get();
        boolean sessionActive = session.isActive();

        if (activePlan == null && !sessionActive) {
            this.rectItineraryCard = null;
            this.rectStartBtn = null;
            this.rectFavBtn = null;
            this.rectHomeBtn = null;
            this.rectClearBtn = null;
            return;
        }

        int cardX = 10;
        int cardY = 40;
        int cardW = Math.min(222, Math.max(174, this.width / 3));

        Minecraft client = Minecraft.getInstance();
        double px = (client != null && client.player != null) ? client.player.getX() : 0.0;
        double py = (client != null && client.player != null) ? client.player.getY() : 0.0;
        double pz = (client != null && client.player != null) ? client.player.getZ() : 0.0;

        if (activePlan != null && !activePlan.legs.isEmpty()) {
            int actionRowH = 26;
            int maxLegs = Math.min(activePlan.legs.size(), Math.max(2, (this.height - cardY - 124 - actionRowH) / 22));
            int extraLive = (sessionActive && this.previewStarted) ? 26 : 0;
            int cardH = 62 + maxLegs * 22 + (activePlan.legs.size() > maxLegs ? 13 : 0) + extraLive + actionRowH;
            cardH = Math.min(cardH, this.height - cardY - 32);

            this.rectItineraryCard = new int[]{cardX, cardY, cardW, cardH};
            boolean isLive = sessionActive && (this.previewStarted || this.previewPlan == null);
            int accentCol = isLive ? NavTheme.SIGN_GREEN : (this.segmentMode ? NavTheme.SIGN_AMBER : NavTheme.SIGN_BLUE);
            NavTheme.drawGlassPanel(ctx, cardX, cardY, cardW, cardH, NavTheme.borderBright(), accentCol);

            String statusBadge = I18n.tr(isLive ? "metronav.map.card.live" : (this.segmentMode ? "metronav.map.card.segment" : "metronav.map.card.preview"));
            int bw = NavTheme.drawPillBadge(ctx, this.font, statusBadge, cardX + 8, cardY + 8, accentCol);

            String destTitle = activePlan.destinationName != null && !activePlan.destinationName.isEmpty()
                    ? activePlan.destinationName : (sessionActive ? session.destinationName() : I18n.tr("metronav.common.target_point"));
            NavTheme.drawText(ctx, this.font,
                    NavTheme.truncate(this.font, destTitle, cardW - bw - 20),
                    cardX + 12 + bw, cardY + 10, NavTheme.textPrimary());

            double remSec = isLive ? session.remainingSeconds(px, py, pz) : activePlan.estSeconds;
            double remDist = isLive ? session.remainingDistance(px, pz) : activePlan.totalDistance;
            int transfers = Math.max(0, countMetroLegs(activePlan) - 1);
            String kpiLine1 = I18n.tr("metronav.map.card.kpi1", NavText.duration(remSec), NavTheme.formatEtaClock(remSec));
            String xferText = transfers == 0 ? I18n.tr("metronav.common.direct") : I18n.tr("metronav.common.transfers", transfers);
            String kpiLine2 = I18n.tr("metronav.map.card.kpi2", NavText.distance(remDist), xferText);
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, kpiLine1, cardW - 16), cardX + 8, cardY + 25, NavTheme.textGreen());
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, kpiLine2, cardW - 16), cardX + 8, cardY + 37, NavTheme.textSecondary());

            ctx.fill(cardX + 8, cardY + 49, cardX + cardW - 8, cardY + 50, NavTheme.divider());

            int ly = cardY + 54;
            for (int i = 0; i < maxLegs; i++) {
                RoutePlanner.Leg leg = activePlan.legs.get(i);
                int legCol = leg.isMetro() ? NavTheme.opaque(leg.color) : (leg.isDrive() ? 0xFF10B981 : NavTheme.ACCENT_CYAN);
                ctx.fill(cardX + 11, ly + 1, cardX + 14, ly + 19, legCol);
                ctx.fill(cardX + 10, ly + 2, cardX + 15, ly + 7, 0xFFFFFFFF);

                if (leg.isMetro()) {
                    String lName = NavText.lineName(leg.name, leg.express);
                    int pw = NavTheme.drawPillBadge(ctx, this.font, lName, cardX + 19, ly, leg.color);
                    int stops = Math.max(1, leg.points.size() - 1);
                    String s0 = leg.stationNames.isEmpty() ? I18n.tr("metronav.common.origin") : leg.stationNames.get(0);
                    String s1 = leg.stationNames.size() < 2 ? I18n.tr("metronav.common.end") : leg.stationNames.get(leg.stationNames.size() - 1);
                    String desc = s0 + " -> " + s1;
                    NavTheme.drawText(ctx, this.font,
                            NavTheme.truncate(this.font, desc, cardW - pw - 28),
                            cardX + 23 + pw, ly + 2, NavTheme.textPrimary());
                    NavTheme.drawText(ctx, this.font,
                            I18n.tr("metronav.common.ride_stops", stops, Math.round(leg.distance)),
                            cardX + 20, ly + 12, NavTheme.textMuted());
                } else if (leg.isDrive()) {
                    int pw = NavTheme.drawPillBadge(ctx, this.font, I18n.tr("metronav.common.drive"), cardX + 19, ly, 0x10B981);
                    String dDesc = I18n.tr("metronav.map.card.drive_desc", Math.round(leg.distance));
                    NavTheme.drawText(ctx, this.font,
                            NavTheme.truncate(this.font, dDesc, cardW - pw - 28),
                            cardX + 23 + pw, ly + 2, NavTheme.textPrimary());
                } else {
                    int pw = NavTheme.drawPillBadge(ctx, this.font, I18n.tr("metronav.common.walk"), cardX + 19, ly, 0x0284C7);
                    String wDesc = (leg.name != null && !leg.name.isEmpty() ? leg.name : I18n.tr("metronav.map.card.walk_access"))
                            + " · " + Math.round(leg.distance) + "m";
                    NavTheme.drawText(ctx, this.font,
                            NavTheme.truncate(this.font, wDesc, cardW - pw - 28),
                            cardX + 23 + pw, ly + 2, NavTheme.textSecondary());
                }
                ly += 22;
            }
            if (activePlan.legs.size() > maxLegs) {
                NavTheme.drawText(ctx, this.font,
                        I18n.tr("metronav.map.card.more_legs", activePlan.legs.size() - maxLegs),
                        cardX + 18, ly, NavTheme.textMuted());
                ly += 13;
            }

            if (isLive) {
                NavReadout ro = NavReadout.of(session, px, py, pz);
                if (ro != null && ly + 22 <= cardY + cardH - actionRowH) {
                    ctx.fill(cardX + 8, ly + 1, cardX + cardW - 8, ly + 2, NavTheme.divider());
                    NavTheme.drawText(ctx, this.font,
                            NavTheme.truncate(this.font, I18n.tr("metronav.map.card.current", ro.instruction), cardW - 16),
                            cardX + 8, ly + 5, NavTheme.textAmber());
                    NavTheme.drawProgressBar(ctx, cardX + 8, ly + 17, cardW - 16, 4, ro.progress, ro.lineColor);
                }
            }

            // Bottom Action Buttons inside card: [开始/停止导航] [收藏] [设家] [清除]
            int btnY = cardY + cardH - 22;
            boolean isFav = this.destPos != null && PersonalPlaceStore.get().isFavorite(
                    client, activePlan.destinationName, this.destPos[0], this.destPos[2]);
            String favLbl = I18n.tr(isFav ? "metronav.map.card.btn_saved" : "metronav.map.card.btn_save");
            String homeLbl = I18n.tr("metronav.map.card.btn_home");
            String clearLbl = I18n.tr("metronav.map.card.btn_clear");
            int favW = Math.max(32, this.font.width(favLbl) + 8);
            int homeW = Math.max(32, this.font.width(homeLbl) + 8);
            int clearW = Math.max(32, this.font.width(clearLbl) + 8);
            int gap = 4;
            int mainW = Math.max(44, cardW - 16 - favW - homeW - clearW - gap * 3);
            int xStart = cardX + 8;
            int xFav = xStart + mainW + gap;
            int xHome = xFav + favW + gap;
            int xClear = xHome + homeW + gap;
            this.rectStartBtn = new int[]{xStart, btnY, mainW, 17};
            this.rectFavBtn = new int[]{xFav, btnY, favW, 17};
            this.rectHomeBtn = new int[]{xHome, btnY, homeW, 17};
            this.rectClearBtn = new int[]{xClear, btnY, clearW, 17};

            boolean hovMain = hitRect(this.rectStartBtn, mouseX, mouseY);
            boolean hovFav = hitRect(this.rectFavBtn, mouseX, mouseY);
            boolean hovHome = hitRect(this.rectHomeBtn, mouseX, mouseY);
            boolean hovClear = hitRect(this.rectClearBtn, mouseX, mouseY);
            if (!isLive) {
                NavTheme.drawGlassButton(ctx, this.font, xStart, btnY, mainW, 17,
                        I18n.tr("metronav.map.card.btn_start"), hovMain, true, NavTheme.SIGN_GREEN);
            } else {
                NavTheme.drawGlassButton(ctx, this.font, xStart, btnY, mainW, 17,
                        I18n.tr("metronav.map.card.btn_stop"), hovMain, true, NavTheme.SIGN_RED);
            }
            NavTheme.drawGlassButton(ctx, this.font, xFav, btnY, favW, 17,
                    favLbl, hovFav, isFav, NavTheme.SIGN_AMBER);
            NavTheme.drawGlassButton(ctx, this.font, xHome, btnY, homeW, 17,
                    homeLbl, hovHome, false, 0);
            NavTheme.drawGlassButton(ctx, this.font, xClear, btnY, clearW, 17,
                    clearLbl, hovClear, false, 0);
        } else if (sessionActive) {
            NavReadout ro = NavReadout.of(session, px, py, pz);
            if (ro == null) {
                this.rectItineraryCard = null;
                this.rectStartBtn = null;
                this.rectFavBtn = null;
                this.rectHomeBtn = null;
                this.rectClearBtn = null;
                return;
            }
            int cardH = 104;
            this.rectItineraryCard = new int[]{cardX, cardY, cardW, cardH};
            NavTheme.drawGlassPanel(ctx, cardX, cardY, cardW, cardH, NavTheme.borderBright(), NavTheme.SIGN_GREEN);

            int bw = NavTheme.drawPillBadge(ctx, this.font, I18n.tr("metronav.map.card.live"), cardX + 8, cardY + 8, NavTheme.SIGN_GREEN);
            NavTheme.drawText(ctx, this.font,
                    NavTheme.truncate(this.font, session.destinationName(), cardW - bw - 20),
                    cardX + 12 + bw, cardY + 10, NavTheme.textPrimary());

            double remSec = session.remainingSeconds(px, py, pz);
            String etaLine = I18n.tr("metronav.map.card.live_eta", NavText.duration(remSec), NavTheme.formatEtaClock(remSec), ro.distanceLabel);
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, etaLine, cardW - 16),
                    cardX + 8, cardY + 26, NavTheme.textGreen());
            NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, ro.instruction, cardW - 16),
                    cardX + 8, cardY + 40, NavTheme.textPrimary());
            if (ro.nextLabel != null && !ro.nextLabel.isEmpty()) {
                NavTheme.drawText(ctx, this.font, NavTheme.truncate(this.font, ro.nextLabel, cardW - 16),
                        cardX + 8, cardY + 53, NavTheme.textSecondary());
            }
            NavTheme.drawProgressBar(ctx, cardX + 8, cardY + 68, cardW - 16, 4, ro.progress, ro.lineColor);

            int btnY = cardY + cardH - 22;
            this.rectStartBtn = new int[]{cardX + 8, btnY, cardW - 16, 17};
            this.rectClearBtn = null;
            boolean hovStop = hitRect(this.rectStartBtn, mouseX, mouseY);
            NavTheme.drawGlassButton(ctx, this.font, cardX + 8, btnY, cardW - 16, 17,
                    I18n.tr("metronav.map.card.btn_stop"), hovStop, true, NavTheme.SIGN_RED);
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
        double worldMouseZ = this.viewCZ + (mouseY - mapCY()) / zoomZ();
        String coordStr = String.format(Locale.ROOT, "(%d, %d)", Math.round(worldMouseX), Math.round(worldMouseZ));
        String syncHint = ServerMapSync.get().getSyncHint();
        String syncTag = (syncHint != null && !syncHint.isEmpty()) ? (syncHint + " | ") : "";
        String filterTag = this.filteredLineKeys.isEmpty() ? "" : I18n.tr("metronav.map.bottom.filter_tag", this.filteredLineKeys.size());
        String msg = (this.statusText == null || this.statusText.isEmpty())
                ? I18n.tr("metronav.map.bottom.default_hint")
                : this.statusText;
        String full = syncTag + filterTag + msg + " | " + coordStr;
        String trimmed = NavTheme.truncate(this.font, full, Math.max(120, this.width - 155));
        int tw = this.font.width(trimmed);
        int pillW = tw + 16;
        int pillH = 20;
        int x0 = 10;
        int y0 = this.height - pillH - 6;
        NavTheme.drawGlassPanel(ctx, x0, y0, pillW, pillH, NavTheme.borderSubtle(), 0);
        NavTheme.drawText(ctx, this.font, trimmed, x0 + 8, y0 + 6, NavTheme.textPrimary());
    }

    private void drawHoveredStationCard(GuiGraphics ctx, RailwayIndex.StationNode st, int mouseX, int mouseY) {
        Minecraft client = Minecraft.getInstance();
        double dist = 0.0;
        if (client != null && client.player != null) {
            dist = Math.hypot(st.x - client.player.getX(), st.z - client.player.getZ());
        }
        List<LineEntry> stationLines = getStationLineEntries(st.id);

        int cardW = 172;
        int cardH = stationLines.isEmpty() ? 44 : 60;
        int cx = mouseX + 14;
        int cy = mouseY - 12;
        if (cx + cardW > this.width - 40) cx = mouseX - cardW - 10;
        if (cy + cardH > this.height - 28) cy = this.height - cardH - 28;
        if (cy < 40) cy = 40;

        NavTheme.drawGlassPanel(ctx, cx, cy, cardW, cardH, NavTheme.borderBright(), st.color);

        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, st.name, cardW - 16),
                cx + 8, cy + 8, NavTheme.textPrimary());
        NavTheme.drawText(ctx, this.font,
                NavTheme.truncate(this.font, I18n.tr("metronav.map.hover.dist_nav", NavText.distance(dist)), cardW - 16),
                cx + 8, cy + 20, NavTheme.textGreen());

        if (!stationLines.isEmpty()) {
            int px = cx + 8;
            int py = cy + 35;
            int maxShow = Math.min(3, stationLines.size());
            for (int i = 0; i < maxShow; i++) {
                LineEntry le = stationLines.get(i);
                String ln = NavTheme.truncate(this.font, le.displayName, 46);
                int w = NavTheme.drawPillBadge(ctx, this.font, ln, px, py, le.color);
                px += w + 4;
                if (px > cx + cardW - 22) break;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Geometry & Quad Rendering Helpers (v20 zero-seam + Liang-Barsky clipped)
    // -------------------------------------------------------------------------

    private void drawFloatTextureQuad(
            Matrix4f mat, BufferBuilder buf, ResourceLocation loc,
            double ox, double oz, double oxEnd, double ozEnd
    ) {
        if (oxEnd <= 0.0 || ox >= this.width || ozEnd <= TOP || oz >= this.height) {
            return;
        }
        double x0 = Math.max(0.0, ox);
        double x1 = Math.min(this.width, oxEnd);
        double y0 = Math.max(TOP, oz);
        double y1 = Math.min(this.height, ozEnd);
        if (x1 <= x0 || y1 <= y0) return;
        double w = oxEnd - ox;
        double h = ozEnd - oz;
        if (w <= 0.0 || h <= 0.0) return;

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
            Matrix4f mat, BufferBuilder buf,
            float x0, float y0, float x1, float y1, float halfW,
            int r, int g, int b, int a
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
            Matrix4f mat, BufferBuilder buf, boolean started,
            double x0, double z0, double x1, double z1, int color, float size
    ) {
        double sx0 = mapCX() + (x0 - this.viewCX) * this.zoom;
        double sy0 = mapCY() + (z0 - this.viewCZ) * zoomZ();
        double sx1 = mapCX() + (x1 - this.viewCX) * this.zoom;
        double sy1 = mapCY() + (z1 - this.viewCZ) * zoomZ();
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
            flushColorBuffer(buf, true);
        }
    }

    // -------------------------------------------------------------------------
    // Input Handling (Search, Dropdown, Filter Panel, Dock, Itinerary, Map)
    // -------------------------------------------------------------------------

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (this.placeEditorOpen && this.placeNameBox != null) {
            if (keyCode == 256) {
                closePlaceEditor();
                return true;
            }
            if (keyCode == 257 || keyCode == 335) {
                submitPlaceEditor();
                return true;
            }
            if (this.placeNameBox.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            return true;
        }
        if (this.searchBox != null && this.searchBox.isFocused()) {
            // ESC unfocuses search bar first instead of closing map
            if (keyCode == 256) {
                this.searchOpen = false;
                this.searchBox.setFocused(false);
                this.setFocused(null);
                return true;
            }
            // ENTER picks top search result immediately
            if ((keyCode == 257 || keyCode == 335) && !this.searchMatches.isEmpty()) {
                selectSearchItem(this.searchMatches.get(0));
                return true;
            }
            if (this.searchBox.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            // Consume letter keys while typing so 'E'/'N' won't accidentally close the screen
            return true;
        }
        if (keyCode == 256 && this.placeEditMode) {
            this.placeEditMode = false;
            this.statusText = I18n.tr("metronav.map.status.exit_place_mode");
            return true;
        }
        if (keyCode == 256 && this.lineFilterOpen) {
            this.lineFilterOpen = false;
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (this.placeEditorOpen && this.placeNameBox != null) {
            return this.placeNameBox.charTyped(codePoint, modifiers);
        }
        if (this.searchBox != null && this.searchBox.isFocused()) {
            return this.searchBox.charTyped(codePoint, modifiers);
        }
        return super.charTyped(codePoint, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (this.placeEditorOpen) {
            if (button == 1) {
                closePlaceEditor();
                return true;
            }
            if (button == 0) {
                if (this.rectPlaceEditor != null && hitRect(this.rectPlaceEditor, mouseX, mouseY)) {
                    if (this.placeNameBox != null && this.placeNameBox.mouseClicked(mouseX, mouseY, button)) {
                        this.setFocused(this.placeNameBox);
                        this.placeNameBox.setFocused(true);
                        return true;
                    }
                    for (int i = 0; i < this.rectPlaceColorBtns.length; i++) {
                        if (hitRect(this.rectPlaceColorBtns[i], mouseX, mouseY)) {
                            this.placeEditColor = i;
                            return true;
                        }
                    }
                    if (hitRect(this.rectPlaceSaveBtn, mouseX, mouseY)) {
                        submitPlaceEditor();
                        return true;
                    }
                    if (this.rectPlaceDeleteBtn != null && hitRect(this.rectPlaceDeleteBtn, mouseX, mouseY)) {
                        String delId = this.placeEditId;
                        if (MapPlaceStore.get().deletePlace(Minecraft.getInstance(), delId)) {
                            this.statusText = I18n.tr("metronav.map.place.deleted",
                                    MapPlaceStore.get().isServerSynced() ? I18n.tr("metronav.map.place.synced") : "");
                            this.lastPlaceCount = MapPlaceStore.get().all().size();
                            updateSearchMatches();
                        }
                        closePlaceEditor();
                        return true;
                    }
                    if (hitRect(this.rectPlaceCancelBtn, mouseX, mouseY)) {
                        closePlaceEditor();
                        return true;
                    }
                    return true;
                }
                // Clicked outside editor popup: close popup
                closePlaceEditor();
                return true;
            }
        }
        if (button == 0) {
            // 1. Search Dropdown click (highest priority)
            if (shouldShowSearchDropdown()) {
                int sx = searchBarX();
                int sy = searchBarY() + searchBarH() + 4;
                int sw = Math.max(searchBarW(), 204);
                int rowH = 24;
                int maxRows = Math.min(this.searchMatches.size(), Math.max(2, (this.height - sy - 36) / rowH));
                int dh = maxRows * rowH + 8;
                if (mouseX >= sx && mouseX < sx + sw && mouseY >= sy && mouseY < sy + dh) {
                    int row = (int) ((mouseY - (sy + 4)) / rowH);
                    if (row >= 0 && row < maxRows) {
                        selectSearchItem(this.searchMatches.get(row));
                        return true;
                    }
                }
            }

            // 2. Search Bar capsule & clear button
            int sx = searchBarX();
            int sy = searchBarY();
            int sw = searchBarW();
            int sh = searchBarH();
            if (mouseX >= sx && mouseX < sx + sw && mouseY >= sy && mouseY < sy + sh) {
                if (this.searchQuery != null && !this.searchQuery.isEmpty() && mouseX >= sx + sw - 19) {
                    this.searchQuery = "";
                    if (this.searchBox != null) {
                        this.searchBox.setValue("");
                    }
                    this.searchOpen = false;
                    updateSearchMatches();
                    return true;
                }
                if (this.searchBox != null) {
                    this.setFocused(this.searchBox);
                    this.searchBox.setFocused(true);
                    this.searchOpen = true;
                    this.searchBox.mouseClicked(mouseX, mouseY, button);
                }
                return true;
            } else {
                // Clicked outside search bar: close search dropdown & blur input
                this.searchOpen = false;
                if (this.searchBox != null) {
                    this.searchBox.setFocused(false);
                }
                this.setFocused(null);
            }

            // 3. Top Utility Pills
            int maxPillRight = this.width - 42;
            int[] r0 = toolbarPillBounds(0);
            if (r0[0] + r0[2] <= maxPillRight && hitRect(r0, mouseX, mouseY)) {
                if (MtrBridge.available()) {
                    Minecraft.getInstance().setScreen(new NavScreen());
                } else {
                    Minecraft.getInstance().setScreen(new DownloadPromptScreen());
                }
                return true;
            }
            int[] r1 = toolbarPillBounds(1);
            if (r1[0] + r1[2] <= maxPillRight && hitRect(r1, mouseX, mouseY)) {
                this.lineFilterOpen = !this.lineFilterOpen;
                return true;
            }
            int[] r2 = toolbarPillBounds(2);
            if (r2[0] + r2[2] <= maxPillRight && hitRect(r2, mouseX, mouseY)) {
                toggleSegmentMode();
                return true;
            }
            int[] r3 = toolbarPillBounds(3);
            if (r3[0] + r3[2] <= maxPillRight && hitRect(r3, mouseX, mouseY)) {
                MetroNavConfig cfg = MetroNavConfig.get();
                cfg.driveMode = !cfg.driveMode;
                MetroNavConfig.save();
                this.statusText = I18n.tr(cfg.driveMode ? "metronav.map.status.mode_drive" : "metronav.map.status.mode_transit");
                if (this.destPos != null) {
                    Minecraft client = Minecraft.getInstance();
                    if (client.player != null && client.level != null) {
                        this.previewPlan = RoutePlanner.planMixed(
                                this.index, client.level,
                                client.player.getX(), client.player.getY(), client.player.getZ(),
                                this.destPos[0], this.destPos[1], this.destPos[2], cfg
                        );
                        if (this.previewStarted && this.previewPlan != null && !this.previewPlan.legs.isEmpty()) {
                            NavigationSession.get().startMixed(this.index, this.previewPlan);
                        }
                    }
                }
                return true;
            }
            int[] r5 = toolbarPillBounds(5);
            if (r5 != null && r5[0] + r5[2] <= maxPillRight && hitRect(r5, mouseX, mouseY)) {
                this.placeEditMode = !this.placeEditMode;
                if (this.placeEditMode) {
                    this.segmentMode = false;
                    this.statusText = I18n.tr("metronav.map.status.enter_place_mode");
                } else {
                    closePlaceEditor();
                    this.statusText = I18n.tr("metronav.map.status.exit_place_mode");
                }
                return true;
            }
            int[] r4 = toolbarPillBounds(4);
            if (r4[0] + r4[2] <= maxPillRight && hitRect(r4, mouseX, mouseY)) {
                manualRefresh();
                return true;
            }

            // 4. Collapsible Line Filter Panel
            if (this.lineFilterOpen && this.rectFilterPanel != null && hitRect(this.rectFilterPanel, mouseX, mouseY)) {
                if (this.rectFilterResetBtn != null && hitRect(this.rectFilterResetBtn, mouseX, mouseY)) {
                    this.filteredLineKeys.clear();
                    this.statusText = I18n.tr("metronav.map.status.filter_reset");
                    return true;
                }
                int listY = this.rectFilterPanel[1] + 28;
                int rowH = 20;
                int row = (int) ((mouseY - listY) / rowH);
                int maxVisible = Math.max(3, Math.min(10, (this.height - this.rectFilterPanel[1] - 46 - 30) / rowH));
                if (row >= 0 && row < maxVisible) {
                    int idx = this.lineFilterScroll + row;
                    if (idx >= 0 && idx < this.lineEntries.size()) {
                        LineEntry le = this.lineEntries.get(idx);
                        if (this.filteredLineKeys.contains(le.key)) {
                            this.filteredLineKeys.remove(le.key);
                        } else {
                            this.filteredLineKeys.add(le.key);
                        }
                        this.statusText = this.filteredLineKeys.isEmpty()
                                ? I18n.tr("metronav.map.status.filter_all")
                                : I18n.tr("metronav.map.status.filter_count", this.filteredLineKeys.size());
                        return true;
                    }
                }
                return true;
            }

            // 5. Right Floating Control Dock
            int bx = dockX();
            int bw = dockW();
            int b3y = btn3dY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= b3y && mouseY < b3y + 22) {
                MetroNavConfig cfg = MetroNavConfig.get();
                cfg.map3dBuildings = !cfg.map3dBuildings;
                MetroNavConfig.save();
                this.statusText = I18n.tr(cfg.map3dBuildings ? "metronav.map.status.3d_on" : "metronav.map.status.3d_off");
                return true;
            }
            int zy = zoomGroupY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= zy && mouseY < zy + 23) {
                applyZoomAround(1.0, mapCX(), mapCY());
                return true;
            }
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= zy + 24 && mouseY < zy + 47) {
                applyZoomAround(-1.0, mapCX(), mapCY());
                return true;
            }
            int ly = btnLocateY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= ly && mouseY < ly + 22) {
                toggleFollowPlayer();
                return true;
            }
            int oy = btnOverviewY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= oy && mouseY < oy + 22) {
                fitOverview();
                return true;
            }
            int ty = btnThemeY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= ty && mouseY < ty + 22) {
                NavTheme.toggleTheme();
                this.statusText = I18n.tr(NavTheme.isLight() ? "metronav.map.status.theme_light" : "metronav.map.status.theme_dark");
                return true;
            }
            int lgy = btnLangY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= lgy && mouseY < lgy + 22) {
                I18n.cycleLanguage();
                rebuildLineEntries();
                updateSearchMatches();
                this.statusText = I18n.tr("metronav.lang.switched", I18n.currentModeDisplay());
                return true;
            }
            int cy = btnCloseY();
            if (mouseX >= bx && mouseX < bx + bw && mouseY >= cy && mouseY < cy + 22) {
                this.onClose();
                return true;
            }

            // 6. Itinerary Card Action Buttons
            if (this.rectStartBtn != null && hitRect(this.rectStartBtn, mouseX, mouseY)) {
                RoutePlanner.Plan activePlan = this.segmentPlan != null ? this.segmentPlan : this.previewPlan;
                boolean isLive = NavigationSession.get().isActive() && (this.previewStarted || activePlan == null);
                if (!isLive && activePlan != null) {
                    startPreviewNavigation();
                } else {
                    NavigationSession.get().stop();
                    this.previewStarted = false;
                    this.statusText = I18n.tr("metronav.map.status.stopped");
                }
                return true;
            }
            if (this.rectFavBtn != null && hitRect(this.rectFavBtn, mouseX, mouseY)) {
                RoutePlanner.Plan activePlan = this.segmentPlan != null ? this.segmentPlan : this.previewPlan;
                if (this.destPos != null) {
                    String name = (activePlan != null && activePlan.destinationName != null && !activePlan.destinationName.isEmpty())
                            ? activePlan.destinationName
                            : I18n.tr("metronav.common.pin_coords", Math.round(this.destPos[0]), Math.round(this.destPos[2]));
                    long sid = this.destStationId != null ? this.destStationId : 0L;
                    boolean added = PersonalPlaceStore.get().toggleFavorite(
                            Minecraft.getInstance(), name, this.destPos[0], this.destPos[1], this.destPos[2], sid);
                    this.statusText = I18n.tr(added ? "metronav.map.status.fav_added" : "metronav.map.status.fav_removed", name);
                    updateSearchMatches();
                }
                return true;
            }
            if (this.rectHomeBtn != null && hitRect(this.rectHomeBtn, mouseX, mouseY)) {
                RoutePlanner.Plan activePlan = this.segmentPlan != null ? this.segmentPlan : this.previewPlan;
                if (this.destPos != null) {
                    String name = (activePlan != null && activePlan.destinationName != null && !activePlan.destinationName.isEmpty())
                            ? activePlan.destinationName : I18n.tr("metronav.personal.my_home");
                    long sid = this.destStationId != null ? this.destStationId : 0L;
                    PersonalPlaceStore.get().setHome(
                            Minecraft.getInstance(), name, this.destPos[0], this.destPos[1], this.destPos[2], sid);
                    this.statusText = I18n.tr("metronav.map.status.home_set_named", name);
                    updateSearchMatches();
                }
                return true;
            }
            if (this.rectClearBtn != null && hitRect(this.rectClearBtn, mouseX, mouseY)) {
                clearDestination();
                return true;
            }
            if (this.rectItineraryCard != null && hitRect(this.rectItineraryCard, mouseX, mouseY)) {
                return true;
            }

            // 7. 拦截罗盘、右侧控制坞间隙与底部状态条点击，避免穿透误设目的地
            if (isPointOverFloatingUi((int) mouseX, (int) mouseY)) {
                return true;
            }

            // 8. Map Pan / Click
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
            if (isPointOverFloatingUi((int) mouseX, (int) mouseY)) {
                return true;
            }
            if (this.placeEditMode) {
                MapPlaceStore.Place hitPl = findPlaceAtScreen(mouseX, mouseY);
                if (hitPl != null) {
                    openPlaceEditor(hitPl, hitPl.x, hitPl.z, mouseX, mouseY);
                } else {
                    this.placeEditMode = false;
                    this.statusText = I18n.tr("metronav.map.status.exit_place_mode");
                }
                return true;
            }
            if (this.segmentMode && !this.waypoints.isEmpty()) {
                undoWaypoint();
            } else {
                clearDestination();
            }
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == 0 && this.pressed) {
            this.pressed = false;
            double dragDist = Math.hypot(mouseX - this.pressX, mouseY - this.pressY);
            if (dragDist < 5.0) {
                this.velX = 0.0;
                this.velZ = 0.0;
                if (this.placeEditMode) {
                    MapPlaceStore.Place hitPl = findPlaceAtScreen(this.pressX, this.pressY);
                    if (hitPl != null) {
                        openPlaceEditor(hitPl, hitPl.x, hitPl.z, this.pressX, this.pressY);
                    } else {
                        int wx = (int) Math.round(this.viewCX + (this.pressX - mapCX()) / this.zoom);
                        int wz = (int) Math.round(this.viewCZ + (this.pressY - mapCY()) / zoomZ());
                        openPlaceEditor(null, wx, wz, this.pressX, this.pressY);
                    }
                } else if (this.segmentMode) {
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
            double dwz = -deltaY / zoomZ();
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
        if (verticalAmount == 0.0) {
            return;
        }
        // If hovering over open line filter panel, scroll line list instead of zooming map
        if (this.lineFilterOpen && this.rectFilterPanel != null && hitRect(this.rectFilterPanel, this.lastMouseX, this.lastMouseY)) {
            int delta = verticalAmount > 0.0 ? -1 : 1;
            this.lineFilterScroll = Math.max(0, Math.min(Math.max(0, this.lineEntries.size() - 1), this.lineFilterScroll + delta));
            return;
        }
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
            double tsY = tiltScaleY();
            double worldUnderX = this.targetCX + dxScreen / oldTargetZoom;
            double worldUnderZ = this.targetCZ + dyScreen / (oldTargetZoom * tsY);
            this.targetZoom = newTargetZoom;
            this.targetCX = worldUnderX - dxScreen / newTargetZoom;
            this.targetCZ = worldUnderZ - dyScreen / (newTargetZoom * tsY);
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
                sb.append(I18n.tr("metronav.map.plan_chain_to", Math.round(end[0]), Math.round(end[2])));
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
        double wz = this.viewCZ + (my - mapCY()) / zoomZ();
        MapPlaceStore.Place hitPlace = findPlaceAtScreen(mx, my);
        RailwayIndex.StationNode nearest = hitPlace == null
                ? this.index.nearest(wx, client.player.getY(), wz, Math.max(24.0, 12.0 / this.zoom))
                : null;
        double tx;
        double ty;
        double tz;
        String name;
        if (hitPlace != null) {
            this.destStationId = null;
            tx = hitPlace.x;
            tz = hitPlace.z;
            ty = WalkPlanner.surfaceY(client.level, tx, tz, client.player.getY());
            name = hitPlace.name;
        } else if (nearest != null) {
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
            this.statusText = I18n.tr("metronav.map.status.near_target");
            return;
        }
        this.destPos = new double[]{tx, ty, tz};
        this.previewPlan = RoutePlanner.planMixed(
                this.index, client.level,
                client.player.getX(), client.player.getY(), client.player.getZ(),
                tx, ty, tz, MetroNavConfig.get()
        );
        if (this.previewPlan != null && !this.previewPlan.legs.isEmpty()) {
            if (name != null && (this.previewPlan.destinationName == null || this.previewPlan.destinationName.isEmpty())) {
                this.previewPlan.destinationName = name;
            }
            NavigationSession.get().startMixed(this.index, this.previewPlan);
            this.previewStarted = true;
            this.statusText = I18n.tr("metronav.map.status.started",
                    name != null ? name : I18n.tr("metronav.common.target_point"),
                    NavText.duration(this.previewPlan.estSeconds), Math.round(this.previewPlan.totalDistance))
                    + (this.previewPlan.decisionNote.isEmpty() ? "" : " | " + this.previewPlan.decisionNote)
                    + planChain(this.previewPlan);
        } else {
            this.previewStarted = false;
            this.statusText = I18n.tr("metronav.map.status.plan_failed");
        }
    }

    private void toggleSegmentMode() {
        this.segmentMode = !this.segmentMode;
        if (this.segmentMode) {
            this.placeEditMode = false;
            closePlaceEditor();
            this.statusText = I18n.tr("metronav.map.status.seg_on");
        } else if (this.waypoints.isEmpty()) {
            this.statusText = I18n.tr("metronav.map.status.seg_off");
        } else {
            this.statusText = I18n.tr("metronav.map.status.seg_off_kept", this.waypoints.size());
        }
    }

    private void addWaypoint(double mx, double my) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            return;
        }
        double wx = this.viewCX + (mx - mapCX()) / this.zoom;
        double wz = this.viewCZ + (my - mapCY()) / zoomZ();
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
            name = I18n.tr("metronav.common.custom_point");
        }
        double[] prev = this.waypoints.isEmpty()
                ? new double[]{client.player.getX(), client.player.getY(), client.player.getZ()}
                : this.waypoints.get(this.waypoints.size() - 1);
        if (Math.hypot(tx - prev[0], tz - prev[2]) < 3.0) {
            this.statusText = I18n.tr("metronav.map.status.seg_dup");
            return;
        }
        this.waypoints.add(new double[]{tx, ty, tz});
        planSegments();
        this.statusText = this.segmentPlan != null
                ? I18n.tr("metronav.map.status.seg_added",
                        this.waypoints.size(), name, Math.round(this.segmentPlan.totalDistance), NavText.duration(this.segmentPlan.estSeconds))
                        + planChain(this.segmentPlan)
                : I18n.tr("metronav.map.status.seg_planning", this.waypoints.size(), name);
    }

    private void undoWaypoint() {
        if (!this.waypoints.isEmpty()) {
            this.waypoints.remove(this.waypoints.size() - 1);
        }
        if (this.waypoints.isEmpty()) {
            this.segmentPlan = null;
            this.previewStarted = false;
            this.statusText = I18n.tr("metronav.map.status.seg_cleared");
            return;
        }
        planSegments();
        this.statusText = I18n.tr("metronav.map.status.seg_undone", this.waypoints.size());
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
            this.segmentPlan.destinationName = I18n.tr("metronav.map.status.seg_dest", n);
            NavigationSession.get().startMixed(this.index, this.segmentPlan);
            this.previewStarted = true;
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
                        sx - this.font.width(num) / 2, sy - 3, 0xFF0F172A, false);
            }
        }
    }

    private void drawDashedLine(GuiGraphics ctx, double x0, double z0, double x1, double z1, int color) {
        double sx0 = mapCX() + (x0 - this.viewCX) * this.zoom;
        double sy0 = mapCY() + (z0 - this.viewCZ) * zoomZ();
        double sx1 = mapCX() + (x1 - this.viewCX) * this.zoom;
        double sy1 = mapCY() + (z1 - this.viewCZ) * zoomZ();
        double dx = sx1 - sx0;
        double dy = sy1 - sy0;
        double[] t = new double[]{0.0, 1.0};
        if (!clipLineAxis(sx0, dx, -4.0, this.width + 4.0, t)
                || !clipLineAxis(sy0, dy, TOP - 4.0, this.height + 4.0, t)) {
            return;
        }
        double totalLen = Math.hypot(dx, dy);
        if (totalLen < 1.0) return;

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
                        1.15f, r, g, b, a);
            }
            d += period;
        }
        flushColorBuffer(buf, started);
    }
}
