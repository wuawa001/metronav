package com.metronav.nav;

import org.mtr.core.data.ClientData;
import org.mtr.core.data.Data;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.data.SimplifiedRoute;
import org.mtr.core.data.SimplifiedRoutePlatform;
import org.mtr.core.data.Station;
import org.mtr.core.data.TransportMode;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class RailwayIndex {

    public static final class StationNode {
        public final long id;
        public final String name;
        public final int color;
        public final double x, y, z;
        public final double minX, minZ, maxX, maxZ;

        public StationNode(long id, String name, int color, double x, double y, double z,
                           double minX, double minZ, double maxX, double maxZ) {
            this.id = id;
            this.name = name == null ? "?" : name;
            this.color = color;
            this.x = x;
            this.y = y;
            this.z = z;
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxZ = maxZ;
        }
    }

    public static final class RouteNode {
        public final long id;
        public final String name;
        public final int color;
        public final TransportMode mode;
        public final boolean circular;
        public final boolean express;
        public final List<Long> stationIds = new ArrayList<>();
        /** 和 stationIds 一一对应的站台 ID（未知时为 0L），用于按真实轨道寻路与对齐。 */
        public final List<Long> platformIds = new ArrayList<>();
        /** 和 stationIds 一一对应的坐标（取自该线在这一站的站台）。
         *  站点区的 center 是所有站台的平均，大交换站能偏出几百格；
         *  站台才是下车的地方。 */
        public final List<double[]> stationPoints = new ArrayList<>();
        /**
         * 每一跳 (i -> i+1，环线末尾含 last -> 0) 的真实弯曲轨道折线点 [x, y, z]。
         * 某段暂无轨道数据时对应位置为 null，渲染自动回退直线。
         */
        public final List<List<double[]>> hopCurves = new ArrayList<>();
        private double[][] hopAabbCache = null;
        private int hopAabbCount = -1;

        /** Lazily computes & caches [minX, maxX, minZ, maxZ] per hop curve for O(1) map frustum culling. */
        public double[] hopBounds(int hopIndex) {
            int sz = hopCurves.size();
            if (hopIndex < 0 || hopIndex >= sz) return null;
            if (hopAabbCache == null || hopAabbCount != sz) {
                hopAabbCache = new double[sz][];
                hopAabbCount = sz;
            }
            double[] box = hopAabbCache[hopIndex];
            if (box != null) return box.length == 4 ? box : null;
            List<double[]> pts = hopCurves.get(hopIndex);
            if (pts == null || pts.size() < 2) {
                hopAabbCache[hopIndex] = new double[0];
                return null;
            }
            double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
            double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < pts.size(); i++) {
                double[] p = pts.get(i);
                if (p[0] < minX) minX = p[0];
                if (p[0] > maxX) maxX = p[0];
                if (p[2] < minZ) minZ = p[2];
                if (p[2] > maxZ) maxZ = p[2];
            }
            box = new double[]{minX, maxX, minZ, maxZ};
            hopAabbCache[hopIndex] = box;
            return box;
        }

        public RouteNode(long id, String name, int color, TransportMode mode, boolean circular, boolean express) {
            this.id = id;
            this.name = name == null ? "?" : name;
            this.color = color;
            this.mode = mode;
            this.circular = circular;
            this.express = express;
        }

        /** Returns the curved polyline for hop i -> i+1 (optionally reversed), or null if unavailable. */
        public List<double[]> hopCurve(int hopIndex, boolean reverse) {
            if (hopIndex < 0 || hopIndex >= hopCurves.size()) {
                return null;
            }
            List<double[]> pts = hopCurves.get(hopIndex);
            if (pts == null || pts.size() < 2) {
                return null;
            }
            if (!reverse) {
                return pts;
            }
            List<double[]> rev = new ArrayList<>(pts.size());
            for (int i = pts.size() - 1; i >= 0; i--) {
                rev.add(pts.get(i));
            }
            return rev;
        }
    }

    public final Map<Long, StationNode> stations = new LinkedHashMap<>();
    public final Map<Long, RouteNode> routes = new LinkedHashMap<>();
    public final Map<Long, Set<Long>> routesAtStation = new HashMap<>();
    /** Station ID -> up to 32 platform IDs captured safely during buildMerged (avoids render-thread Simulator reads). */
    public final Map<Long, long[]> stationPlatformIds = new HashMap<>();
    /** 站外换乘：两个相隔不远但不同 id 的站区（上下行分站、地上地下分站）。 */
    public final Map<Long, List<Link>> walkLinks = new HashMap<>();

    /** 一条「走过去换乘」边。 */
    public static final class Link {
        public final long other;
        public final double distance;

        Link(long other, double distance) {
            this.other = other;
            this.distance = distance;
        }
    }
    public final Map<Long, Map<Long, List<Integer>>> stationRouteIndices = new HashMap<>();
    /** Diagnostic counters populated during buildMerged / curve resolution. */
    public int fullRoutesLoaded = 0;
    public int simplifiedRoutesRecovered = 0;
    public int curvedHopsLoaded = 0;
    public int totalHopsLoaded = 0;

    public int curvedHopCount() {
        int c = 0;
        for (RouteNode rn : routes.values()) {
            for (List<double[]> seg : rn.hopCurves) {
                if (seg != null && seg.size() >= 2) {
                    c++;
                }
            }
        }
        return c;
    }

    public static RailwayIndex build(Data data) {
        if (data == null) {
            return new RailwayIndex();
        }
        return buildMerged(Collections.singletonList(data));
    }

    /**
     * Merges stations, platforms, full routes, and ClientData.simplifiedRoutes across all
     * available MTR Data snapshots (e.g. integrated Simulator, dashboardInstance, clientInstance)
     * so no route is silently dropped by partial sync, missing platform.area, or empty route names.
     */
    public static RailwayIndex buildMerged(List<? extends Data> sources) {
        return buildMerged(sources, null, null);
    }

    /**
     * Merges stations, platforms, full routes, and ClientData.simplifiedRoutes across all
     * available MTR Data snapshots in priority order (freshest first: e.g. Simulator > inst > dash).
     *
     * @param routePlatformSnapshots optional deep-copied route platform lists captured on Simulator thread.
     */
    public static RailwayIndex buildMerged(List<? extends Data> sources,
                                           Map<Long, List<RoutePlatformData>> routePlatformSnapshots) {
        return buildMerged(sources, routePlatformSnapshots, null);
    }

    /**
     * Thread-safe overload also accepting pre-copied {@link SimplifiedRoute} snapshots for async
     * multiplayer/cold-start builds off the main thread (G7/G11).
     */
    public static RailwayIndex buildMerged(List<? extends Data> sources,
                                           Map<Long, List<RoutePlatformData>> routePlatformSnapshots,
                                           Collection<SimplifiedRoute> extraSimplified) {
        RailwayIndex index = new RailwayIndex();
        if ((sources == null || sources.isEmpty()) && (extraSimplified == null || extraSimplified.isEmpty())) {
            return index;
        }

        // 1. Collect merged stations, platforms, platformIdToPosition, routes, and simplifiedRoutes
        // Source order is freshest-first (G5): earlier source wins; later source only fills missing
        // entries or empty/unpopulated routes (<2 platforms).
        Map<Long, Station> stationById = new LinkedHashMap<>();
        Map<Long, Platform> platformById = new LinkedHashMap<>();
        Map<Long, Position> platformPosById = new HashMap<>();
        Map<Long, Route> routeById = new LinkedHashMap<>();
        Map<Long, SimplifiedRoute> simplifiedById = new LinkedHashMap<>();
        Map<Long, String> platformStationNameHint = new HashMap<>();
        Map<Long, Long> platformStationIdHint = new HashMap<>();

        for (Data data : sources) {
            if (data == null) {
                continue;
            }
            for (Station st : safeCopy(data.stations)) {
                if (st != null) {
                    stationById.putIfAbsent(st.getId(), st);
                }
            }
            if (data.stationIdMap != null) {
                for (Station st : safeCopy(data.stationIdMap.values())) {
                    if (st != null) {
                        stationById.putIfAbsent(st.getId(), st);
                    }
                }
            }
            for (Platform p : safeCopy(data.platforms)) {
                if (p != null) {
                    platformById.putIfAbsent(p.getId(), p);
                }
            }
            if (data.platformIdMap != null) {
                for (Platform p : safeCopy(data.platformIdMap.values())) {
                    if (p != null) {
                        platformById.putIfAbsent(p.getId(), p);
                    }
                }
            }
            if (data.platformIdToPosition != null) {
                try {
                    data.platformIdToPosition.forEach((Long pid, Position pos) -> {
                        if (pid != null && pos != null) {
                            platformPosById.putIfAbsent(pid, pos);
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            for (Route r : safeCopy(data.routes)) {
                if (r != null) {
                    Route prev = routeById.get(r.getId());
                    if (prev == null || (routePlatformCount(prev, routePlatformSnapshots) < 2
                            && routePlatformCount(r, routePlatformSnapshots) >= 2)) {
                        routeById.put(r.getId(), r);
                    }
                }
            }
            if (data.routeIdMap != null) {
                for (Route r : safeCopy(data.routeIdMap.values())) {
                    if (r != null) {
                        Route prev = routeById.get(r.getId());
                        if (prev == null || (routePlatformCount(prev, routePlatformSnapshots) < 2
                                && routePlatformCount(r, routePlatformSnapshots) >= 2)) {
                            routeById.put(r.getId(), r);
                        }
                    }
                }
            }
            if (data instanceof ClientData) {
                ClientData cd = (ClientData) data;
                for (SimplifiedRoute sr : safeCopy(cd.simplifiedRoutes)) {
                    if (sr != null) {
                        simplifiedById.putIfAbsent(sr.getId(), sr);
                    }
                }
                // MinecraftClientData also keeps simplifiedRouteIdMap
                Object mapObj = readField(cd, "simplifiedRouteIdMap");
                if (mapObj instanceof Map) {
                    for (Object val : safeCopy(((Map<?, ?>) mapObj).values())) {
                        if (val instanceof SimplifiedRoute) {
                            SimplifiedRoute sr = (SimplifiedRoute) val;
                            simplifiedById.putIfAbsent(sr.getId(), sr);
                        }
                    }
                }
            }
        }
        if (extraSimplified != null) {
            for (SimplifiedRoute sr : extraSimplified) {
                if (sr != null) {
                    simplifiedById.putIfAbsent(sr.getId(), sr);
                }
            }
        }

        // Harvest platformId -> (stationId, stationName) hints from all SimplifiedRoutes
        for (SimplifiedRoute sr : simplifiedById.values()) {
            try {
                List<SimplifiedRoutePlatform> plats = sr.getPlatforms();
                if (plats == null) continue;
                for (SimplifiedRoutePlatform sp : plats) {
                    if (sp == null) continue;
                    long pid = sp.getPlatformId();
                    if (pid == 0L) continue;
                    long sid = sp.getStationId();
                    String sname = sp.getStationName();
                    if (sid != 0L) {
                        platformStationIdHint.putIfAbsent(pid, sid);
                    }
                    if (sname != null && !sname.isEmpty()) {
                        platformStationNameHint.putIfAbsent(pid, sname);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 2. Index all stations
        for (Station station : stationById.values()) {
            try {
                String name = station.getName();
                if (name == null || name.isEmpty()) {
                    name = I18n.tr("metronav.common.station_placeholder", Math.abs(station.getId() % 1000L));
                }
                Position center = resolveStationCenter(station);
                if (center == null) {
                    continue;
                }
                double minX, minZ, maxX, maxZ;
                try {
                    minX = station.getMinX();
                    minZ = station.getMinZ();
                    maxX = station.getMaxX();
                    maxZ = station.getMaxZ();
                } catch (Throwable t) {
                    minX = center.getX() - 40;
                    minZ = center.getZ() - 40;
                    maxX = center.getX() + 40;
                    maxZ = center.getZ() + 40;
                }
                if (maxX < minX) {
                    double tx = minX;
                    minX = maxX;
                    maxX = tx;
                }
                if (maxZ < minZ) {
                    double tz = minZ;
                    minZ = maxZ;
                    maxZ = tz;
                }
                index.stations.put(station.getId(), new StationNode(station.getId(), name, station.getColor(),
                        center.getX() + 0.5, center.getY() + 0.5, center.getZ() + 0.5, minX, minZ, maxX, maxZ));
            } catch (Throwable ignored) {
            }
        }

        // Reverse index platform -> station from savedRails across all stations,
        // and capture station -> platform IDs snapshot for thread-safe arrival queries (S3).
        Map<Long, Station> stationByPlatformId = new HashMap<>();
        Map<Long, LinkedHashSet<Long>> stationPlatAccumulator = new HashMap<>();
        for (Station s : stationById.values()) {
            try {
                if (s.savedRails != null) {
                    LinkedHashSet<Long> pids = stationPlatAccumulator.computeIfAbsent(s.getId(), k -> new LinkedHashSet<>());
                    for (Platform p : safeCopy(s.savedRails)) {
                        if (p != null) {
                            stationByPlatformId.putIfAbsent(p.getId(), s);
                            if (pids.size() < 32) {
                                pids.add(p.getId());
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // Memoization maps for G3 (3D Y-aware fallback) and G4 (grouping nearby unowned platforms)
        Map<Long, Station> posMatchMemo = new HashMap<>();
        Map<Long, Position> stationCenterMemo = new HashMap<>();
        List<StationNode> syntheticStations = new ArrayList<>();

        // 3. Index all full Routes (never dropping routes for empty name or platform.area == null)
        for (Route route : routeById.values()) {
            try {
                String routeName = resolveRouteName(route.getName(), safeRouteNumber(route), route.getId());
                boolean express = isExpressRoute(routeName, safeRouteNumber(route));
                TransportMode mode = route.getTransportMode();
                if (mode == null) {
                    mode = TransportMode.TRAIN;
                }
                RouteNode rn = new RouteNode(route.getId(), routeName, route.getColor(), mode,
                        route.getCircularState() != Route.CircularState.NONE, express);
                List<RoutePlatformData> rpds = null;
                if (routePlatformSnapshots != null) {
                    rpds = routePlatformSnapshots.get(route.getId());
                }
                if (rpds == null) {
                    try {
                        rpds = safeCopy(route.getRoutePlatforms());
                    } catch (Throwable t) {
                        continue;
                    }
                }
                if (rpds == null || rpds.isEmpty()) {
                    continue;
                }
                long prevStation = Long.MIN_VALUE;
                long prevPlatform = Long.MIN_VALUE;
                for (RoutePlatformData rpd : rpds) {
                    if (rpd == null) {
                        continue;
                    }
                    Platform platform = null;
                    try {
                        platform = rpd.getPlatform();
                    } catch (Throwable ignored) {
                    }
                    long pid = platform != null ? platform.getId() : readPlatformId(rpd);
                    if (platform == null && pid != 0L) {
                        platform = platformById.get(pid);
                    }

                    // 4-tier platform -> station resolution (with G3 memoization & 3D Y scoring)
                    Station st = null;
                    if (platform != null) {
                        st = platform.area;
                        if (st == null) {
                            st = stationByPlatformId.get(platform.getId());
                        }
                        if (st == null && pid != 0L) {
                            Long hintedSid = platformStationIdHint.get(pid);
                            if (hintedSid != null) {
                                st = stationById.get(hintedSid);
                            }
                        }
                        if (st == null) {
                            long memoKey = pid != 0L ? pid : System.identityHashCode(platform);
                            if (posMatchMemo.containsKey(memoKey)) {
                                st = posMatchMemo.get(memoKey);
                            } else {
                                st = findStationByPlatformPosition(stationById.values(), platform, stationCenterMemo);
                                posMatchMemo.put(memoKey, st);
                            }
                        }
                    } else if (pid != 0L) {
                        Long hintedSid = platformStationIdHint.get(pid);
                        if (hintedSid != null) {
                            st = stationById.get(hintedSid);
                        }
                    }

                    long sid;
                    double[] stopPt;
                    String fallbackStopName = null;
                    boolean newlySynthesized = false;
                    if (st != null) {
                        sid = st.getId();
                        stopPt = platformPoint(platform, st);
                        if (stopPt == null) {
                            StationNode sn = index.stations.get(sid);
                            if (sn != null) {
                                stopPt = new double[]{sn.x, sn.y, sn.z};
                            }
                        }
                    } else if (platform != null || (pid != 0L && platformPosById.containsKey(pid))) {
                        // Platform exists outside every station area: group nearby unowned platforms (G4)
                        Position mid = platform != null ? safeMidPosition(platform) : platformPosById.get(pid);
                        if (mid == null) {
                            continue;
                        }
                        stopPt = new double[]{mid.getX() + 0.5, mid.getY() + 0.5, mid.getZ() + 0.5};
                        Long hintedSid = pid != 0L ? platformStationIdHint.get(pid) : null;
                        if (hintedSid != null && hintedSid != 0L) {
                            sid = hintedSid;
                        } else {
                            StationNode nearbySynth = findNearbySyntheticStation(syntheticStations, stopPt[0], stopPt[1], stopPt[2]);
                            if (nearbySynth != null) {
                                sid = nearbySynth.id;
                            } else {
                                sid = allocateSyntheticStationId(pid, index.stations.keySet());
                                newlySynthesized = true;
                            }
                        }
                        fallbackStopName = platformStationNameHint.get(pid);
                        if ((fallbackStopName == null || fallbackStopName.isEmpty()) && platform != null) {
                            String pn = platform.getName();
                            if (pn != null && !pn.isEmpty()) {
                                fallbackStopName = pn;
                            }
                        }
                    } else {
                        continue;
                    }

                    if (stopPt == null) {
                        continue;
                    }
                    if (!index.stations.containsKey(sid)) {
                        String stName = (st != null && st.getName() != null && !st.getName().isEmpty())
                                ? st.getName()
                                : (fallbackStopName != null && !fallbackStopName.isEmpty()
                                        ? fallbackStopName
                                        : I18n.tr("metronav.common.station_placeholder", Math.abs(sid % 1000L)));
                        int stColor = st != null ? st.getColor() : (route.getColor() & 0xFFFFFF);
                        StationNode created = new StationNode(sid, stName, stColor,
                                stopPt[0], stopPt[1], stopPt[2],
                                stopPt[0] - 30, stopPt[2] - 30, stopPt[0] + 30, stopPt[2] + 30);
                        index.stations.put(sid, created);
                        if (newlySynthesized) {
                            syntheticStations.add(created);
                        }
                    }
                    if (pid != 0L) {
                        LinkedHashSet<Long> pids = stationPlatAccumulator.computeIfAbsent(sid, k -> new LinkedHashSet<>());
                        if (pids.size() < 32) {
                            pids.add(pid);
                        }
                    }
                    // G13: only fold true duplicate consecutive stops (same station AND same/unknown platform)
                    boolean duplicateStop = (prevStation == sid)
                            && (pid == 0L || prevPlatform == 0L || prevPlatform == pid);
                    if (!duplicateStop) {
                        rn.stationIds.add(sid);
                        rn.platformIds.add(pid);
                        rn.stationPoints.add(stopPt);
                        prevStation = sid;
                        prevPlatform = pid;
                    }
                }
                if (rn.stationIds.size() < 2) {
                    continue;
                }
                registerRoute(index, rn);
                index.fullRoutesLoaded++;
            } catch (Throwable t) {
                NavigationSession.debugLog("RailwayIndex route build error id=" + route.getId() + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }

        // 4. Supplement ANY route missing from full routes using ClientData.simplifiedRoutes
        for (SimplifiedRoute sr : simplifiedById.values()) {
            try {
                long rid = sr.getId();
                if (index.routes.containsKey(rid)) {
                    continue;
                }
                List<SimplifiedRoutePlatform> splats = safeCopy(sr.getPlatforms());
                if (splats.size() < 2) {
                    continue;
                }
                String rname = resolveRouteName(sr.getName(), "", rid);
                boolean express = isExpressRoute(rname, "");
                RouteNode rn = new RouteNode(rid, rname, sr.getColor(), TransportMode.TRAIN,
                        sr.getCircularState() != Route.CircularState.NONE, express);
                long prevStation = Long.MIN_VALUE;
                long prevPlatform = Long.MIN_VALUE;
                for (SimplifiedRoutePlatform sp : splats) {
                    if (sp == null) continue;
                    long pid = sp.getPlatformId();
                    long sid = sp.getStationId();
                    Platform plat = pid != 0L ? platformById.get(pid) : null;
                    Station st = sid != 0L ? stationById.get(sid) : null;
                    StationNode sn = sid != 0L ? index.stations.get(sid) : null;
                    double[] pt = null;
                    if (plat != null) {
                        pt = platformPoint(plat, st);
                    }
                    if (pt == null && sn != null) {
                        pt = new double[]{sn.x, sn.y, sn.z};
                    }
                    if (pt == null && pid != 0L) {
                        Position ppos = platformPosById.get(pid);
                        if (ppos != null) {
                            pt = new double[]{ppos.getX() + 0.5, ppos.getY() + 0.5, ppos.getZ() + 0.5};
                        }
                    }
                    if (pt == null) {
                        continue;
                    }
                    boolean newlySynthesized = false;
                    if (sid == 0L && pid != 0L) {
                        StationNode nearbySynth = findNearbySyntheticStation(syntheticStations, pt[0], pt[1], pt[2]);
                        if (nearbySynth != null) {
                            sid = nearbySynth.id;
                            sn = nearbySynth;
                        } else {
                            sid = allocateSyntheticStationId(pid, index.stations.keySet());
                            newlySynthesized = true;
                        }
                    }
                    if (sid == 0L) continue;
                    if (sn == null) {
                        sn = index.stations.get(sid);
                    }
                    if (sn == null) {
                        String sname = sp.getStationName();
                        if (sname == null || sname.isEmpty()) {
                            sname = I18n.tr("metronav.common.station_placeholder", Math.abs(sid % 1000L));
                        }
                        StationNode created = new StationNode(sid, sname, sr.getColor() & 0xFFFFFF,
                                pt[0], pt[1], pt[2], pt[0] - 30, pt[2] - 30, pt[0] + 30, pt[2] + 30);
                        index.stations.put(sid, created);
                        if (newlySynthesized) {
                            syntheticStations.add(created);
                        }
                    }
                    if (pid != 0L) {
                        LinkedHashSet<Long> pids = stationPlatAccumulator.computeIfAbsent(sid, k -> new LinkedHashSet<>());
                        if (pids.size() < 32) {
                            pids.add(pid);
                        }
                    }
                    boolean duplicateStop = (prevStation == sid)
                            && (pid == 0L || prevPlatform == 0L || prevPlatform == pid);
                    if (!duplicateStop) {
                        rn.stationIds.add(sid);
                        rn.platformIds.add(pid);
                        rn.stationPoints.add(pt);
                        prevStation = sid;
                        prevPlatform = pid;
                    }
                }
                if (rn.stationIds.size() < 2) {
                    continue;
                }
                registerRoute(index, rn);
                index.simplifiedRoutesRecovered++;
            } catch (Throwable ignored) {
            }
        }

        for (Map.Entry<Long, LinkedHashSet<Long>> e : stationPlatAccumulator.entrySet()) {
            LinkedHashSet<Long> set = e.getValue();
            if (set != null && !set.isEmpty()) {
                long[] arr = new long[set.size()];
                int k = 0;
                for (Long pid : set) {
                    arr[k++] = pid;
                }
                index.stationPlatformIds.put(e.getKey(), arr);
            }
        }

        buildWalkLinks(index);
        return index;
    }

    private static void registerRoute(RailwayIndex index, RouteNode rn) {
        index.routes.put(rn.id, rn);
        for (int i = 0; i < rn.stationIds.size(); i++) {
            long sid = rn.stationIds.get(i);
            if (!index.stations.containsKey(sid)) {
                double[] pt = i < rn.stationPoints.size() ? rn.stationPoints.get(i) : null;
                double sx = pt != null ? pt[0] : 0;
                double sy = pt != null ? pt[1] : 64;
                double sz = pt != null ? pt[2] : 0;
                index.stations.put(sid, new StationNode(sid,
                        I18n.tr("metronav.common.station_placeholder", Math.abs(sid % 1000L)), 0x9E9E9E,
                        sx, sy, sz, sx - 30, sz - 30, sx + 30, sz + 30));
            }
            index.routesAtStation.computeIfAbsent(sid, k -> new LinkedHashSet<>()).add(rn.id);
            index.stationRouteIndices
                    .computeIfAbsent(sid, k -> new HashMap<>())
                    .computeIfAbsent(rn.id, k -> new ArrayList<>())
                    .add(i);
        }
    }

    private static int routePlatformCount(Route r, Map<Long, List<RoutePlatformData>> snapshots) {
        if (r == null) return 0;
        if (snapshots != null) {
            List<RoutePlatformData> snap = snapshots.get(r.getId());
            if (snap != null) {
                return snap.size();
            }
        }
        try {
            List<RoutePlatformData> l = r.getRoutePlatforms();
            return l == null ? 0 : l.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static <T> List<T> safeCopy(Iterable<T> src) {
        if (src == null) return Collections.emptyList();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                List<T> out = new ArrayList<>();
                for (T item : src) {
                    if (item != null) {
                        out.add(item);
                    }
                }
                return out;
            } catch (Throwable ignored) {
            }
        }
        return Collections.emptyList();
    }

    /** Groups nearby unowned platforms (within 48m XZ and 16m Y) into a shared synthetic station (G4). */
    public static StationNode findNearbySyntheticStation(List<StationNode> synthetics, double x, double y, double z) {
        if (synthetics == null || synthetics.isEmpty()) return null;
        StationNode best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int i = 0; i < synthetics.size(); i++) {
            StationNode s = synthetics.get(i);
            double dy = Math.abs(s.y - y);
            if (dy > 16.0) continue;
            double dx = s.x - x;
            double dz = s.z - z;
            double d2 = dx * dx + dz * dz;
            if (d2 <= 48.0 * 48.0) {
                double score = d2 + dy * dy * 16.0;
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
        }
        return best;
    }

    private static String safeRouteNumber(Route route) {
        try {
            String n = route.getRouteNumber();
            return n == null ? "" : n.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String resolveRouteName(String rawName, String routeNumber, long routeId) {
        if (rawName != null && !rawName.trim().isEmpty()) {
            return rawName;
        }
        if (routeNumber != null && !routeNumber.trim().isEmpty()) {
            return routeNumber.trim();
        }
        return I18n.tr("metronav.common.line_fallback", Math.abs(routeId % 10000L));
    }

    /** G21: Match explicit express keywords or K+digit route numbers (avoids false positives like "OK1"/"Link"). */
    public static boolean isExpressRoute(String routeName, String routeNumber) {
        if (routeName != null && (routeName.contains("快车") || routeName.contains("快車")
                || routeName.contains("快速") || routeName.toLowerCase(Locale.ROOT).contains("express"))) {
            return true;
        }
        if (routeNumber == null || routeNumber.isEmpty()) {
            return false;
        }
        String rn = routeNumber.trim().toLowerCase(Locale.ROOT);
        return rn.equals("k") || rn.matches("k\\d+.*") || rn.contains("express") || rn.contains("快");
    }

    /** G20: Allocates a synthetic station ID guaranteed never to collide with any real station ID. */
    private static long allocateSyntheticStationId(long platformId, Set<Long> existingStationIds) {
        long h = (platformId ^ 0x5A3C9E17B24D6F01L) | Long.MIN_VALUE;
        if (h == 0L) h = -1L;
        while (existingStationIds != null && existingStationIds.contains(h)) {
            h = (h * 6364136223846793005L + 1442695040888963407L) | Long.MIN_VALUE;
            if (h == 0L) h = -1L;
        }
        return h;
    }

    private static Position resolveStationCenter(Station station) {
        Position center = null;
        try {
            center = station.getCenter();
        } catch (Throwable ignored) {
        }
        if (center == null || (center.getX() == 0 && center.getY() == 0 && center.getZ() == 0)) {
            Position fb = fallbackCenter(station);
            if (fb != null) {
                return fb;
            }
            try {
                long minX = station.getMinX(), maxX = station.getMaxX();
                long minZ = station.getMinZ(), maxZ = station.getMaxZ();
                if (minX != 0 || maxX != 0 || minZ != 0 || maxZ != 0) {
                    return new Position((minX + maxX) / 2L, 64L, (minZ + maxZ) / 2L);
                }
            } catch (Throwable ignored) {
            }
            // G20: If station genuinely sits at world origin (0,0,0) with non-null center, preserve it
            if (center != null) {
                return center;
            }
        }
        return center;
    }

    private static Position safeMidPosition(Platform platform) {
        try {
            Position mid = platform.getMidPosition();
            if (mid != null && (mid.getX() != 0 || mid.getY() != 0 || mid.getZ() != 0)) {
                return mid;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object p1 = readField(platform, "position1");
            Object p2 = readField(platform, "position2");
            if (p1 instanceof Position && p2 instanceof Position) {
                Position a = (Position) p1;
                Position b = (Position) p2;
                return new Position((a.getX() + b.getX()) / 2L, (a.getY() + b.getY()) / 2L, (a.getZ() + b.getZ()) / 2L);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Rescues platforms whose 3D bounding check failed (e.g. underground/elevated Y outside
     * the station box, or platform slightly outside station XZ) using 3-tier 3D Y-aware scoring (G3):
     * 1) Strict XZ box containment (ranked by Y proximity + XZ center distance),
     * 2) Expanded XZ box (+32 margin, ranked by edge distance + Y proximity),
     * 3) Nearest station within 64 blocks XZ (and |dY| <= 64).
     */
    private static Station findStationByPlatformPosition(Collection<Station> stations, Platform platform,
                                                         Map<Long, Position> stationCenterMemo) {
        Position mid = safeMidPosition(platform);
        if (mid == null || stations == null || stations.isEmpty()) {
            return null;
        }
        double px = mid.getX();
        double py = mid.getY();
        double pz = mid.getZ();
        Station bestStrict = null;
        double bestStrictScore = Double.POSITIVE_INFINITY;
        Station bestMargin = null;
        double bestMarginScore = Double.POSITIVE_INFINITY;
        Station bestNear = null;
        double bestNearScore = Double.POSITIVE_INFINITY;
        for (Station s : stations) {
            if (s == null) continue;
            try {
                double minX = Math.min(s.getMinX(), s.getMaxX());
                double maxX = Math.max(s.getMinX(), s.getMaxX());
                double minZ = Math.min(s.getMinZ(), s.getMaxZ());
                double maxZ = Math.max(s.getMinZ(), s.getMaxZ());
                Position sc = stationCenterMemo != null
                        ? stationCenterMemo.computeIfAbsent(s.getId(), k -> resolveStationCenter(s))
                        : resolveStationCenter(s);
                double cx = (maxX > minX) ? (minX + maxX) * 0.5 : (sc != null ? sc.getX() : minX);
                double cz = (maxZ > minZ) ? (minZ + maxZ) * 0.5 : (sc != null ? sc.getZ() : minZ);
                double cy = sc != null ? sc.getY() : py;
                double dy = py - cy;
                double dyPenalty = (dy * 4.0) * (dy * 4.0);
                double d2 = (px - cx) * (px - cx) + (pz - cz) * (pz - cz);

                boolean hasBox = (maxX > minX || maxZ > minZ);
                if (hasBox && px >= minX && px <= maxX && pz >= minZ && pz <= maxZ) {
                    double score = d2 + dyPenalty;
                    if (score < bestStrictScore) {
                        bestStrictScore = score;
                        bestStrict = s;
                    }
                } else if (hasBox && px >= minX - 32.0 && px <= maxX + 32.0
                        && pz >= minZ - 32.0 && pz <= maxZ + 32.0) {
                    double ex = px < minX ? (minX - px) : (px > maxX ? (px - maxX) : 0.0);
                    double ez = pz < minZ ? (minZ - pz) : (pz > maxZ ? (pz - maxZ) : 0.0);
                    double score = ex * ex + ez * ez + dyPenalty + d2 * 0.05;
                    if (score < bestMarginScore) {
                        bestMarginScore = score;
                        bestMargin = s;
                    }
                } else if (d2 <= 64.0 * 64.0 && Math.abs(dy) <= 64.0) {
                    double score = d2 + dyPenalty;
                    if (score < bestNearScore) {
                        bestNearScore = score;
                        bestNear = s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (bestStrict != null) return bestStrict;
        return bestMargin != null ? bestMargin : bestNear;
    }

    /** Pure-Java 3D station-platform matching helper for unit testing G3 stacked-station accuracy. */
    public static int pickBestStationBy3D(double px, double py, double pz, double[][] boxesAndY) {
        if (boxesAndY == null || boxesAndY.length == 0) return -1;
        int bestStrict = -1;
        double bestStrictScore = Double.POSITIVE_INFINITY;
        int bestMargin = -1;
        double bestMarginScore = Double.POSITIVE_INFINITY;
        int bestNear = -1;
        double bestNearScore = Double.POSITIVE_INFINITY;
        for (int i = 0; i < boxesAndY.length; i++) {
            double[] b = boxesAndY[i];
            if (b == null || b.length < 5) continue;
            double minX = Math.min(b[0], b[2]);
            double maxX = Math.max(b[0], b[2]);
            double minZ = Math.min(b[1], b[3]);
            double maxZ = Math.max(b[1], b[3]);
            double cy = b[4];
            double cx = (minX + maxX) * 0.5;
            double cz = (minZ + maxZ) * 0.5;
            double dy = py - cy;
            double dyPenalty = (dy * 4.0) * (dy * 4.0);
            double d2 = (px - cx) * (px - cx) + (pz - cz) * (pz - cz);
            boolean hasBox = (maxX > minX || maxZ > minZ);
            if (hasBox && px >= minX && px <= maxX && pz >= minZ && pz <= maxZ) {
                double score = d2 + dyPenalty;
                if (score < bestStrictScore) {
                    bestStrictScore = score;
                    bestStrict = i;
                }
            } else if (hasBox && px >= minX - 32.0 && px <= maxX + 32.0
                    && pz >= minZ - 32.0 && pz <= maxZ + 32.0) {
                double ex = px < minX ? (minX - px) : (px > maxX ? (px - maxX) : 0.0);
                double ez = pz < minZ ? (minZ - pz) : (pz > maxZ ? (pz - maxZ) : 0.0);
                double score = ex * ex + ez * ez + dyPenalty + d2 * 0.05;
                if (score < bestMarginScore) {
                    bestMarginScore = score;
                    bestMargin = i;
                }
            } else if (d2 <= 64.0 * 64.0 && Math.abs(dy) <= 64.0) {
                double score = d2 + dyPenalty;
                if (score < bestNearScore) {
                    bestNearScore = score;
                    bestNear = i;
                }
            }
        }
        if (bestStrict >= 0) return bestStrict;
        return bestMargin >= 0 ? bestMargin : bestNear;
    }

    private static long readPlatformId(RoutePlatformData rpd) {
        Object val = readField(rpd, "platformId");
        return val instanceof Number ? ((Number) val).longValue() : 0L;
    }

    private static Position fallbackCenter(Station station) {
        try {
            double x = 0, y = 0, z = 0;
            int n = 0;
            for (Platform p : station.savedRails) {
                Position mid = p.getMidPosition();
                if (mid != null) {
                    x += mid.getX();
                    y += mid.getY();
                    z += mid.getZ();
                    n++;
                }
            }
            if (n > 0) {
                return new Position((long) Math.round(x / n), (long) Math.round(y / n), (long) Math.round(z / n));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public StationNode nearest(double x, double y, double z, double maxDist) {
        StationNode best = null;
        double bestD = maxDist * maxDist;
        for (StationNode sn : stations.values()) {
            double dx = sn.x - x;
            double dy = sn.y - y;
            double dz = sn.z - z;
            double d = dx * dx + dy * dy + dz * dz;
            if (d < bestD) {
                bestD = d;
                best = sn;
            }
        }
        return best;
    }

    /**
     * 把「相隔不远的两个站区」连起来。
     *
     * <p>MTR 里一个换乘站可以是一个 station area 里放好几条线的站台，
     * 也可以是两块相邻但不相连的 area（上下行分站、地上地下分站、
     * 两条线各建一个）。后一种情况下数据里根本没有换乘边，
     * 规划器会把这个换乘当成「不可达」，于是一条能坐的线路也只能给出全程步行。
     * 这里按水平距离补上这些边，换乘成本在 A* 里按「走过去的时间 + 换乘惩罚」算。
     */
    /**
     * 这个站台的中心点。MTR 的 Platform 存的是两端（position1/position2），
     * 中心 = 两端中点；拿不到就退回站点区 center。
     * 用反射是为了不同 MTR 版本（字段在生成的 Schema 里）都能跑。
     */
    static double[] platformPoint(Platform platform, Station station) {
        if (!MetroNavConfig.get().stationPointFromPlatform) {
            platform = null; // 默认只信站点区中心
        }
        if (platform != null) {
            try {
                Object p1 = readField(platform, "position1");
                Object p2 = readField(platform, "position2");
                if (p1 instanceof Position && p2 instanceof Position) {
                    Position a = (Position) p1;
                    Position b = (Position) p2;
                    boolean aUnset = a.getX() == 0 && a.getZ() == 0;
                    boolean bUnset = b.getX() == 0 && b.getZ() == 0;
                    // 两端都没写、或者两端离得离谱（>400 格）都别信：MTR 里没落盘的 Position 是 (0,0,0)，
                    // 拿它算中点会把车站甩到世界原点，导航就会「早一站」「乱认站」。
                    double span = Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
                    if (!aUnset && !bUnset && span <= 400) {
                        double px = (a.getX() + b.getX()) / 2.0;
                        double pz = (a.getZ() + b.getZ()) / 2.0;
                        if (insideStation(station, px, pz)) {
                            return new double[]{px, (a.getY() + b.getY()) / 2.0, pz};
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Object mid = platform.getClass().getMethod("getMidPosition").invoke(platform);
                if (mid instanceof Position) {
                    Position m = (Position) mid;
                    return new double[]{m.getX(), m.getY(), m.getZ()};
                }
            } catch (Throwable ignored) {
            }
        }
        if (station != null) {
            try {
                Position c = station.getCenter();
                if (c != null) {
                    return new double[]{c.getX(), c.getY(), c.getZ()};
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 点是不是在这个站点区的包围盒附近（±64 格容差）；包围盒不可信时放行。 */
    private static boolean insideStation(Station station, double x, double z) {
        if (station == null) {
            return true;
        }
        try {
            double minX = station.getMinX();
            double minZ = station.getMinZ();
            double maxX = station.getMaxX();
            double maxZ = station.getMaxZ();
            if (maxX <= minX || maxZ <= minZ) {
                return true;
            }
            return x >= minX - 64 && x <= maxX + 64 && z >= minZ - 64 && z <= maxZ + 64;
        } catch (Throwable t) {
            return true;
        }
    }

    private static Object readField(Object o, String name) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void buildWalkLinks(RailwayIndex index) {
        double max = MetroNavConfig.get().transferMaxBlocks;
        if (max <= 0) {
            return;
        }
        List<StationNode> all = new ArrayList<>(index.stations.values());
        for (int i = 0; i < all.size(); i++) {
            for (int j = i + 1; j < all.size(); j++) {
                StationNode a = all.get(i);
                StationNode b = all.get(j);
                double d = Math.hypot(a.x - b.x, a.z - b.z);
                if (d <= 1.0 || d > max) {
                    continue;
                }
                index.walkLinks.computeIfAbsent(a.id, k -> new ArrayList<>()).add(new Link(b.id, d));
                index.walkLinks.computeIfAbsent(b.id, k -> new ArrayList<>()).add(new Link(a.id, d));
            }
        }
    }
}
