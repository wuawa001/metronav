package com.metronav;

import com.metronav.nav.NavigationSession;
import com.metronav.nav.RailwayIndex;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.mtr.core.data.ClientData;
import org.mtr.core.data.Data;
import org.mtr.core.data.Depot;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Angle;
import org.mtr.core.tool.Vector;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.data.VehicleExtension;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Lazy-loaded MTR 4.0.5 railway data merger and curved track geometry engine.
 * Only referenced after {@link MtrBridge#available()} returns true.
 *
 * <p>Combines:
 * <ol>
 *   <li>Singleplayer integrated MTR {@link Simulator} direct read-only snapshot (100% stations,
 *       platforms, routes, depot PathData, and rails across the entire dimension on frame 1);</li>
 *   <li>Multiplayer {@code MinecraftClientData.getDashboardInstance()} + {@code getInstance()}
 *       (including {@code simplifiedRoutes}, {@code rails}, and live {@code vehicles} PathData);</li>
 *   <li>Persistent per-world curved rail & hop cache (so explored multiplayer tracks stay curved
 *       even after MTR unloads distant rails from {@code inst.rails} or across restarts);</li>
 *   <li>Angle-aware A* over the cached rail graph for any hop without cached PathData.</li>
 * </ol>
 */
public final class MtrTrackGeometry {
    private MtrTrackGeometry() {}

    private static final int CACHE_MAGIC = 0x4D4E5443; // "MNTC"
    private static final int CACHE_VERSION = 1;
    private static final double CURVE_SAMPLE_STEP = 8.0;
    private static final double CURVE_SIMPLIFY_EPS = 1.25;
    private static final int MAX_ASTAR_EXPANSIONS = 6000;
    private static final long DISK_SAVE_INTERVAL_MS = 15000L;

    public static final class PosKey {
        public final long x, y, z;

        public PosKey(long x, long y, long z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public static PosKey of(Position p) {
            return new PosKey(p.getX(), p.getY(), p.getZ());
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PosKey)) return false;
            PosKey k = (PosKey) o;
            return x == k.x && y == k.y && z == k.z;
        }

        @Override
        public int hashCode() {
            long h = x * 73856093L ^ y * 19349663L ^ z * 83492791L;
            return (int) (h ^ (h >>> 32));
        }
    }

    public static final class CachedRail {
        public final String hexId;
        public final PosKey pos1;
        public final PosKey pos2;
        public final int angle1; // Angle.ordinal() 0..15, or -1 if unknown
        public final int angle2;
        public final boolean allow1To2;
        public final boolean allow2To1;
        public final boolean canTurnBack;
        public final double length;
        /** Sampled points [x, y, z] strictly ordered from pos1 -> pos2. */
        public final double[][] samples;

        public CachedRail(String hexId, PosKey pos1, PosKey pos2, int angle1, int angle2,
                          boolean allow1To2, boolean allow2To1, boolean canTurnBack,
                          double length, double[][] samples) {
            this.hexId = hexId;
            this.pos1 = pos1;
            this.pos2 = pos2;
            this.angle1 = angle1;
            this.angle2 = angle2;
            this.allow1To2 = allow1To2;
            this.allow2To1 = allow2To1;
            this.canTurnBack = canTurnBack;
            this.length = length;
            this.samples = samples;
        }
    }

    private static final Object CACHE_LOCK = new Object();
    private static String currentWorldKey = "";
    private static final Map<String, CachedRail> cachedRails = new LinkedHashMap<>();
    /** Key: platA_id + "->" + platB_id -> simplified curve polyline [x, y, z]. */
    private static final Map<String, List<double[]>> cachedHops = new LinkedHashMap<>();
    /** Key: platA_id + "->" + platB_id -> failed rail A* rail-count watermark (avoids retrying until new rails arrive). */
    private static final Map<String, Integer> failedHopRailCount = new HashMap<>();
    private static boolean cacheDirty = false;
    private static long lastDiskSaveMs = 0L;
    private static String lastDebugSignature = "";
    private static volatile boolean simReflectChecked = false;
    private static Field simInitMainField = null;
    private static Field simListField = null;

    private static final class SnapshotData extends Data {
        // Concrete read-only carrier copied from Simulator on its own thread.
    }

    /** Returns true when singleplayer integrated MTR Simulator is active for the current dimension. */
    public static boolean hasIntegratedSimulator(Minecraft mc) {
        return findIntegratedSimulator(mc) != null;
    }

    /**
     * O(1) lightweight change fingerprint (zero Simulator blocking, zero allocations).
     * Allows MapScreen/NavScreen idle ticks to skip redundant RailwayIndex rebuilds.
     */
    public static long fastFingerprint(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return 0L;
        }
        long h = 1469598103934665603L;
        try {
            ResourceLocation dim = mc.level.dimension() != null ? mc.level.dimension().location() : null;
            if (dim != null) {
                h = (h ^ dim.hashCode()) * 1099511628211L;
            }
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null) {
                h = (h ^ (inst.stations != null ? inst.stations.size() : 0)) * 1099511628211L;
                h = (h ^ (inst.routes != null ? inst.routes.size() : 0)) * 1099511628211L;
                h = (h ^ (inst.simplifiedRoutes != null ? inst.simplifiedRoutes.size() : 0)) * 1099511628211L;
                h = (h ^ (inst.rails != null ? inst.rails.size() : 0)) * 1099511628211L;
            }
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            if (dash != null) {
                h = (h ^ (dash.stations != null ? dash.stations.size() : 0)) * 1099511628211L;
                h = (h ^ (dash.routes != null ? dash.routes.size() : 0)) * 1099511628211L;
            }
            Simulator sim = findIntegratedSimulator(mc);
            if (sim != null) {
                h = (h ^ (sim.stations != null ? sim.stations.size() : 0)) * 1099511628211L;
                h = (h ^ (sim.routes != null ? sim.routes.size() : 0)) * 1099511628211L;
                h = (h ^ (sim.rails != null ? sim.rails.size() : 0)) * 1099511628211L;
            }
            synchronized (CACHE_LOCK) {
                h = (h ^ cachedHops.size()) * 1099511628211L;
                h = (h ^ cachedRails.size()) * 1099511628211L;
            }
        } catch (Throwable ignored) {
        }
        return h;
    }

    /** Passively harvests loaded rails & live vehicle PathData on multiplayer/singleplayer ticks. */
    public static boolean harvestClientData(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return false;
        }
        ensureWorldCache(mc);
        boolean learned = false;
        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst == null) {
                return false;
            }
            synchronized (CACHE_LOCK) {
                if (inst.rails != null && !inst.rails.isEmpty()) {
                    for (Rail r : inst.rails) {
                        if (harvestRailLocked(r)) {
                            learned = true;
                        }
                    }
                }
                if (inst.vehicles != null && !inst.vehicles.isEmpty()) {
                    for (VehicleExtension v : inst.vehicles) {
                        if (v == null || v.vehicleExtraData == null || v.vehicleExtraData.immutablePath == null) {
                            continue;
                        }
                        if (harvestPathListLocked(v.vehicleExtraData.immutablePath, 0L, null)) {
                            learned = true;
                        }
                    }
                }
                if (learned) {
                    cacheDirty = true;
                }
                maybeFlushDiskCacheLocked(mc);
            }
        } catch (Throwable ignored) {
        }
        return learned;
    }

    /**
     * Builds the most complete {@link RailwayIndex} possible from all available MTR sources
     * (singleplayer Simulator + dashboardInstance + clientInstance) and populates real curved
     * track polylines on every route hop.
     */
    public static RailwayIndex buildFullIndex(Minecraft mc) {
        ensureWorldCache(mc);
        List<Data> sources = new ArrayList<>(3);
        Data simSnap = snapshotIntegratedSimulator(mc);
        if (simSnap != null) {
            sources.add(simSnap);
        }
        try {
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            if (dash != null) {
                sources.add(dash);
            }
        } catch (Throwable ignored) {
        }
        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null) {
                sources.add(inst);
            }
        } catch (Throwable ignored) {
        }

        RailwayIndex index = RailwayIndex.buildMerged(sources);
        if (index.routes.isEmpty()) {
            return index;
        }

        // Collect all platforms, depots, rails, and live vehicle paths across sources
        Map<Long, Platform> platformById = new HashMap<>();
        List<Depot> allDepots = new ArrayList<>();
        for (Data src : sources) {
            if (src == null) continue;
            if (src.platforms != null) {
                for (Platform p : src.platforms) {
                    if (p != null) platformById.putIfAbsent(p.getId(), p);
                }
            }
            if (src.platformIdMap != null) {
                for (Platform p : src.platformIdMap.values()) {
                    if (p != null) platformById.putIfAbsent(p.getId(), p);
                }
            }
            if (src.depots != null) {
                for (Depot d : src.depots) {
                    if (d != null) allDepots.add(d);
                }
            }
        }

        synchronized (CACHE_LOCK) {
            for (Data src : sources) {
                if (src != null && src.rails != null) {
                    for (Rail r : src.rails) {
                        if (harvestRailLocked(r)) {
                            cacheDirty = true;
                        }
                    }
                }
            }
            try {
                MinecraftClientData inst = MinecraftClientData.getInstance();
                if (inst != null && inst.vehicles != null) {
                    for (VehicleExtension v : inst.vehicles) {
                        if (v != null && v.vehicleExtraData != null && v.vehicleExtraData.immutablePath != null) {
                            if (harvestPathListLocked(v.vehicleExtraData.immutablePath, 0L, platformById)) {
                                cacheDirty = true;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            // Extract exact server-generated Depot paths (covers 100% of routes in singleplayer!)
            for (Depot d : allDepots) {
                try {
                    List<PathData> dp = d.getPath();
                    if (dp == null || dp.isEmpty()) continue;
                    long firstPid = findDepotFirstPlatformId(d, sources);
                    if (harvestPathListLocked(dp, firstPid, platformById)) {
                        cacheDirty = true;
                    }
                } catch (Throwable ignored) {
                }
            }

            populateRouteCurvesLocked(index, platformById);
            maybeFlushDiskCacheLocked(mc);
        }

        String sig = index.stations.size() + "/" + index.routes.size()
                + "/" + index.fullRoutesLoaded + "/" + index.simplifiedRoutesRecovered
                + "/" + index.curvedHopsLoaded + "/" + index.totalHopsLoaded
                + "/" + cachedRails.size() + "/" + (simSnap != null);
        if (!sig.equals(lastDebugSignature)) {
            lastDebugSignature = sig;
            NavigationSession.debugLog("RailwayIndex loaded: stations=" + index.stations.size()
                    + " routes=" + index.routes.size()
                    + " (full=" + index.fullRoutesLoaded + ", simplified=" + index.simplifiedRoutesRecovered + ")"
                    + " curves=" + index.curvedHopsLoaded + "/" + index.totalHopsLoaded
                    + " cachedRails=" + cachedRails.size()
                    + " simDirect=" + (simSnap != null));
        }
        return index;
    }

    private static long findDepotFirstPlatformId(Depot depot, List<Data> sources) {
        try {
            if (depot.routes != null && !depot.routes.isEmpty()) {
                Route first = depot.routes.get(0);
                long pid = firstPlatformIdOfRoute(first);
                if (pid != 0L) return pid;
            }
            if (depot.getRouteIds() != null && !depot.getRouteIds().isEmpty()) {
                long firstRid = depot.getRouteIds().getLong(0);
                for (Data src : sources) {
                    if (src != null && src.routeIdMap != null) {
                        Route r = src.routeIdMap.get(firstRid);
                        long pid = firstPlatformIdOfRoute(r);
                        if (pid != 0L) return pid;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static long firstPlatformIdOfRoute(Route r) {
        if (r == null) return 0L;
        try {
            List<RoutePlatformData> rpds = r.getRoutePlatforms();
            if (rpds == null || rpds.isEmpty()) return 0L;
            RoutePlatformData rpd = rpds.get(0);
            if (rpd == null) return 0L;
            Platform p = rpd.getPlatform();
            if (p != null) return p.getId();
            Object v = readField(rpd, "platformId");
            return v instanceof Number ? ((Number) v).longValue() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void populateRouteCurvesLocked(RailwayIndex index, Map<Long, Platform> platformById) {
        Map<PosKey, List<CachedRail>> railAdj = null;
        int railCount = cachedRails.size();
        // Station-pair curve fallback (same color) for multiplayer corridors where only one direction was observed
        Map<String, List<double[]>> stationColorCurve = new HashMap<>();

        int totalHops = 0;
        int curvedHops = 0;

        for (RailwayIndex.RouteNode rn : index.routes.values()) {
            rn.hopCurves.clear();
            int n = rn.stationIds.size();
            if (n < 2) continue;
            int hopCount = rn.circular ? n : (n - 1);
            for (int i = 0; i < hopCount; i++) {
                totalHops++;
                int j = (i + 1) % n;
                long pA = i < rn.platformIds.size() ? rn.platformIds.get(i) : 0L;
                long pB = j < rn.platformIds.size() ? rn.platformIds.get(j) : 0L;
                List<double[]> curve = null;
                if (pA != 0L && pB != 0L) {
                    String hopKey = pA + "->" + pB;
                    curve = cachedHops.get(hopKey);
                    if (curve == null && railCount > 0) {
                        Integer failedAt = failedHopRailCount.get(hopKey);
                        if (failedAt == null || failedAt.intValue() != railCount) {
                            Platform platA = platformById.get(pA);
                            Platform platB = platformById.get(pB);
                            if (platA != null && platB != null) {
                                if (railAdj == null) {
                                    railAdj = buildAdjacency(cachedRails.values());
                                }
                                curve = findRailGraphPath(platA, platB, railAdj);
                                if (curve != null && curve.size() >= 2) {
                                    cachedHops.put(hopKey, curve);
                                    failedHopRailCount.remove(hopKey);
                                    cacheDirty = true;
                                } else {
                                    failedHopRailCount.put(hopKey, railCount);
                                }
                            }
                        }
                    }
                }
                if (curve != null && curve.size() >= 2) {
                    rn.hopCurves.add(curve);
                    curvedHops++;
                    long sA = rn.stationIds.get(i);
                    long sB = rn.stationIds.get(j);
                    stationColorCurve.putIfAbsent(sA + ">" + sB + "|" + (rn.color & 0xFFFFFF), curve);
                } else {
                    rn.hopCurves.add(null);
                }
            }
        }

        // Second pass: if a route hop still has no curve (e.g. multiplayer single observed direction),
        // reuse the reverse of an already-observed curve between the exact same stations & line color.
        for (RailwayIndex.RouteNode rn : index.routes.values()) {
            int n = rn.stationIds.size();
            for (int i = 0; i < rn.hopCurves.size(); i++) {
                if (rn.hopCurves.get(i) != null) continue;
                int j = (i + 1) % n;
                long sA = rn.stationIds.get(i);
                long sB = rn.stationIds.get(j);
                int col = rn.color & 0xFFFFFF;
                List<double[]> same = stationColorCurve.get(sA + ">" + sB + "|" + col);
                if (same != null && same.size() >= 2) {
                    rn.hopCurves.set(i, same);
                    curvedHops++;
                    continue;
                }
                List<double[]> rev = stationColorCurve.get(sB + ">" + sA + "|" + col);
                if (rev != null && rev.size() >= 2) {
                    List<double[]> flipped = new ArrayList<>(rev.size());
                    for (int k = rev.size() - 1; k >= 0; k--) {
                        flipped.add(rev.get(k));
                    }
                    rn.hopCurves.set(i, flipped);
                    curvedHops++;
                }
            }
        }

        index.totalHopsLoaded = totalHops;
        index.curvedHopsLoaded = curvedHops;
    }

    /** Builds rail adjacency map keyed by endpoint PosKey. */
    public static Map<PosKey, List<CachedRail>> buildAdjacency(Iterable<CachedRail> rails) {
        Map<PosKey, List<CachedRail>> adj = new HashMap<>();
        for (CachedRail r : rails) {
            if (r == null || r.pos1 == null || r.pos2 == null) continue;
            adj.computeIfAbsent(r.pos1, k -> new ArrayList<>(2)).add(r);
            adj.computeIfAbsent(r.pos2, k -> new ArrayList<>(2)).add(r);
        }
        return adj;
    }

    private static final class SearchKey {
        final PosKey pos;
        final int angle; // required outgoing start angle (-1 = any)

        SearchKey(PosKey pos, int angle) {
            this.pos = pos;
            this.angle = angle;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SearchKey)) return false;
            SearchKey k = (SearchKey) o;
            return angle == k.angle && Objects.equals(pos, k.pos);
        }

        @Override
        public int hashCode() {
            return pos.hashCode() * 31 + angle;
        }
    }

    private static final class SearchNode {
        final SearchKey key;
        final double g;
        final double f;
        final SearchNode prev;
        final CachedRail rail;
        final boolean forward; // true = pos1 -> pos2, false = pos2 -> pos1

        SearchNode(SearchKey key, double g, double f, SearchNode prev, CachedRail rail, boolean forward) {
            this.key = key;
            this.g = g;
            this.f = f;
            this.prev = prev;
            this.rail = rail;
            this.forward = forward;
        }
    }

    /**
     * Angle-aware bounded A* on the cached MTR rail graph between Platform A and Platform B.
     * Follows MTR's switch continuity rule (outgoing rail startAngle must match incoming facing,
     * unless the rail permits turnback).
     */
    private static List<double[]> findRailGraphPath(Platform platA, Platform platB, Map<PosKey, List<CachedRail>> adj) {
        PosKey[] aEnds = platformEndpoints(platA);
        PosKey[] bEnds = platformEndpoints(platB);
        if (aEnds == null || bEnds == null) {
            return null;
        }
        return findRailGraphPath(aEnds[0], aEnds[1], bEnds[0], bEnds[1], adj);
    }

    /** Pure-data rail graph A* entry point (unit-testable without live Minecraft/MTR instances). */
    public static List<double[]> findRailGraphPath(PosKey a1, PosKey a2, PosKey b1, PosKey b2,
                                                   Map<PosKey, List<CachedRail>> adj) {
        if (a1 == null || a2 == null || b1 == null || b2 == null || adj == null || adj.isEmpty()) {
            return null;
        }
        double gx = (b1.x + b2.x) * 0.5 + 0.5;
        double gy = (b1.y + b2.y) * 0.5;
        double gz = (b1.z + b2.z) * 0.5 + 0.5;
        double sx = (a1.x + a2.x) * 0.5 + 0.5;
        double sy = (a1.y + a2.y) * 0.5;
        double sz = (a1.z + a2.z) * 0.5 + 0.5;

        PriorityQueue<SearchNode> pq = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        Map<SearchKey, Double> bestG = new HashMap<>();

        // Seed both endpoints of platform A with unconstrained initial angle
        for (PosKey startPos : new PosKey[]{a1, a2}) {
            SearchKey sk = new SearchKey(startPos, -1);
            double h = Math.hypot(startPos.x + 0.5 - gx, startPos.z + 0.5 - gz);
            bestG.put(sk, 0.0);
            pq.add(new SearchNode(sk, 0.0, h, null, null, true));
        }

        SearchNode goal = null;
        int expanded = 0;
        while (!pq.isEmpty() && expanded < MAX_ASTAR_EXPANSIONS) {
            SearchNode cur = pq.poll();
            if (cur.g > bestG.getOrDefault(cur.key, Double.POSITIVE_INFINITY) + 1e-6) {
                continue;
            }
            if ((cur.key.pos.equals(b1) || cur.key.pos.equals(b2)) && cur.prev != null) {
                goal = cur;
                break;
            }
            expanded++;
            List<CachedRail> edges = adj.get(cur.key.pos);
            if (edges == null) continue;
            for (CachedRail r : edges) {
                boolean fwd;
                PosKey nextPos;
                int startAng;
                int endAng;
                boolean allowed;
                if (cur.key.pos.equals(r.pos1)) {
                    fwd = true;
                    nextPos = r.pos2;
                    startAng = r.angle1;
                    endAng = r.angle2;
                    allowed = r.allow1To2;
                } else if (cur.key.pos.equals(r.pos2)) {
                    fwd = false;
                    nextPos = r.pos1;
                    startAng = r.angle2;
                    endAng = r.angle1;
                    allowed = r.allow2To1;
                } else {
                    continue;
                }
                if (!allowed) continue;
                // Avoid oscillating directly back onto the starting platform rail
                if (cur.prev == null && (nextPos.equals(a1) || nextPos.equals(a2))) {
                    continue;
                }
                if (cur.key.angle >= 0 && startAng >= 0 && cur.key.angle != startAng && !r.canTurnBack) {
                    continue;
                }
                int nextAngle = endAng >= 0 ? ((endAng + 8) & 15) : -1;
                double ng = cur.g + Math.max(0.5, r.length);
                SearchKey nk = new SearchKey(nextPos, nextAngle);
                if (ng < bestG.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                    bestG.put(nk, ng);
                    double h = Math.hypot(nextPos.x + 0.5 - gx, nextPos.z + 0.5 - gz);
                    pq.add(new SearchNode(nk, ng, ng + h, cur, r, fwd));
                }
            }
        }

        if (goal == null) {
            return null;
        }
        List<SearchNode> chain = new ArrayList<>();
        for (SearchNode n = goal; n != null && n.rail != null; n = n.prev) {
            chain.add(n);
        }
        Collections.reverse(chain);
        if (chain.isEmpty()) {
            return null;
        }

        List<double[]> raw = new ArrayList<>();
        appendPointDedup(raw, sx, sy, sz);
        for (SearchNode step : chain) {
            double[][] pts = step.rail.samples;
            if (pts == null || pts.length == 0) continue;
            if (step.forward) {
                for (double[] p : pts) {
                    appendPointDedup(raw, p[0], p[1], p[2]);
                }
            } else {
                for (int k = pts.length - 1; k >= 0; k--) {
                    double[] p = pts[k];
                    appendPointDedup(raw, p[0], p[1], p[2]);
                }
            }
        }
        appendPointDedup(raw, gx, gy, gz);
        if (raw.size() < 2) {
            return null;
        }
        return simplifyPolyline(raw, CURVE_SIMPLIFY_EPS);
    }

    private static boolean harvestRailLocked(Rail rail) {
        if (rail == null) return false;
        try {
            String hexId = rail.getHexId();
            if (hexId == null || hexId.isEmpty() || cachedRails.containsKey(hexId)) {
                return false;
            }
            if (rail.railMath == null) {
                return false;
            }
            double len = rail.railMath.getLength();
            if (!Double.isFinite(len) || len <= 0.05 || len > 50000.0) {
                return false;
            }
            Position p1 = (Position) readField(rail, "position1");
            Position p2 = (Position) readField(rail, "position2");
            if (p1 == null || p2 == null) {
                return false;
            }
            Angle a1 = rail.getStartAngle(p1);
            Angle a2 = rail.getStartAngle(p2);
            boolean allow12 = rail.getSpeedLimitMetersPerMillisecond(p1) > 0.0;
            boolean allow21 = rail.getSpeedLimitMetersPerMillisecond(p2) > 0.0;
            // Detect whether RailMath.getPosition(0, false) aligns with p1 or p2
            Vector v0 = rail.railMath.getPosition(0.0, false);
            double dTo1 = v0 != null ? Math.hypot(v0.x - (p1.getX() + 0.5), v0.z - (p1.getZ() + 0.5)) : 0.0;
            double dTo2 = v0 != null ? Math.hypot(v0.x - (p2.getX() + 0.5), v0.z - (p2.getZ() + 0.5)) : 1.0;
            boolean reversed = dTo2 < dTo1;

            int steps = Math.max(1, Math.min(256, (int) Math.ceil(len / CURVE_SAMPLE_STEP)));
            List<double[]> raw = new ArrayList<>(steps + 1);
            for (int s = 0; s <= steps; s++) {
                Vector v = rail.railMath.getPosition(len * s / steps, reversed);
                if (v != null && Double.isFinite(v.x) && Double.isFinite(v.z)) {
                    appendPointDedup(raw, v.x, v.y, v.z);
                }
            }
            if (raw.size() < 2) {
                return false;
            }
            List<double[]> simp = simplifyPolyline(raw, 0.75);
            double[][] arr = new double[simp.size()][];
            for (int i = 0; i < simp.size(); i++) {
                arr[i] = simp.get(i);
            }
            cachedRails.put(hexId, new CachedRail(
                    hexId, PosKey.of(p1), PosKey.of(p2),
                    a1 != null ? a1.ordinal() : -1,
                    a2 != null ? a2.ordinal() : -1,
                    allow12, allow21, rail.canTurnBack(), len, arr));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Extracts curved hop polylines AND individual rail segments from a {@code List<PathData>}
     * (from {@link Depot#getPath()} or {@link VehicleExtension#vehicleExtraData}).
     */
    private static boolean harvestPathListLocked(List<PathData> path, long leadingFirstPlatformId,
                                                 Map<Long, Platform> platformById) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        boolean learned = false;
        List<Integer> stopIdxs = new ArrayList<>();
        for (int i = 0; i < path.size(); i++) {
            PathData pd = path.get(i);
            if (pd == null) continue;
            if (harvestPathDataRailLocked(pd)) {
                learned = true;
            }
            if (pd.getSavedRailBaseId() != 0L) {
                stopIdxs.add(i);
            }
        }
        if (stopIdxs.isEmpty()) {
            return learned;
        }

        // First hop of a Depot: Depot.path[0] starts right after the first platform of route 0.
        if (leadingFirstPlatformId != 0L) {
            int firstStopIdx = stopIdxs.get(0);
            long targetPid = path.get(firstStopIdx).getSavedRailBaseId();
            if (targetPid != 0L && targetPid != leadingFirstPlatformId) {
                String hopKey = leadingFirstPlatformId + "->" + targetPid;
                if (!cachedHops.containsKey(hopKey)) {
                    double[] startMid = platformMidPoint(platformById != null ? platformById.get(leadingFirstPlatformId) : null);
                    List<double[]> curve = samplePathHop(path, 0, firstStopIdx, startMid, false);
                    if (curve != null && curve.size() >= 2) {
                        cachedHops.put(hopKey, curve);
                        learned = true;
                    }
                }
            }
        }

        for (int k = 0; k + 1 < stopIdxs.size(); k++) {
            int a = stopIdxs.get(k);
            int b = stopIdxs.get(k + 1);
            long pA = path.get(a).getSavedRailBaseId();
            long pB = path.get(b).getSavedRailBaseId();
            if (pA == 0L || pB == 0L || pA == pB) continue;
            String hopKey = pA + "->" + pB;
            if (cachedHops.containsKey(hopKey)) continue;
            List<double[]> curve = samplePathHop(path, a, b, null, true);
            if (curve != null && curve.size() >= 2) {
                cachedHops.put(hopKey, curve);
                learned = true;
            }
        }
        return learned;
    }

    private static boolean harvestPathDataRailLocked(PathData pd) {
        try {
            Rail r = pd.getRail();
            if (r != null) {
                return harvestRailLocked(r);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static List<double[]> samplePathHop(List<PathData> path, int startIdx, int endIdx,
                                                double[] leadingStartPt, boolean trimStartPlatform) {
        List<double[]> raw = new ArrayList<>();
        if (leadingStartPt != null) {
            appendPointDedup(raw, leadingStartPt[0], leadingStartPt[1], leadingStartPt[2]);
        }
        for (int idx = startIdx; idx <= endIdx; idx++) {
            PathData pd = path.get(idx);
            if (pd == null) continue;
            double len;
            try {
                len = pd.getRailLength();
            } catch (Throwable t) {
                continue;
            }
            if (!Double.isFinite(len) || len <= 0.05 || len > 50000.0) {
                continue;
            }
            double fromD = (idx == startIdx && trimStartPlatform && pd.getSavedRailBaseId() != 0L) ? len * 0.5 : 0.0;
            double toD = (idx == endIdx && pd.getSavedRailBaseId() != 0L) ? len * 0.5 : len;
            double span = toD - fromD;
            if (span <= 0.05) {
                Vector v = safePathPos(pd, toD);
                if (v != null) appendPointDedup(raw, v.x, v.y, v.z);
                continue;
            }
            int steps = Math.max(1, Math.min(256, (int) Math.ceil(span / CURVE_SAMPLE_STEP)));
            for (int s = 0; s <= steps; s++) {
                double d = fromD + span * s / steps;
                Vector v = safePathPos(pd, d);
                if (v != null) {
                    appendPointDedup(raw, v.x, v.y, v.z);
                }
            }
        }
        if (raw.size() < 2) {
            return null;
        }
        return simplifyPolyline(raw, CURVE_SIMPLIFY_EPS);
    }

    private static Vector safePathPos(PathData pd, double dist) {
        try {
            Vector v = pd.getPosition(dist);
            if (v != null && Double.isFinite(v.x) && Double.isFinite(v.z)) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void appendPointDedup(List<double[]> pts, double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(z)) return;
        if (!pts.isEmpty()) {
            double[] last = pts.get(pts.size() - 1);
            if (Math.hypot(x - last[0], z - last[2]) < 0.35) {
                return;
            }
        }
        pts.add(new double[]{x, Double.isFinite(y) ? y : 64.0, z});
    }

    /** Douglas-Peucker polyline simplification in XZ plane (preserves curve fidelity, slashes vertex count). */
    public static List<double[]> simplifyPolyline(List<double[]> pts, double epsilon) {
        if (pts == null || pts.size() <= 2) {
            return pts == null ? Collections.emptyList() : new ArrayList<>(pts);
        }
        int n = pts.size();
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        dpMark(pts, 0, n - 1, epsilon * epsilon, keep);
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (keep[i]) out.add(pts.get(i));
        }
        return out;
    }

    private static void dpMark(List<double[]> pts, int first, int last, double eps2, boolean[] keep) {
        if (last - first <= 1) return;
        double[] a = pts.get(first);
        double[] b = pts.get(last);
        double dx = b[0] - a[0];
        double dz = b[2] - a[2];
        double len2 = dx * dx + dz * dz;
        double maxD2 = -1.0;
        int bestIdx = -1;
        for (int i = first + 1; i < last; i++) {
            double[] p = pts.get(i);
            double d2;
            if (len2 < 1e-8) {
                double ex = p[0] - a[0];
                double ez = p[2] - a[2];
                d2 = ex * ex + ez * ez;
            } else {
                double t = ((p[0] - a[0]) * dx + (p[2] - a[2]) * dz) / len2;
                if (t < 0.0) t = 0.0;
                else if (t > 1.0) t = 1.0;
                double ex = p[0] - (a[0] + t * dx);
                double ez = p[2] - (a[2] + t * dz);
                d2 = ex * ex + ez * ez;
            }
            if (d2 > maxD2) {
                maxD2 = d2;
                bestIdx = i;
            }
        }
        if (bestIdx > first && maxD2 > eps2) {
            keep[bestIdx] = true;
            dpMark(pts, first, bestIdx, eps2, keep);
            dpMark(pts, bestIdx, last, eps2, keep);
        }
    }

    private static PosKey[] platformEndpoints(Platform p) {
        if (p == null) return null;
        Object o1 = readField(p, "position1");
        Object o2 = readField(p, "position2");
        if (o1 instanceof Position && o2 instanceof Position) {
            return new PosKey[]{PosKey.of((Position) o1), PosKey.of((Position) o2)};
        }
        return null;
    }

    private static double[] platformMidPoint(Platform p) {
        if (p == null) return null;
        try {
            Position mid = p.getMidPosition();
            if (mid != null) {
                return new double[]{mid.getX() + 0.5, mid.getY(), mid.getZ() + 0.5};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static Simulator findIntegratedSimulator(Minecraft mc) {
        if (mc == null || mc.getSingleplayerServer() == null || mc.level == null) {
            return null;
        }
        try {
            ResourceLocation dimLoc = mc.level.dimension() != null ? mc.level.dimension().location() : null;
            if (dimLoc == null) return null;
            String targetDim = dimLoc.getNamespace() + "/" + dimLoc.getPath();

            if (!simReflectChecked) {
                try {
                    Class<?> initClass = Class.forName("org.mtr.mod.Init");
                    Field mf = initClass.getDeclaredField("main");
                    mf.setAccessible(true);
                    simInitMainField = mf;
                } catch (Throwable ignored) {
                }
                simReflectChecked = true;
            }
            Field mf = simInitMainField;
            if (mf == null) return null;
            Object mainObj = mf.get(null);
            if (mainObj == null) return null;

            Field sf = simListField;
            if (sf == null) {
                sf = mainObj.getClass().getDeclaredField("simulators");
                sf.setAccessible(true);
                simListField = sf;
            }
            Object simsObj = sf.get(mainObj);
            if (!(simsObj instanceof Iterable)) return null;
            for (Object item : (Iterable<?>) simsObj) {
                if (item instanceof Simulator) {
                    Simulator sim = (Simulator) item;
                    if (targetDim.equals(sim.dimension)) {
                        return sim;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Safely snapshots the integrated server's Simulator collections on its own thread. */
    private static Data snapshotIntegratedSimulator(Minecraft mc) {
        Simulator sim = findIntegratedSimulator(mc);
        if (sim == null) {
            return null;
        }
        SnapshotData snap = new SnapshotData();
        CountDownLatch latch = new CountDownLatch(1);
        try {
            sim.run(() -> {
                try {
                    snap.stations.addAll(sim.stations);
                    snap.platforms.addAll(sim.platforms);
                    snap.routes.addAll(sim.routes);
                    snap.depots.addAll(sim.depots);
                    snap.rails.addAll(sim.rails);
                    snap.stationIdMap.putAll(sim.stationIdMap);
                    snap.platformIdMap.putAll(sim.platformIdMap);
                    snap.routeIdMap.putAll(sim.routeIdMap);
                    snap.depotIdMap.putAll(sim.depotIdMap);
                    snap.platformIdToPosition.putAll(sim.platformIdToPosition);
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            });
            if (latch.await(150L, TimeUnit.MILLISECONDS)) {
                return snap;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String computeWorldKey(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return "";
        }
        String dim = mc.level.dimension() != null ? mc.level.dimension().location().toString() : "unknown";
        String srv = "local";
        try {
            if (mc.getCurrentServer() != null && mc.getCurrentServer().ip != null) {
                srv = "mp_" + mc.getCurrentServer().ip;
            } else if (mc.getSingleplayerServer() != null && mc.getSingleplayerServer().getWorldData() != null) {
                srv = "sp_" + mc.getSingleplayerServer().getWorldData().getLevelName();
            }
        } catch (Throwable ignored) {
        }
        return srv + "|" + dim;
    }

    private static void ensureWorldCache(Minecraft mc) {
        String key = computeWorldKey(mc);
        if (key.isEmpty()) return;
        synchronized (CACHE_LOCK) {
            if (key.equals(currentWorldKey)) {
                return;
            }
            if (!currentWorldKey.isEmpty() && cacheDirty) {
                saveDiskCacheLocked(mc, currentWorldKey);
            }
            currentWorldKey = key;
            cachedRails.clear();
            cachedHops.clear();
            failedHopRailCount.clear();
            cacheDirty = false;
            lastDebugSignature = "";
            loadDiskCacheLocked(mc, key);
        }
    }

    private static Path cacheFileFor(Minecraft mc, String key) {
        if (mc == null || mc.gameDirectory == null || key == null || key.isEmpty()) {
            return null;
        }
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 96) {
            safe = safe.substring(0, 72) + "_" + Integer.toHexString(key.hashCode());
        }
        return mc.gameDirectory.toPath().resolve("config").resolve("metronav-tracks").resolve(safe + ".bin");
    }

    private static void maybeFlushDiskCacheLocked(Minecraft mc) {
        if (!cacheDirty || currentWorldKey.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (now - lastDiskSaveMs < DISK_SAVE_INTERVAL_MS) return;
        lastDiskSaveMs = now;
        saveDiskCacheLocked(mc, currentWorldKey);
    }

    private static void saveDiskCacheLocked(Minecraft mc, String key) {
        Path file = cacheFileFor(mc, key);
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(CACHE_MAGIC);
                out.writeInt(CACHE_VERSION);
                out.writeInt(cachedRails.size());
                for (CachedRail r : cachedRails.values()) {
                    out.writeUTF(r.hexId);
                    out.writeLong(r.pos1.x);
                    out.writeLong(r.pos1.y);
                    out.writeLong(r.pos1.z);
                    out.writeLong(r.pos2.x);
                    out.writeLong(r.pos2.y);
                    out.writeLong(r.pos2.z);
                    out.writeByte(r.angle1);
                    out.writeByte(r.angle2);
                    int flags = (r.allow1To2 ? 1 : 0) | (r.allow2To1 ? 2 : 0) | (r.canTurnBack ? 4 : 0);
                    out.writeByte(flags);
                    out.writeDouble(r.length);
                    out.writeShort(r.samples.length);
                    for (double[] p : r.samples) {
                        out.writeFloat((float) p[0]);
                        out.writeFloat((float) p[1]);
                        out.writeFloat((float) p[2]);
                    }
                }
                out.writeInt(cachedHops.size());
                for (Map.Entry<String, List<double[]>> e : cachedHops.entrySet()) {
                    out.writeUTF(e.getKey());
                    List<double[]> pts = e.getValue();
                    out.writeShort(pts.size());
                    for (double[] p : pts) {
                        out.writeFloat((float) p[0]);
                        out.writeFloat((float) p[1]);
                        out.writeFloat((float) p[2]);
                    }
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            cacheDirty = false;
        } catch (Throwable ignored) {
        }
    }

    private static void loadDiskCacheLocked(Minecraft mc, String key) {
        Path file = cacheFileFor(mc, key);
        if (file == null || !Files.isRegularFile(file)) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != CACHE_MAGIC || in.readInt() != CACHE_VERSION) {
                return;
            }
            int railCnt = in.readInt();
            if (railCnt < 0 || railCnt > 200000) return;
            for (int i = 0; i < railCnt; i++) {
                String hex = in.readUTF();
                PosKey p1 = new PosKey(in.readLong(), in.readLong(), in.readLong());
                PosKey p2 = new PosKey(in.readLong(), in.readLong(), in.readLong());
                int a1 = in.readByte();
                int a2 = in.readByte();
                int flags = in.readByte();
                double len = in.readDouble();
                int sc = in.readUnsignedShort();
                double[][] samples = new double[sc][3];
                for (int k = 0; k < sc; k++) {
                    samples[k][0] = in.readFloat();
                    samples[k][1] = in.readFloat();
                    samples[k][2] = in.readFloat();
                }
                cachedRails.put(hex, new CachedRail(
                        hex, p1, p2, a1, a2,
                        (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                        len, samples));
            }
            int hopCnt = in.readInt();
            if (hopCnt < 0 || hopCnt > 50000) return;
            for (int i = 0; i < hopCnt; i++) {
                String hopKey = in.readUTF();
                int pc = in.readUnsignedShort();
                List<double[]> pts = new ArrayList<>(pc);
                for (int k = 0; k < pc; k++) {
                    pts.add(new double[]{in.readFloat(), in.readFloat(), in.readFloat()});
                }
                if (pts.size() >= 2) {
                    cachedHops.put(hopKey, pts);
                }
            }
        } catch (Throwable ignored) {
            cachedRails.clear();
            cachedHops.clear();
        }
    }

    private static Object readField(Object o, String name) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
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
}
