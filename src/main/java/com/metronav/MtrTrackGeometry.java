package com.metronav;

import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.metronav.nav.RailwayIndex;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.mtr.core.data.Data;
import org.mtr.core.data.Depot;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.data.Station;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Angle;
import org.mtr.core.tool.Vector;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.data.VehicleExtension;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lazy-loaded MTR 4.0.5 railway data merger and curved track geometry engine.
 * Only referenced after {@link MtrBridge#available()} returns true.
 *
 * <p>v43 architecture:
 * <ul>
 *   <li>Zero main-thread blocking: disk cache I/O, Simulator index building, client rail harvesting,
 *       and missing-hop A* all run on a single daemon background worker with cross-hop expansion budgets.</li>
 *   <li>CACHE_VERSION = 2: double-precision coordinates, 32-bit point counts, strict NaN/range
 *       validation, LRU memory & 16 MB disk caps, 14-day TTL, endpoint-hash invalidation, and
 *       authoritative Simulator / nearby-MP deleted-rail reconciliation.</li>
 *   <li>Thread-safe deep snapshots of Simulator Depot paths & Route platform lists inside {@code sim.run}.</li>
 * </ul>
 */
public final class MtrTrackGeometry {
    private MtrTrackGeometry() {}

    public static final int CACHE_MAGIC = 0x4D4E5443; // "MNTC"
    public static final int CACHE_VERSION = 2;
    private static final double CURVE_SAMPLE_STEP = 8.0;
    private static final double RAIL_SIMPLIFY_EPS = 0.25;
    private static final double CURVE_SIMPLIFY_EPS = 1.0;

    // G7: Bounded A* budgets (per-hop and cross-hop global budget per background pass)
    public static final int MAX_ASTAR_EXPANSIONS_PER_HOP = 4000;
    public static final int MAX_TOTAL_ASTAR_EXPANSIONS = 12000;
    private static final int MAX_ASTAR_HOPS_PER_PASS = 6;
    private static final int MAX_HARVEST_RAILS_PER_TICK = 256;
    private static final int MAX_HARVEST_VEHICLES_PER_TICK = 64;

    // G8 / G1: Hard memory, disk, and TTL bounds
    public static final int MAX_CACHED_RAILS = 20000;
    public static final int MAX_CACHED_HOPS = 8000;
    public static final int MAX_POINTS_PER_RAIL = 512;
    public static final int MAX_POINTS_PER_HOP = 2048;
    public static final long MAX_DISK_CACHE_BYTES = 16L * 1024L * 1024L;
    public static final long CACHE_TTL_MS = 14L * 24L * 3600L * 1000L;
    private static final long DISK_SAVE_INTERVAL_MS = 15000L;
    private static final long SIM_REFRESH_MIN_MS = 2500L;
    private static final long SIM_BUILD_TIMEOUT_MS = 10000L;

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
        public final boolean isSiding;
        public final boolean isPlatform;
        public final double length;
        public final double speed1Mps;
        public final double speed2Mps;
        public final long lastSeenMs;
        /** Sampled points [x, y, z] strictly ordered from pos1 -> pos2. */
        public final double[][] samples;

        public CachedRail(String hexId, PosKey pos1, PosKey pos2, int angle1, int angle2,
                          boolean allow1To2, boolean allow2To1, boolean canTurnBack,
                          double length, double[][] samples) {
            this(hexId, pos1, pos2, angle1, angle2, allow1To2, allow2To1, canTurnBack,
                    false, false, length, 20.0, 20.0, System.currentTimeMillis(), samples);
        }

        public CachedRail(String hexId, PosKey pos1, PosKey pos2, int angle1, int angle2,
                          boolean allow1To2, boolean allow2To1, boolean canTurnBack,
                          boolean isSiding, boolean isPlatform,
                          double length, double speed1Mps, double speed2Mps,
                          long lastSeenMs, double[][] samples) {
            this.hexId = hexId;
            this.pos1 = pos1;
            this.pos2 = pos2;
            this.angle1 = angle1;
            this.angle2 = angle2;
            this.allow1To2 = allow1To2;
            this.allow2To1 = allow2To1;
            this.canTurnBack = canTurnBack;
            this.isSiding = isSiding;
            this.isPlatform = isPlatform;
            this.length = length;
            this.speed1Mps = speed1Mps;
            this.speed2Mps = speed2Mps;
            this.lastSeenMs = lastSeenMs;
            this.samples = samples;
        }

        public CachedRail withLastSeen(long ts) {
            return new CachedRail(hexId, pos1, pos2, angle1, angle2, allow1To2, allow2To1, canTurnBack,
                    isSiding, isPlatform, length, speed1Mps, speed2Mps, ts, samples);
        }

        public boolean sameGeometry(CachedRail o) {
            if (o == null) return false;
            return Objects.equals(pos1, o.pos1)
                    && Objects.equals(pos2, o.pos2)
                    && angle1 == o.angle1
                    && angle2 == o.angle2
                    && allow1To2 == o.allow1To2
                    && allow2To1 == o.allow2To1
                    && canTurnBack == o.canTurnBack
                    && isSiding == o.isSiding
                    && isPlatform == o.isPlatform
                    && Math.abs(length - o.length) <= 0.25
                    && Math.abs(speed1Mps - o.speed1Mps) <= 0.5
                    && Math.abs(speed2Mps - o.speed2Mps) <= 0.5;
        }
    }

    public static final class CachedHop {
        public final List<double[]> points;
        public final long endpointHash;
        public final long lastSeenMs;
        public final boolean authoritative;

        public CachedHop(List<double[]> points, long endpointHash, long lastSeenMs, boolean authoritative) {
            this.points = points;
            this.endpointHash = endpointHash;
            this.lastSeenMs = lastSeenMs;
            this.authoritative = authoritative;
        }
    }

    private static final class PendingHopRequest {
        final String hopKey;
        final PosKey a1, a2, b1, b2;
        final long endpointHash;

        PendingHopRequest(String hopKey, PosKey a1, PosKey a2, PosKey b1, PosKey b2, long endpointHash) {
            this.hopKey = hopKey;
            this.a1 = a1;
            this.a2 = a2;
            this.b1 = b1;
            this.b2 = b2;
            this.endpointHash = endpointHash;
        }
    }

    private static final class SnapshotData extends Data {
        final Map<Long, List<PathData>> depotPaths = new HashMap<>();
        final Map<Long, List<RoutePlatformData>> routePlatforms = new HashMap<>();
        final Set<String> railHexIds = new HashSet<>();
        final Set<Long> platformIds = new HashSet<>();
    }

    private static final ExecutorService TRACK_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MetroNav-TrackWorker");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private static final Object CACHE_LOCK = new Object();
    private static String currentWorldKey = "";
    private static Path currentCacheDir = null;
    private static final AtomicLong WORLD_EPOCH = new AtomicLong(0L);
    private static final AtomicLong CACHE_REVISION = new AtomicLong(0L);

    // Access-order LRU maps (G8)
    private static final Map<String, CachedRail> cachedRails = new LinkedHashMap<String, CachedRail>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedRail> eldest) {
            return size() > MAX_CACHED_RAILS;
        }
    };
    private static final Map<String, CachedHop> cachedHops = new LinkedHashMap<String, CachedHop>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedHop> eldest) {
            return size() > MAX_CACHED_HOPS;
        }
    };
    private static final Map<String, Long> failedHopRevision = new HashMap<>();
    private static final Map<String, Long> failedHopRetryAfterMs = new HashMap<>();
    private static final Map<String, Integer> failedHopAttempts = new HashMap<>();
    private static boolean cacheDirty = false;
    private static long lastDiskSaveMs = 0L;
    private static String lastDebugSignature = "";

    // Async singleplayer Simulator index cache (G7: zero 150ms main-thread block)
    private static volatile RailwayIndex latestSimIndex = null;
    private static volatile String latestSimWorldKey = "";
    private static volatile long latestSimFingerprint = 0L;
    private static volatile long lastSimTriggerMs = 0L;
    private static final AtomicLong ACTIVE_SIM_BUILD_TOKEN = new AtomicLong(0L);
    private static final AtomicLong SIM_TOKEN_SEQ = new AtomicLong(0L);
    private static volatile boolean simForceRefresh = false;

    // Async MP A* and client harvest coalescing
    private static final AtomicBoolean mpAstarInFlight = new AtomicBoolean(false);
    private static final AtomicBoolean harvestInFlight = new AtomicBoolean(false);
    private static int harvestRailCursor = 0;

    // S7 / G19: Cached Simulator WeakReference per world+dim + retryable reflection with rate-limited warning
    private static volatile long lastSimReflectFailMs = 0L;
    private static volatile long lastSimReflectWarnMs = 0L;
    private static Field simInitMainField = null;
    private static Field simListField = null;
    private static volatile String cachedSimLookupKey = "";
    private static volatile WeakReference<Simulator> cachedSimRef = new WeakReference<>(null);

    static {
        // G14: Flush dirty cache synchronously on JVM exit (bounded)
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    flushDirtySync(1500L);
                } catch (Throwable ignored) {
                }
            }, "MetroNav-TrackCacheFlush"));
        } catch (Throwable ignored) {
        }
    }

    /** Returns true when singleplayer integrated MTR Simulator is active for the current dimension. */
    public static boolean hasIntegratedSimulator(Minecraft mc) {
        return findIntegratedSimulator(mc) != null;
    }

    /** Marks the cached singleplayer Simulator index for an immediate background refresh. */
    public static void requestSimRefresh() {
        simForceRefresh = true;
        lastSimTriggerMs = 0L;
    }

    /** Flushes dirty disk cache and resets world-scoped state when disconnecting from a world (G14). */
    public static void onWorldUnload(Minecraft mc) {
        final Path cacheFile;
        final List<CachedRail> railsSnap;
        final Map<String, CachedHop> hopsSnap;
        synchronized (CACHE_LOCK) {
            if (!currentWorldKey.isEmpty() && cacheDirty) {
                cacheFile = cacheFileForDir(currentCacheDir, currentWorldKey);
                railsSnap = new ArrayList<>(cachedRails.values());
                hopsSnap = new HashMap<>(cachedHops);
                cacheDirty = false;
            } else {
                cacheFile = null;
                railsSnap = null;
                hopsSnap = null;
            }
            WORLD_EPOCH.incrementAndGet();
            currentWorldKey = "";
            cachedRails.clear();
            cachedHops.clear();
            failedHopRevision.clear();
            failedHopRetryAfterMs.clear();
            failedHopAttempts.clear();
            lastDebugSignature = "";
            harvestRailCursor = 0;
        }
        latestSimIndex = null;
        latestSimWorldKey = "";
        latestSimFingerprint = 0L;
        lastSimTriggerMs = 0L;
        cachedSimLookupKey = "";
        cachedSimRef = new WeakReference<>(null);
        ACTIVE_SIM_BUILD_TOKEN.set(0L);
        if (cacheFile != null && railsSnap != null && hopsSnap != null) {
            TRACK_WORKER.execute(() -> writeCacheFile(cacheFile, railsSnap, hopsSnap));
        }
    }

    private static void flushDirtySync(long maxWaitMs) {
        final Path cacheFile;
        final List<CachedRail> railsSnap;
        final Map<String, CachedHop> hopsSnap;
        synchronized (CACHE_LOCK) {
            if (currentWorldKey.isEmpty() || !cacheDirty) {
                return;
            }
            cacheFile = cacheFileForDir(currentCacheDir, currentWorldKey);
            railsSnap = new ArrayList<>(cachedRails.values());
            hopsSnap = new HashMap<>(cachedHops);
            cacheDirty = false;
        }
        if (cacheFile == null) return;
        try {
            Future<?> fut = TRACK_WORKER.submit(() -> writeCacheFile(cacheFile, railsSnap, hopsSnap));
            fut.get(maxWaitMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            // Direct fallback write if worker was busy during shutdown
            writeCacheFile(cacheFile, railsSnap, hopsSnap);
        }
    }

    /**
     * Fast change fingerprint (G16): mixes world key, collection sizes, cache revision,
     * AND a bounded route-stop/platform/depot-generation checksum so editing stops or moving
     * platforms without changing collection sizes invalidates the fingerprint immediately.
     */
    public static long fastFingerprint(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return 0L;
        }
        long h = 1469598103934665603L;
        try {
            String wk = WorldIdentity.computeWorldKey(mc);
            h = mix(h, wk.hashCode());
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null) {
                h = mixDataChecksum(h, inst, 64);
                h = mix(h, inst.simplifiedRoutes != null ? inst.simplifiedRoutes.size() : 0);
            }
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            if (dash != null) {
                h = mixDataChecksum(h, dash, 64);
            }
            Simulator sim = findIntegratedSimulator(mc);
            if (sim != null) {
                h = mixDataChecksum(h, sim, 128);
            }
            h = mix(h, CACHE_REVISION.get());
            RailwayIndex simIdx = latestSimIndex;
            if (simIdx != null) {
                h = mix(h, System.identityHashCode(simIdx));
            }
        } catch (Throwable ignored) {
        }
        return h;
    }

    private static long mixDataChecksum(long h, Data d, int maxRouteSample) {
        if (d == null) return h;
        try {
            h = mix(h, d.stations != null ? d.stations.size() : 0);
            h = mix(h, d.platforms != null ? d.platforms.size() : 0);
            h = mix(h, d.routes != null ? d.routes.size() : 0);
            h = mix(h, d.rails != null ? d.rails.size() : 0);
            // G16: Mix station names/colors and route names/colors/endpoints so same-count edits invalidate fingerprint
            if (d.stations != null && !d.stations.isEmpty()) {
                int sc = 0;
                for (Station st : d.stations) {
                    if (st == null) continue;
                    h = mix(h, st.getId());
                    h = mix(h, st.getColor());
                    String nm = st.getName();
                    if (nm != null) h = mix(h, nm.hashCode());
                    if (++sc >= 64) break;
                }
            }
            if (d.routes != null && !d.routes.isEmpty()) {
                int count = 0;
                for (Route r : d.routes) {
                    if (r == null) continue;
                    h = mix(h, r.getId());
                    h = mix(h, r.getColor());
                    String rn = r.getName();
                    if (rn != null) h = mix(h, rn.hashCode());
                    List<RoutePlatformData> rpds = r.getRoutePlatforms();
                    int rsz = rpds != null ? rpds.size() : 0;
                    h = mix(h, rsz);
                    if (rsz > 0) {
                        Platform p0 = rpds.get(0) != null ? rpds.get(0).getPlatform() : null;
                        Platform pL = rpds.get(rsz - 1) != null ? rpds.get(rsz - 1).getPlatform() : null;
                        if (p0 != null) h = mix(h, p0.getId());
                        if (pL != null) h = mix(h, pL.getId());
                    }
                    if (++count >= maxRouteSample) break;
                }
            }
            if (d.depots != null && !d.depots.isEmpty()) {
                int count = 0;
                for (Depot dep : d.depots) {
                    if (dep == null) continue;
                    h = mix(h, dep.getLastGeneratedMillis());
                    if (++count >= 64) break;
                }
            }
        } catch (Throwable ignored) {
        }
        return h;
    }

    private static long mix(long h, long v) {
        return (h ^ v) * 1099511628211L;
    }

    /**
     * Passively harvests a bounded batch of loaded rails & live vehicle PathData off the main thread (G7/G11).
     * Main thread only copies at most 256 rail refs + 64 vehicle path snapshots (< 0.1ms).
     */
    public static boolean harvestClientData(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return false;
        }
        ensureWorldCache(mc);
        if (!harvestInFlight.compareAndSet(false, true)) {
            return false;
        }
        final long epoch = WORLD_EPOCH.get();
        final String wk = WorldIdentity.computeWorldKey(mc);
        final Path cacheDir = cacheDirFor(mc);
        final double playerX = mc.player != null ? mc.player.getX() : Double.NaN;
        final double playerZ = mc.player != null ? mc.player.getZ() : Double.NaN;

        List<Rail> railBatch = new ArrayList<>();
        Set<String> loadedRailHexIds = new HashSet<>();
        boolean fullRailSweep = false;
        List<List<PathData>> vehiclePaths = new ArrayList<>();
        Map<Long, Platform> platformSnap = new HashMap<>();

        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null) {
                if (inst.rails != null && !inst.rails.isEmpty()) {
                    List<Rail> allRails = safeCopy(inst.rails);
                    int total = allRails.size();
                    if (total <= MAX_HARVEST_RAILS_PER_TICK) {
                        railBatch.addAll(allRails);
                        fullRailSweep = true;
                        for (Rail r : allRails) {
                            try {
                                String hx = r.getHexId();
                                if (hx != null && !hx.isEmpty()) loadedRailHexIds.add(hx);
                            } catch (Throwable ignored) {
                            }
                        }
                    } else {
                        int start = harvestRailCursor % total;
                        for (int i = 0; i < MAX_HARVEST_RAILS_PER_TICK; i++) {
                            railBatch.add(allRails.get((start + i) % total));
                        }
                        harvestRailCursor = (start + MAX_HARVEST_RAILS_PER_TICK) % total;
                    }
                }
                if (inst.vehicles != null && !inst.vehicles.isEmpty()) {
                    int vc = 0;
                    for (VehicleExtension v : safeCopy(inst.vehicles)) {
                        if (v == null || v.vehicleExtraData == null || v.vehicleExtraData.immutablePath == null) {
                            continue;
                        }
                        vehiclePaths.add(new ArrayList<>(v.vehicleExtraData.immutablePath));
                        if (++vc >= MAX_HARVEST_VEHICLES_PER_TICK) break;
                    }
                }
                for (Platform p : safeCopy(inst.platforms)) {
                    if (p != null) platformSnap.put(p.getId(), p);
                }
            }
        } catch (Throwable ignored) {
        }

        if (railBatch.isEmpty() && vehiclePaths.isEmpty()) {
            harvestInFlight.set(false);
            return false;
        }

        final boolean doReconcile = fullRailSweep && Double.isFinite(playerX) && Double.isFinite(playerZ);
        TRACK_WORKER.execute(() -> {
            try {
                boolean changed = false;
                long now = System.currentTimeMillis();
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                        return;
                    }
                    for (Rail r : railBatch) {
                        if (harvestRailLocked(r, now)) {
                            changed = true;
                        }
                    }
                    if (doReconcile && reconcileNearbyMpRailsLocked(playerX, playerZ, loadedRailHexIds)) {
                        changed = true;
                    }
                    for (List<PathData> vp : vehiclePaths) {
                        if (harvestPathListLocked(vp, 0L, platformSnap, null, now)) {
                            changed = true;
                        }
                    }
                    if (changed) {
                        cacheDirty = true;
                        CACHE_REVISION.incrementAndGet();
                    }
                    maybeFlushDiskCacheLocked(cacheDir, wk);
                }
                if (changed) {
                    MtrBridge.bumpDataGeneration();
                }
            } catch (Throwable ignored) {
            } finally {
                harvestInFlight.set(false);
            }
        });
        return false;
    }

    /**
     * Builds or returns the unified {@link RailwayIndex} without ever blocking the main/render thread (G7).
     * <ul>
     *   <li>Singleplayer: returns the latest asynchronously built Simulator index immediately, and triggers
     *       a non-blocking Simulator snapshot + background build whenever data changes.</li>
     *   <li>Multiplayer: merges live {@code inst} (priority 1) + {@code dash} (priority 2), attaches all
     *       cached curved polylines in O(hops), and offloads any missing-hop A* to the background worker.</li>
     * </ul>
     */
    public static RailwayIndex buildFullIndex(Minecraft mc) {
        ensureWorldCache(mc);
        String wk = WorldIdentity.computeWorldKey(mc);
        long epoch = WORLD_EPOCH.get();

        Simulator sim = findIntegratedSimulator(mc);
        if (sim != null) {
            long simFp = computeSimQuickFingerprint(sim);
            long now = System.currentTimeMillis();
            boolean needRefresh = simForceRefresh
                    || latestSimIndex == null
                    || !wk.equals(latestSimWorldKey)
                    || (simFp != latestSimFingerprint && now - lastSimTriggerMs >= SIM_REFRESH_MIN_MS);
            if (needRefresh) {
                dispatchAsyncSimIndexBuild(sim, mc, wk, epoch, simFp);
            }
            if (latestSimIndex != null && wk.equals(latestSimWorldKey)) {
                return latestSimIndex;
            }
        }

        // Fast non-blocking multiplayer / cold-start path (G5: fresher inst BEFORE stale dash)
        List<Data> sources = new ArrayList<>(2);
        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null) {
                sources.add(inst);
            }
        } catch (Throwable ignored) {
        }
        try {
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            if (dash != null) {
                sources.add(dash);
            }
        } catch (Throwable ignored) {
        }

        RailwayIndex index = RailwayIndex.buildMerged(sources);
        if (index.routes.isEmpty()) {
            return index;
        }

        Map<Long, Platform> platformById = collectPlatforms(sources);
        List<PendingHopRequest> missingHops = new ArrayList<>();
        synchronized (CACHE_LOCK) {
            attachCachedCurvesLocked(index, platformById, missingHops);
        }
        if (!missingHops.isEmpty()) {
            dispatchAsyncMpAstar(cacheDirFor(mc), wk, epoch, missingHops);
        }
        try {
            MtrLiveTracker.updateStationPlatforms(index);
        } catch (Throwable ignored) {
        }
        return index;
    }

    /**
     * Pure synchronous builder from pre-captured {@link Data} snapshots (used by background worker
     * and offline verification tests).
     */
    public static RailwayIndex buildIndexFromSources(
            List<? extends Data> sources,
            Map<Long, List<RoutePlatformData>> routePlatformSnapshots,
            Map<Long, List<PathData>> depotPathSnapshots,
            Set<String> authoritativeRailHexIds,
            Set<Long> authoritativePlatformIds
    ) {
        RailwayIndex index = RailwayIndex.buildMerged(sources, routePlatformSnapshots);
        if (index.routes.isEmpty()) {
            return index;
        }
        Map<Long, Platform> platformById = collectPlatforms(sources);
        List<Depot> allDepots = new ArrayList<>();
        for (Data src : sources) {
            if (src != null) {
                allDepots.addAll(safeCopy(src.depots));
            }
        }
        // G17: Collect valid consecutive platform pairs across known routes so Depot paths never cache depot/siding detours as direct hops
        Set<String> knownRouteHops = collectKnownRouteHopKeys(index);
        long now = System.currentTimeMillis();
        synchronized (CACHE_LOCK) {
            boolean changed = false;
            for (Data src : sources) {
                if (src != null && src.rails != null) {
                    for (Rail r : safeCopy(src.rails)) {
                        if (harvestRailLocked(r, now)) {
                            changed = true;
                        }
                    }
                }
            }
            if (authoritativeRailHexIds != null && authoritativePlatformIds != null) {
                if (reconcileSimulatorLocked(authoritativeRailHexIds, authoritativePlatformIds, platformById)) {
                    changed = true;
                }
            }
            for (Depot d : allDepots) {
                try {
                    List<PathData> dp = (depotPathSnapshots != null && depotPathSnapshots.containsKey(d.getId()))
                            ? depotPathSnapshots.get(d.getId())
                            : safeCopy(d.getPath());
                    if (dp == null || dp.isEmpty()) continue;
                    long firstPid = findDepotFirstPlatformId(d, sources, routePlatformSnapshots);
                    if (harvestPathListLocked(dp, firstPid, platformById, knownRouteHops, now)) {
                        changed = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            List<PendingHopRequest> missingHops = new ArrayList<>();
            attachCachedCurvesLocked(index, platformById, missingHops);
            if (!missingHops.isEmpty() && !cachedRails.isEmpty()) {
                if (solveMissingHopsLocked(missingHops, now)) {
                    changed = true;
                    // Re-attach newly solved curves immediately
                    attachCachedCurvesLocked(index, platformById, null);
                }
            }
            if (changed) {
                cacheDirty = true;
                CACHE_REVISION.incrementAndGet();
            }
        }
        return index;
    }

    private static long computeSimQuickFingerprint(Simulator sim) {
        long h = 1469598103934665603L;
        h = mixDataChecksum(h, sim, 128);
        h = mix(h, CACHE_REVISION.get());
        return h;
    }

    private static void dispatchAsyncSimIndexBuild(Simulator sim, Minecraft mc, String wk, long epoch, long simFp) {
        long now = System.currentTimeMillis();
        long curToken = ACTIVE_SIM_BUILD_TOKEN.get();
        if (curToken != 0L && now - lastSimTriggerMs < SIM_BUILD_TIMEOUT_MS) {
            return;
        }
        final long myToken = SIM_TOKEN_SEQ.incrementAndGet();
        if (!ACTIVE_SIM_BUILD_TOKEN.compareAndSet(curToken, myToken)) {
            return;
        }
        lastSimTriggerMs = now;
        simForceRefresh = false;
        final Path cacheDir = cacheDirFor(mc);

        try {
            sim.run(() -> {
                SnapshotData snap = null;
                try {
                    if (WORLD_EPOCH.get() != epoch) {
                        return;
                    }
                    snap = new SnapshotData();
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

                    // G11: Deep-copy mutable fastutil lists strictly inside sim.run thread
                    for (Route r : sim.routes) {
                        if (r == null) continue;
                        List<RoutePlatformData> rpds = r.getRoutePlatforms();
                        if (rpds != null) {
                            snap.routePlatforms.put(r.getId(), new ArrayList<>(rpds));
                        }
                    }
                    for (Depot d : sim.depots) {
                        if (d == null) continue;
                        List<PathData> dp = d.getPath();
                        if (dp != null && !dp.isEmpty()) {
                            snap.depotPaths.put(d.getId(), new ArrayList<>(dp));
                        }
                    }
                    for (Rail r : sim.rails) {
                        if (r != null) {
                            String hx = r.getHexId();
                            if (hx != null && !hx.isEmpty()) snap.railHexIds.add(hx);
                        }
                    }
                    for (Platform p : sim.platforms) {
                        if (p != null) snap.platformIds.add(p.getId());
                    }
                } catch (Throwable ignored) {
                    snap = null;
                }

                final SnapshotData finalSnap = snap;
                if (finalSnap == null) {
                    ACTIVE_SIM_BUILD_TOKEN.compareAndSet(myToken, 0L);
                    return;
                }
                TRACK_WORKER.execute(() -> {
                    try {
                        if (WORLD_EPOCH.get() != epoch) {
                            return;
                        }
                        RailwayIndex built = buildIndexFromSources(
                                Collections.singletonList(finalSnap),
                                finalSnap.routePlatforms,
                                finalSnap.depotPaths,
                                finalSnap.railHexIds,
                                finalSnap.platformIds
                        );
                        synchronized (CACHE_LOCK) {
                            if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                                return;
                            }
                            maybeFlushDiskCacheLocked(cacheDir, wk);
                        }
                        latestSimIndex = built;
                        latestSimWorldKey = wk;
                        latestSimFingerprint = simFp;
                        try {
                            MtrLiveTracker.updateStationPlatforms(built);
                        } catch (Throwable ignored) {
                        }
                        MtrBridge.bumpDataGeneration();
                        String sig = built.stations.size() + "/" + built.routes.size()
                                + "/" + built.curvedHopsLoaded + "/" + built.totalHopsLoaded
                                + "/" + cachedRails.size() + "/sim";
                        if (!sig.equals(lastDebugSignature)) {
                            lastDebugSignature = sig;
                            NavigationSession.debugLog("RailwayIndex async-sim loaded: stations=" + built.stations.size()
                                    + " routes=" + built.routes.size()
                                    + " curves=" + built.curvedHopsLoaded + "/" + built.totalHopsLoaded
                                    + " cachedRails=" + cachedRails.size());
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        ACTIVE_SIM_BUILD_TOKEN.compareAndSet(myToken, 0L);
                    }
                });
            });
        } catch (Throwable t) {
            ACTIVE_SIM_BUILD_TOKEN.compareAndSet(myToken, 0L);
        }
    }

    private static void dispatchAsyncMpAstar(Path cacheDir, String wk, long epoch, List<PendingHopRequest> requests) {
        if (requests == null || requests.isEmpty() || !mpAstarInFlight.compareAndSet(false, true)) {
            return;
        }
        TRACK_WORKER.execute(() -> {
            try {
                boolean solvedAny;
                long now = System.currentTimeMillis();
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                        return;
                    }
                    solvedAny = solveMissingHopsLocked(requests, now);
                    if (solvedAny) {
                        cacheDirty = true;
                        CACHE_REVISION.incrementAndGet();
                        maybeFlushDiskCacheLocked(cacheDir, wk);
                    }
                }
                if (solvedAny) {
                    MtrBridge.bumpDataGeneration();
                }
            } catch (Throwable ignored) {
            } finally {
                mpAstarInFlight.set(false);
            }
        });
    }

    private static Map<Long, Platform> collectPlatforms(List<? extends Data> sources) {
        Map<Long, Platform> platformById = new HashMap<>();
        for (Data src : sources) {
            if (src == null) continue;
            for (Platform p : safeCopy(src.platforms)) {
                if (p != null) platformById.putIfAbsent(p.getId(), p);
            }
            if (src.platformIdMap != null) {
                for (Platform p : safeCopy(src.platformIdMap.values())) {
                    if (p != null) platformById.putIfAbsent(p.getId(), p);
                }
            }
        }
        return platformById;
    }

    private static long findDepotFirstPlatformId(Depot depot, List<? extends Data> sources,
                                                 Map<Long, List<RoutePlatformData>> routePlatformSnapshots) {
        try {
            // G17: Find the first route with >= 2 platforms rather than blindly trusting empty route 0
            if (depot.routes != null && !depot.routes.isEmpty()) {
                for (Route r : safeCopy(depot.routes)) {
                    long pid = firstPlatformIdOfValidRoute(r, routePlatformSnapshots);
                    if (pid != 0L) return pid;
                }
            }
            if (depot.getRouteIds() != null && !depot.getRouteIds().isEmpty()) {
                for (int i = 0; i < depot.getRouteIds().size(); i++) {
                    long rid = depot.getRouteIds().getLong(i);
                    for (Data src : sources) {
                        if (src != null && src.routeIdMap != null) {
                            Route r = src.routeIdMap.get(rid);
                            long pid = firstPlatformIdOfValidRoute(r, routePlatformSnapshots);
                            if (pid != 0L) return pid;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static long firstPlatformIdOfValidRoute(Route r, Map<Long, List<RoutePlatformData>> snapshots) {
        if (r == null) return 0L;
        try {
            List<RoutePlatformData> rpds = (snapshots != null && snapshots.containsKey(r.getId()))
                    ? snapshots.get(r.getId()) : r.getRoutePlatforms();
            if (rpds == null || rpds.size() < 2) return 0L;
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

    /** Computes a deterministic hash of a hop's two platform endpoints (detects moved platforms for G1). */
    public static long computeHopEndpointHash(PosKey a1, PosKey a2, PosKey b1, PosKey b2) {
        long h = 0xcbf29ce484222325L;
        if (a1 != null) h = mix(mix(mix(h, a1.x), a1.y), a1.z);
        if (a2 != null) h = mix(mix(mix(h, a2.x), a2.y), a2.z);
        if (b1 != null) h = mix(mix(mix(h, b1.x), b1.y), b1.z);
        if (b2 != null) h = mix(mix(mix(h, b2.x), b2.y), b2.z);
        return h == 0L ? 1L : h;
    }

    private static long computeHopEndpointHash(Platform platA, Platform platB) {
        PosKey[] aEnds = platformEndpoints(platA);
        PosKey[] bEnds = platformEndpoints(platB);
        if (aEnds == null || bEnds == null) return 0L;
        return computeHopEndpointHash(aEnds[0], aEnds[1], bEnds[0], bEnds[1]);
    }

    private static Set<String> collectKnownRouteHopKeys(RailwayIndex index) {
        if (index == null || index.routes.isEmpty()) return Collections.emptySet();
        Set<String> keys = new HashSet<>();
        for (RailwayIndex.RouteNode rn : index.routes.values()) {
            int n = rn.platformIds.size();
            if (n < 2) continue;
            boolean closedAlready = rn.stationIds.size() >= 2
                    && rn.stationIds.get(0).equals(rn.stationIds.get(rn.stationIds.size() - 1));
            int hopCount = (rn.circular && !closedAlready) ? n : (n - 1);
            for (int i = 0; i < hopCount; i++) {
                long pA = rn.platformIds.get(i);
                long pB = rn.platformIds.get((i + 1) % n);
                if (pA != 0L && pB != 0L && pA != pB) {
                    keys.add(pA + "->" + pB);
                }
            }
        }
        return keys;
    }

    private static void attachCachedCurvesLocked(
            RailwayIndex index,
            Map<Long, Platform> platformById,
            List<PendingHopRequest> missingOut
    ) {
        // G6: Isolate fallback curves by station pair + color + express mode + base line name
        Map<String, List<double[]>> stationColorCurve = new HashMap<>();
        long curRev = CACHE_REVISION.get();
        long nowMs = System.currentTimeMillis();
        int totalHops = 0;
        int curvedHops = 0;
        Set<String> queuedKeys = missingOut != null ? new HashSet<>() : null;

        for (RailwayIndex.RouteNode rn : index.routes.values()) {
            rn.hopCurves.clear();
            int n = rn.stationIds.size();
            if (n < 2) continue;
            // G22: Do not emit a self-loop extra hop if circular route already repeats start station at end
            boolean closedAlready = rn.stationIds.get(0).equals(rn.stationIds.get(n - 1));
            int hopCount = (rn.circular && !closedAlready) ? n : (n - 1);
            String lineFam = NavText.baseLineName(NavText.lineName(rn.name, rn.express));
            for (int i = 0; i < hopCount; i++) {
                totalHops++;
                int j = (i + 1) % n;
                long pA = i < rn.platformIds.size() ? rn.platformIds.get(i) : 0L;
                long pB = j < rn.platformIds.size() ? rn.platformIds.get(j) : 0L;
                List<double[]> curve = null;
                if (pA != 0L && pB != 0L) {
                    String hopKey = pA + "->" + pB;
                    Platform platA = platformById.get(pA);
                    Platform platB = platformById.get(pB);
                    long curHash = computeHopEndpointHash(platA, platB);

                    CachedHop ch = cachedHops.get(hopKey);
                    if (ch != null) {
                        // G1: Invalidate stale hop immediately if either platform moved
                        if (curHash != 0L && ch.endpointHash != 0L && ch.endpointHash != curHash) {
                            cachedHops.remove(hopKey);
                            failedHopRevision.remove(hopKey);
                            failedHopRetryAfterMs.remove(hopKey);
                            failedHopAttempts.remove(hopKey);
                            cacheDirty = true;
                            ch = null;
                        } else {
                            curve = ch.points;
                        }
                    }

                    if (curve == null && missingOut != null && missingOut.size() < MAX_ASTAR_HOPS_PER_PASS
                            && !cachedRails.isEmpty() && platA != null && platB != null
                            && queuedKeys.add(hopKey)) {
                        Long failedAt = failedHopRevision.get(hopKey);
                        long retryAfter = failedHopRetryAfterMs.getOrDefault(hopKey, 0L);
                        // G7: Respect both revision watermark AND exponential retry cooldown
                        if ((failedAt == null || failedAt.longValue() != curRev) && nowMs >= retryAfter) {
                            PosKey[] aEnds = platformEndpoints(platA);
                            PosKey[] bEnds = platformEndpoints(platB);
                            if (aEnds != null && bEnds != null) {
                                missingOut.add(new PendingHopRequest(hopKey, aEnds[0], aEnds[1], bEnds[0], bEnds[1], curHash));
                            }
                        }
                    }
                }
                if (curve != null && curve.size() >= 2) {
                    rn.hopCurves.add(curve);
                    curvedHops++;
                    long sA = rn.stationIds.get(i);
                    long sB = rn.stationIds.get(j);
                    String fbKey = sA + ">" + sB + "|" + (rn.color & 0xFFFFFF) + "|" + (rn.express ? "E" : "L") + "|" + lineFam;
                    stationColorCurve.putIfAbsent(fbKey, curve);
                } else {
                    rn.hopCurves.add(null);
                }
            }
        }

        // Second pass: reuse same-direction or reversed curve ONLY for same station pair + color + express + line family (G6)
        for (RailwayIndex.RouteNode rn : index.routes.values()) {
            int n = rn.stationIds.size();
            String expTag = rn.express ? "E" : "L";
            String lineFam = NavText.baseLineName(NavText.lineName(rn.name, rn.express));
            for (int i = 0; i < rn.hopCurves.size(); i++) {
                if (rn.hopCurves.get(i) != null) continue;
                int j = (i + 1) % n;
                long sA = rn.stationIds.get(i);
                long sB = rn.stationIds.get(j);
                int col = rn.color & 0xFFFFFF;
                List<double[]> same = stationColorCurve.get(sA + ">" + sB + "|" + col + "|" + expTag + "|" + lineFam);
                if (same != null && same.size() >= 2) {
                    rn.hopCurves.set(i, same);
                    curvedHops++;
                    continue;
                }
                List<double[]> rev = stationColorCurve.get(sB + ">" + sA + "|" + col + "|" + expTag + "|" + lineFam);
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

    private static boolean solveMissingHopsLocked(List<PendingHopRequest> requests, long nowMs) {
        if (requests == null || requests.isEmpty() || cachedRails.isEmpty()) {
            return false;
        }
        Map<PosKey, List<CachedRail>> railAdj = buildAdjacency(cachedRails.values());
        int[] globalBudget = new int[]{MAX_TOTAL_ASTAR_EXPANSIONS};
        long curRev = CACHE_REVISION.get();
        boolean solvedAny = false;

        for (PendingHopRequest req : requests) {
            if (globalBudget[0] <= 0) {
                break;
            }
            if (cachedHops.containsKey(req.hopKey)) {
                continue;
            }
            List<double[]> curve = findRailGraphPath(req.a1, req.a2, req.b1, req.b2, railAdj, globalBudget);
            if (curve != null && curve.size() >= 2) {
                cachedHops.put(req.hopKey, new CachedHop(clampPolyline(curve, MAX_POINTS_PER_HOP), req.endpointHash, nowMs, false));
                failedHopRevision.remove(req.hopKey);
                failedHopRetryAfterMs.remove(req.hopKey);
                failedHopAttempts.remove(req.hopKey);
                solvedAny = true;
            } else if (globalBudget[0] > 0) {
                failedHopRevision.put(req.hopKey, curRev);
                int attempts = Math.min(4, failedHopAttempts.getOrDefault(req.hopKey, 0) + 1);
                failedHopAttempts.put(req.hopKey, attempts);
                long backoffMs = 15_000L << Math.min(3, attempts - 1); // 15s, 30s, 60s, 120s
                failedHopRetryAfterMs.put(req.hopKey, nowMs + backoffMs);
            }
        }
        return solvedAny;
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
        final int angle; // required outgoing start angle (-1 = seed only)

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

    /** Pure-data rail graph A* entry point (unit-testable without live Minecraft/MTR instances). */
    public static List<double[]> findRailGraphPath(PosKey a1, PosKey a2, PosKey b1, PosKey b2,
                                                   Map<PosKey, List<CachedRail>> adj) {
        return findRailGraphPath(a1, a2, b1, b2, adj, new int[]{MAX_ASTAR_EXPANSIONS_PER_HOP});
    }

    /**
     * Angle-aware, speed-weighted bounded A* on the cached MTR rail graph between Platform A and Platform B (G7/G18):
     * <ul>
     *   <li>Skips siding rails ({@code r.isSiding}) so passenger routes never detour through depots.</li>
     *   <li>Matches MTR's {@code SidingPathFinder} angle continuity; only the initial platform seed may use
     *       unconstrained angle (-1), and {@code canTurnBack} reversals incur a +15s penalty.</li>
     *   <li>Minimizes travel time ({@code length / speed}) with admissible heuristic ({@code dist / 85 m/s}).</li>
     *   <li>Strictly respects both per-hop and cross-hop {@code remainingGlobalBudget}.</li>
     * </ul>
     */
    public static List<double[]> findRailGraphPath(PosKey a1, PosKey a2, PosKey b1, PosKey b2,
                                                   Map<PosKey, List<CachedRail>> adj,
                                                   int[] remainingGlobalBudget) {
        if (a1 == null || a2 == null || b1 == null || b2 == null || adj == null || adj.isEmpty()) {
            return null;
        }
        int budget = remainingGlobalBudget != null && remainingGlobalBudget.length > 0
                ? Math.min(MAX_ASTAR_EXPANSIONS_PER_HOP, remainingGlobalBudget[0])
                : MAX_ASTAR_EXPANSIONS_PER_HOP;
        if (budget <= 0) {
            return null;
        }

        double gx = (b1.x + b2.x) * 0.5 + 0.5;
        double gy = (b1.y + b2.y) * 0.5;
        double gz = (b1.z + b2.z) * 0.5 + 0.5;
        double sx = (a1.x + a2.x) * 0.5 + 0.5;
        double sy = (a1.y + a2.y) * 0.5;
        double sz = (a1.z + a2.z) * 0.5 + 0.5;
        final double maxSpeedMps = 85.0; // MTR max speed (~300 km/h) -> admissible time heuristic

        PriorityQueue<SearchNode> pq = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        Map<SearchKey, Double> bestG = new HashMap<>();

        for (PosKey startPos : new PosKey[]{a1, a2}) {
            SearchKey sk = new SearchKey(startPos, -1);
            double h = Math.hypot(startPos.x + 0.5 - gx, startPos.z + 0.5 - gz) / maxSpeedMps;
            bestG.put(sk, 0.0);
            pq.add(new SearchNode(sk, 0.0, h, null, null, true));
        }

        SearchNode goal = null;
        int expanded = 0;
        while (!pq.isEmpty() && expanded < budget) {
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
                if (r.isSiding) continue; // G18: never route passenger hops through sidings
                boolean fwd;
                PosKey nextPos;
                int startAng;
                int endAng;
                boolean allowed;
                double railSpeed;
                if (cur.key.pos.equals(r.pos1)) {
                    fwd = true;
                    nextPos = r.pos2;
                    startAng = r.angle1;
                    endAng = r.angle2;
                    allowed = r.allow1To2;
                    railSpeed = r.speed1Mps;
                } else if (cur.key.pos.equals(r.pos2)) {
                    fwd = false;
                    nextPos = r.pos1;
                    startAng = r.angle2;
                    endAng = r.angle1;
                    allowed = r.allow2To1;
                    railSpeed = r.speed2Mps;
                } else {
                    continue;
                }
                if (!allowed) continue;
                // Avoid stepping directly back across the starting platform rail
                if (cur.prev == null && (nextPos.equals(a1) || nextPos.equals(a2))) {
                    continue;
                }

                // G18: strict switch angle continuity; only seed node (prev == null) has wildcard angle
                double turnPenalty = 0.0;
                if (cur.prev != null) {
                    if (cur.key.angle < 0 || startAng < 0) {
                        continue;
                    }
                    if (cur.key.angle != startAng) {
                        if (!r.canTurnBack) {
                            continue;
                        }
                        turnPenalty = 15.0; // Prefer continuous mainline over turnback reversal
                    }
                }
                int nextAngle = endAng >= 0 ? ((endAng + 8) & 15) : -1;
                double effSpeed = (Double.isFinite(railSpeed) && railSpeed > 1.0) ? Math.min(maxSpeedMps, railSpeed) : 20.0;
                double ng = cur.g + Math.max(0.5, r.length) / effSpeed + turnPenalty;
                SearchKey nk = new SearchKey(nextPos, nextAngle);
                if (ng < bestG.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                    bestG.put(nk, ng);
                    double h = Math.hypot(nextPos.x + 0.5 - gx, nextPos.z + 0.5 - gz) / maxSpeedMps;
                    pq.add(new SearchNode(nk, ng, ng + h, cur, r, fwd));
                }
            }
        }
        if (remainingGlobalBudget != null && remainingGlobalBudget.length > 0) {
            remainingGlobalBudget[0] = Math.max(0, remainingGlobalBudget[0] - expanded);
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
        return clampPolyline(simplifyPolyline(raw, CURVE_SIMPLIFY_EPS), MAX_POINTS_PER_HOP);
    }

    private static boolean harvestRailLocked(Rail rail, long nowMs) {
        if (rail == null) return false;
        try {
            String hexId = rail.getHexId();
            if (hexId == null || hexId.isEmpty() || rail.railMath == null) {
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
            double sp1Raw = rail.getSpeedLimitMetersPerMillisecond(p1);
            double sp2Raw = rail.getSpeedLimitMetersPerMillisecond(p2);
            boolean allow12 = Double.isFinite(sp1Raw) && sp1Raw > 0.0;
            boolean allow21 = Double.isFinite(sp2Raw) && sp2Raw > 0.0;
            double sp1Mps = allow12 ? Math.min(100.0, sp1Raw * 1000.0) : 0.0;
            double sp2Mps = allow21 ? Math.min(100.0, sp2Raw * 1000.0) : 0.0;
            boolean isSiding = safeRailBool(rail, true);
            boolean isPlatform = safeRailBool(rail, false);

            PosKey k1 = PosKey.of(p1);
            PosKey k2 = PosKey.of(p2);
            int ord1 = a1 != null ? a1.ordinal() : -1;
            int ord2 = a2 != null ? a2.ordinal() : -1;
            boolean turnBack = rail.canTurnBack();

            CachedRail existing = cachedRails.get(hexId);
            if (existing != null
                    && Objects.equals(existing.pos1, k1)
                    && Objects.equals(existing.pos2, k2)
                    && existing.angle1 == ord1
                    && existing.angle2 == ord2
                    && existing.allow1To2 == allow12
                    && existing.allow2To1 == allow21
                    && existing.canTurnBack == turnBack
                    && existing.isSiding == isSiding
                    && existing.isPlatform == isPlatform
                    && Math.abs(existing.length - len) <= 0.25
                    && Math.abs(existing.speed1Mps - sp1Mps) <= 0.5
                    && Math.abs(existing.speed2Mps - sp2Mps) <= 0.5) {
                // Refresh lastSeen timestamp in-place if stale by > 1 hour (avoids dirtying disk every tick)
                if (nowMs - existing.lastSeenMs > 3600_000L) {
                    cachedRails.put(hexId, existing.withLastSeen(nowMs));
                }
                return false;
            }

            // Detect whether RailMath.getPosition(0, false) aligns with p1 or p2
            Vector v0 = rail.railMath.getPosition(0.0, false);
            double dTo1 = v0 != null ? Math.hypot(v0.x - (p1.getX() + 0.5), v0.z - (p1.getZ() + 0.5)) : 0.0;
            double dTo2 = v0 != null ? Math.hypot(v0.x - (p2.getX() + 0.5), v0.z - (p2.getZ() + 0.5)) : 1.0;
            boolean reversed = dTo2 < dTo1;

            // G12: Adaptive sampling step (4m on tight curves <=40m, up to 512 steps on long rails)
            double sampleStep = len <= 40.0 ? 4.0 : CURVE_SAMPLE_STEP;
            int steps = Math.max(2, Math.min(512, (int) Math.ceil(len / sampleStep)));
            List<double[]> raw = new ArrayList<>(steps + 1);
            for (int s = 0; s <= steps; s++) {
                Vector v = rail.railMath.getPosition(len * s / steps, reversed);
                if (v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z)) {
                    appendPointDedup(raw, v.x, v.y, v.z);
                }
            }
            if (raw.size() < 2) {
                return false;
            }
            // G12: Light rail simplification so hop-level simplification does not double-stack tolerance
            List<double[]> simp = clampPolyline(simplifyPolyline(raw, RAIL_SIMPLIFY_EPS), MAX_POINTS_PER_RAIL);
            double[][] arr = new double[simp.size()][];
            for (int i = 0; i < simp.size(); i++) {
                arr[i] = simp.get(i);
            }
            CachedRail updated = new CachedRail(
                    hexId, k1, k2, ord1, ord2, allow12, allow21, turnBack,
                    isSiding, isPlatform, len, sp1Mps, sp2Mps, nowMs, arr);
            cachedRails.put(hexId, updated);
            if (existing != null) {
                // G1: Rail geometry changed -> invalidate non-authoritative A* hops and retry cache
                invalidateSynthesizedHopsLocked();
            }
            failedHopRevision.clear();
            failedHopRetryAfterMs.clear();
            failedHopAttempts.clear();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeRailBool(Rail r, boolean checkSiding) {
        try {
            return checkSiding ? r.isSiding() : r.isPlatform();
        } catch (Throwable t) {
            return false;
        }
    }

    /** G1: Reconciles cached rails and hops against complete authoritative Simulator state. */
    private static boolean reconcileSimulatorLocked(Set<String> activeRailHexIds, Set<Long> activePlatformIds,
                                                    Map<Long, Platform> platformById) {
        boolean changed = false;
        boolean railsRemoved = false;
        Iterator<Map.Entry<String, CachedRail>> rit = cachedRails.entrySet().iterator();
        while (rit.hasNext()) {
            if (!activeRailHexIds.contains(rit.next().getKey())) {
                rit.remove();
                railsRemoved = true;
                changed = true;
            }
        }
        Iterator<Map.Entry<String, CachedHop>> hit = cachedHops.entrySet().iterator();
        while (hit.hasNext()) {
            Map.Entry<String, CachedHop> e = hit.next();
            CachedHop ch = e.getValue();
            if (railsRemoved && !ch.authoritative) {
                hit.remove();
                changed = true;
                continue;
            }
            long[] pair = parseHopKey(e.getKey());
            if (pair == null || !activePlatformIds.contains(pair[0]) || !activePlatformIds.contains(pair[1])) {
                hit.remove();
                changed = true;
                continue;
            }
            long curHash = computeHopEndpointHash(platformById.get(pair[0]), platformById.get(pair[1]));
            if (curHash != 0L && ch.endpointHash != 0L && ch.endpointHash != curHash) {
                hit.remove();
                changed = true;
            }
        }
        if (changed) {
            failedHopRevision.clear();
        }
        return changed;
    }

    /** G1: In multiplayer, removes deleted rails whose both endpoints are well inside the player's loaded sync radius. */
    private static boolean reconcileNearbyMpRailsLocked(double playerX, double playerZ, Set<String> loadedRailHexIds) {
        final double radiusSq = 56.0 * 56.0;
        boolean removed = false;
        Iterator<Map.Entry<String, CachedRail>> it = cachedRails.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, CachedRail> e = it.next();
            if (loadedRailHexIds.contains(e.getKey())) continue;
            CachedRail r = e.getValue();
            double d1 = (r.pos1.x - playerX) * (r.pos1.x - playerX) + (r.pos1.z - playerZ) * (r.pos1.z - playerZ);
            double d2 = (r.pos2.x - playerX) * (r.pos2.x - playerX) + (r.pos2.z - playerZ) * (r.pos2.z - playerZ);
            if (d1 <= radiusSq && d2 <= radiusSq) {
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            invalidateSynthesizedHopsLocked();
            failedHopRevision.clear();
        }
        return removed;
    }

    private static void invalidateSynthesizedHopsLocked() {
        Iterator<Map.Entry<String, CachedHop>> it = cachedHops.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().authoritative) {
                it.remove();
            }
        }
    }

    private static long[] parseHopKey(String key) {
        if (key == null) return null;
        int sep = key.indexOf("->");
        if (sep <= 0 || sep + 2 >= key.length()) return null;
        try {
            return new long[]{Long.parseLong(key.substring(0, sep)), Long.parseLong(key.substring(sep + 2))};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Extracts curved hop polylines AND individual rail segments from a {@code List<PathData>}
     * (from {@link Depot#getPath()} or {@link VehicleExtension#vehicleExtraData}).
     *
     * <p>G17: Verifies that endpoints are real platforms (never Sidings) and checks consecutive
     * {@code stopIndex} progression; G1: updates stale cached hops whenever geometry or endpoints change.
     */
    private static boolean harvestPathListLocked(List<PathData> path, long leadingFirstPlatformId,
                                                 Map<Long, Platform> platformById,
                                                 Set<String> knownRouteHops, long nowMs) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        boolean learned = false;
        List<Integer> stopIdxs = new ArrayList<>();
        for (int i = 0; i < path.size(); i++) {
            PathData pd = path.get(i);
            if (pd == null) continue;
            if (harvestPathDataRailLocked(pd, nowMs)) {
                learned = true;
            }
            long sid = pd.getSavedRailBaseId();
            if (sid != 0L && isValidPlatformStop(pd, sid, platformById)) {
                stopIdxs.add(i);
            }
        }
        if (stopIdxs.isEmpty()) {
            return learned;
        }

        // First hop of a Depot: Depot.path[0] starts right after the first platform of route 0.
        if (leadingFirstPlatformId != 0L) {
            int firstStopIdx = stopIdxs.get(0);
            PathData targetPd = path.get(firstStopIdx);
            long targetPid = targetPd.getSavedRailBaseId();
            if (targetPid != 0L && targetPid != leadingFirstPlatformId) {
                String hopKey = leadingFirstPlatformId + "->" + targetPid;
                if (knownRouteHops == null || knownRouteHops.isEmpty() || knownRouteHops.contains(hopKey)) {
                    Platform pStart = platformById != null ? platformById.get(leadingFirstPlatformId) : null;
                    Platform pEnd = platformById != null ? platformById.get(targetPid) : null;
                    long epHash = computeHopEndpointHash(pStart, pEnd);
                    double[] startMid = platformMidPoint(pStart);
                    List<double[]> curve = samplePathHop(path, 0, firstStopIdx, startMid, false);
                    if (curve != null && curve.size() >= 2 && upsertHopLocked(hopKey, curve, epHash, nowMs, true)) {
                        learned = true;
                    }
                }
            }
        }

        for (int k = 0; k + 1 < stopIdxs.size(); k++) {
            int a = stopIdxs.get(k);
            int b = stopIdxs.get(k + 1);
            PathData pdA = path.get(a);
            PathData pdB = path.get(b);
            // G17: Require consecutive stop indices when populated (avoids spanning across depot/siding jumps)
            int siA = safeStopIndex(pdA);
            int siB = safeStopIndex(pdB);
            if (siA > 0 && siB > 0 && siB != siA + 1) {
                continue;
            }
            long pA = pdA.getSavedRailBaseId();
            long pB = pdB.getSavedRailBaseId();
            if (pA == 0L || pB == 0L || pA == pB) continue;
            String hopKey = pA + "->" + pB;
            // G17: Only cache hops that match an actual consecutive stop pair of a known route (when index is available)
            if (knownRouteHops != null && !knownRouteHops.isEmpty() && !knownRouteHops.contains(hopKey)) {
                continue;
            }
            long epHash = computeHopEndpointHash(
                    platformById != null ? platformById.get(pA) : null,
                    platformById != null ? platformById.get(pB) : null);
            List<double[]> curve = samplePathHop(path, a, b, null, true);
            if (curve != null && curve.size() >= 2 && upsertHopLocked(hopKey, curve, epHash, nowMs, true)) {
                learned = true;
            }
        }
        return learned;
    }

    private static boolean isValidPlatformStop(PathData pd, long savedRailId, Map<Long, Platform> platformById) {
        try {
            Rail r = pd.getRail();
            if (r != null && r.isSiding()) {
                return false;
            }
            if (platformById != null && !platformById.isEmpty()) {
                if (platformById.containsKey(savedRailId)) {
                    return true;
                }
                return r != null && r.isPlatform();
            }
            return r == null || r.isPlatform() || pd.getDwellTime() > 1L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int safeStopIndex(PathData pd) {
        try {
            return pd.getStopIndex();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean upsertHopLocked(String hopKey, List<double[]> curve, long epHash, long nowMs, boolean auth) {
        List<double[]> bounded = clampPolyline(curve, MAX_POINTS_PER_HOP);
        CachedHop prev = cachedHops.get(hopKey);
        if (prev != null && prev.authoritative == auth
                && (epHash == 0L || prev.endpointHash == epHash)
                && curvesRoughlyEqual(prev.points, bounded)) {
            if (nowMs - prev.lastSeenMs > 3600_000L) {
                cachedHops.put(hopKey, new CachedHop(prev.points, prev.endpointHash, nowMs, auth));
            }
            return false;
        }
        cachedHops.put(hopKey, new CachedHop(bounded, epHash, nowMs, auth));
        failedHopRevision.remove(hopKey);
        return true;
    }

    private static boolean curvesRoughlyEqual(List<double[]> a, List<double[]> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            double[] pa = a.get(i);
            double[] pb = b.get(i);
            if (Math.abs(pa[0] - pb[0]) > 0.5 || Math.abs(pa[1] - pb[1]) > 0.5 || Math.abs(pa[2] - pb[2]) > 0.5) {
                return false;
            }
        }
        return true;
    }

    private static boolean harvestPathDataRailLocked(PathData pd, long nowMs) {
        try {
            Rail r = pd.getRail();
            if (r != null) {
                return harvestRailLocked(r, nowMs);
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
        return clampPolyline(simplifyPolyline(raw, CURVE_SIMPLIFY_EPS), MAX_POINTS_PER_HOP);
    }

    private static Vector safePathPos(PathData pd, double dist) {
        try {
            Vector v = pd.getPosition(dist);
            if (v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z)) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void appendPointDedup(List<double[]> pts, double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(z)) return;
        double safeY = Double.isFinite(y) ? y : 64.0;
        if (!pts.isEmpty()) {
            double[] last = pts.get(pts.size() - 1);
            double dx = x - last[0];
            double dy = safeY - last[1];
            double dz = z - last[2];
            if (dx * dx + dy * dy + dz * dz < 0.35 * 0.35) {
                return;
            }
        }
        pts.add(new double[]{x, safeY, z});
    }

    /** Downsamples an oversized polyline uniformly while preserving exact endpoints (G9). */
    public static List<double[]> clampPolyline(List<double[]> pts, int maxPoints) {
        if (pts == null || pts.size() <= maxPoints || maxPoints < 2) {
            return pts == null ? Collections.emptyList() : pts;
        }
        List<double[]> out = new ArrayList<>(maxPoints);
        int n = pts.size();
        for (int i = 0; i < maxPoints; i++) {
            int idx = (int) Math.round((double) i * (n - 1) / (maxPoints - 1));
            out.add(pts.get(idx));
        }
        return out;
    }

    /** 3D Douglas-Peucker polyline simplification (G12: preserves vertical elevation changes as well as XZ curves). */
    public static List<double[]> simplifyPolyline(List<double[]> pts, double epsilon) {
        if (pts == null || pts.size() <= 2) {
            return pts == null ? Collections.emptyList() : new ArrayList<>(pts);
        }
        int n = pts.size();
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        dpMark3D(pts, 0, n - 1, epsilon * epsilon, keep);
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (keep[i]) out.add(pts.get(i));
        }
        return out;
    }

    private static void dpMark3D(List<double[]> pts, int first, int last, double eps2, boolean[] keep) {
        if (last - first <= 1) return;
        double[] a = pts.get(first);
        double[] b = pts.get(last);
        double dx = b[0] - a[0];
        double dy = b[1] - a[1];
        double dz = b[2] - a[2];
        double len2 = dx * dx + dy * dy + dz * dz;
        double maxD2 = -1.0;
        int bestIdx = -1;
        for (int i = first + 1; i < last; i++) {
            double[] p = pts.get(i);
            double d2;
            if (len2 < 1e-8) {
                double ex = p[0] - a[0];
                double ey = p[1] - a[1];
                double ez = p[2] - a[2];
                d2 = ex * ex + ey * ey + ez * ez;
            } else {
                double t = ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy + (p[2] - a[2]) * dz) / len2;
                if (t < 0.0) t = 0.0;
                else if (t > 1.0) t = 1.0;
                double ex = p[0] - (a[0] + t * dx);
                double ey = p[1] - (a[1] + t * dy);
                double ez = p[2] - (a[2] + t * dz);
                d2 = ex * ex + ey * ey + ez * ez;
            }
            if (d2 > maxD2) {
                maxD2 = d2;
                bestIdx = i;
            }
        }
        if (bestIdx > first && maxD2 > eps2) {
            keep[bestIdx] = true;
            dpMark3D(pts, first, bestIdx, eps2, keep);
            dpMark3D(pts, bestIdx, last, eps2, keep);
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

    /**
     * Locates the integrated singleplayer MTR Simulator for the current dimension.
     * S7: Caches Simulator by world key + WeakReference so render frames never iterate {@code simulators}.
     * G19: Retries reflection after 10s cooldown (never permanently disabled by early startup order) with 60s rate-limited log.
     */
    public static Simulator findIntegratedSimulator(Minecraft mc) {
        if (mc == null || mc.getSingleplayerServer() == null || mc.level == null) {
            return null;
        }
        try {
            ResourceLocation dimLoc = mc.level.dimension() != null ? mc.level.dimension().location() : null;
            if (dimLoc == null) return null;
            String targetDim = dimLoc.getNamespace() + "/" + dimLoc.getPath();
            String lookupKey = WorldIdentity.computeWorldKey(mc) + "|" + targetDim;
            if (lookupKey.equals(cachedSimLookupKey)) {
                Simulator cached = cachedSimRef.get();
                if (cached != null && targetDim.equals(cached.dimension)) {
                    return cached;
                }
            }

            long now = System.currentTimeMillis();
            if (simInitMainField == null) {
                if (now - lastSimReflectFailMs < 10_000L) {
                    return null;
                }
                try {
                    Class<?> initClass = Class.forName("org.mtr.mod.Init");
                    Field mf = initClass.getDeclaredField("main");
                    mf.setAccessible(true);
                    simInitMainField = mf;
                } catch (Throwable t) {
                    lastSimReflectFailMs = now;
                    logSimReflectWarn(now, t);
                    return null;
                }
            }
            Field mf = simInitMainField;
            if (mf == null) return null;
            Object mainObj = mf.get(null);
            if (mainObj == null) return null;

            if (simListField == null) {
                if (now - lastSimReflectFailMs < 10_000L) {
                    return null;
                }
                try {
                    Field sf = mainObj.getClass().getDeclaredField("simulators");
                    sf.setAccessible(true);
                    simListField = sf;
                } catch (Throwable t) {
                    lastSimReflectFailMs = now;
                    logSimReflectWarn(now, t);
                    return null;
                }
            }
            Object simsObj = simListField.get(mainObj);
            if (!(simsObj instanceof Iterable)) return null;
            for (Object item : safeCopy((Iterable<?>) simsObj)) {
                if (item instanceof Simulator) {
                    Simulator sim = (Simulator) item;
                    if (targetDim.equals(sim.dimension)) {
                        cachedSimLookupKey = lookupKey;
                        cachedSimRef = new WeakReference<>(sim);
                        return sim;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void logSimReflectWarn(long nowMs, Throwable t) {
        if (nowMs - lastSimReflectWarnMs > 60_000L) {
            lastSimReflectWarnMs = nowMs;
            System.out.println("[MetroNav] Integrated MTR Simulator lookup failed: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void ensureWorldCache(Minecraft mc) {
        String key = WorldIdentity.computeWorldKey(mc);
        if (key.isEmpty()) return;
        Path dir = cacheDirFor(mc);

        final Path saveOldFile;
        final List<CachedRail> oldRailsSnap;
        final Map<String, CachedHop> oldHopsSnap;
        final long newEpoch;
        final Path loadNewFile;

        synchronized (CACHE_LOCK) {
            if (key.equals(currentWorldKey)) {
                return;
            }
            if (!currentWorldKey.isEmpty() && cacheDirty) {
                saveOldFile = cacheFileForDir(currentCacheDir, currentWorldKey);
                oldRailsSnap = new ArrayList<>(cachedRails.values());
                oldHopsSnap = new HashMap<>(cachedHops);
            } else {
                saveOldFile = null;
                oldRailsSnap = null;
                oldHopsSnap = null;
            }
            currentWorldKey = key;
            currentCacheDir = dir;
            newEpoch = WORLD_EPOCH.incrementAndGet();
            cachedRails.clear();
            cachedHops.clear();
            failedHopRevision.clear();
            cacheDirty = false;
            lastDebugSignature = "";
            harvestRailCursor = 0;
            loadNewFile = cacheFileForDir(dir, key);
        }

        latestSimIndex = null;
        latestSimWorldKey = "";
        latestSimFingerprint = 0L;
        lastSimTriggerMs = 0L;
        ACTIVE_SIM_BUILD_TOKEN.set(0L);

        // G7: Offload both old-world flush and new-world binary cache read onto background worker
        if (saveOldFile != null && oldRailsSnap != null && oldHopsSnap != null) {
            TRACK_WORKER.execute(() -> writeCacheFile(saveOldFile, oldRailsSnap, oldHopsSnap));
        }
        if (loadNewFile != null) {
            TRACK_WORKER.execute(() -> {
                Map<String, CachedRail> loadedRails = new LinkedHashMap<>();
                Map<String, CachedHop> loadedHops = new LinkedHashMap<>();
                if (!readCacheFile(loadNewFile, loadedRails, loadedHops, System.currentTimeMillis())) {
                    return;
                }
                boolean merged = false;
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != newEpoch || !key.equals(currentWorldKey)) {
                        return;
                    }
                    // Preserve any freshly harvested entries learned while disk load was running
                    for (Map.Entry<String, CachedRail> e : loadedRails.entrySet()) {
                        if (!cachedRails.containsKey(e.getKey())) {
                            cachedRails.put(e.getKey(), e.getValue());
                            merged = true;
                        }
                    }
                    for (Map.Entry<String, CachedHop> e : loadedHops.entrySet()) {
                        if (!cachedHops.containsKey(e.getKey())) {
                            cachedHops.put(e.getKey(), e.getValue());
                            merged = true;
                        }
                    }
                    if (merged) {
                        CACHE_REVISION.incrementAndGet();
                    }
                }
                if (merged) {
                    MtrBridge.bumpDataGeneration();
                }
            });
        }
    }

    private static Path cacheDirFor(Minecraft mc) {
        if (mc == null || mc.gameDirectory == null) {
            return null;
        }
        return mc.gameDirectory.toPath().resolve("config").resolve("metronav-tracks");
    }

    private static Path cacheFileForDir(Path dir, String key) {
        if (dir == null || key == null || key.isEmpty()) {
            return null;
        }
        String safe = key.replaceAll("[^a-zA-Z0-9._-]", "_");
        String suffix = "_" + Long.toHexString(WorldIdentity.fnv1a64(key));
        if (safe.length() > 72) {
            safe = safe.substring(0, 72);
        }
        return dir.resolve(safe + suffix + ".bin");
    }

    private static void maybeFlushDiskCacheLocked(Path dir, String key) {
        if (!cacheDirty || key == null || key.isEmpty() || dir == null) return;
        long now = System.currentTimeMillis();
        if (now - lastDiskSaveMs < DISK_SAVE_INTERVAL_MS) return;
        lastDiskSaveMs = now;
        cacheDirty = false;
        final long epoch = WORLD_EPOCH.get();
        final Path file = cacheFileForDir(dir, key);
        final List<CachedRail> railsSnap = new ArrayList<>(cachedRails.values());
        final Map<String, CachedHop> hopsSnap = new HashMap<>(cachedHops);
        if (file != null) {
            TRACK_WORKER.execute(() -> {
                boolean ok = writeCacheFile(file, railsSnap, hopsSnap);
                if (!ok) {
                    // G14: Restore dirty flag if disk write failed while still in the same world
                    synchronized (CACHE_LOCK) {
                        if (WORLD_EPOCH.get() == epoch && key.equals(currentWorldKey)) {
                            cacheDirty = true;
                        }
                    }
                }
            });
        }
    }

    /**
     * Pure-Java V2 binary track cache serializer (unit-testable; G8/G9/G14/G15):
     * - 32-bit int point counts (no short truncation)
     * - 64-bit double coordinates (no float32 quantization at huge coordinates)
     * - Unique temp file suffix (prevents dual-client collision) + 16 MB hard disk cap
     */
    public static boolean writeCacheFile(Path file, Collection<CachedRail> rails, Map<String, CachedHop> hops) {
        if (file == null || rails == null || hops == null) return false;
        Path tmp = null;
        try {
            Files.createDirectories(file.getParent());
            tmp = file.resolveSibling(file.getFileName().toString() + "." + System.nanoTime() + ".tmp");
            List<CachedRail> railList = new ArrayList<>(Math.min(rails.size(), MAX_CACHED_RAILS));
            for (CachedRail r : rails) {
                if (r != null && r.hexId != null && r.samples != null && r.samples.length >= 2) {
                    railList.add(r);
                    if (railList.size() >= MAX_CACHED_RAILS) break;
                }
            }
            List<Map.Entry<String, CachedHop>> hopList = new ArrayList<>(Math.min(hops.size(), MAX_CACHED_HOPS));
            for (Map.Entry<String, CachedHop> e : hops.entrySet()) {
                CachedHop h = e.getValue();
                if (e.getKey() != null && h != null && h.points != null && h.points.size() >= 2) {
                    hopList.add(e);
                    if (hopList.size() >= MAX_CACHED_HOPS) break;
                }
            }
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(CACHE_MAGIC);
                out.writeInt(CACHE_VERSION);
                out.writeInt(railList.size());
                for (CachedRail r : railList) {
                    out.writeUTF(r.hexId);
                    out.writeLong(r.pos1.x);
                    out.writeLong(r.pos1.y);
                    out.writeLong(r.pos1.z);
                    out.writeLong(r.pos2.x);
                    out.writeLong(r.pos2.y);
                    out.writeLong(r.pos2.z);
                    out.writeByte(r.angle1);
                    out.writeByte(r.angle2);
                    int flags = (r.allow1To2 ? 1 : 0)
                            | (r.allow2To1 ? 2 : 0)
                            | (r.canTurnBack ? 4 : 0)
                            | (r.isSiding ? 8 : 0)
                            | (r.isPlatform ? 16 : 0);
                    out.writeByte(flags);
                    out.writeDouble(r.length);
                    out.writeDouble(r.speed1Mps);
                    out.writeDouble(r.speed2Mps);
                    out.writeLong(r.lastSeenMs);
                    int sc = Math.min(r.samples.length, MAX_POINTS_PER_RAIL);
                    out.writeInt(sc);
                    for (int k = 0; k < sc; k++) {
                        int srcIdx = (sc == r.samples.length) ? k : (int) Math.round((double) k * (r.samples.length - 1) / (sc - 1));
                        double[] p = r.samples[srcIdx];
                        out.writeDouble(p[0]);
                        out.writeDouble(p[1]);
                        out.writeDouble(p[2]);
                    }
                }
                out.writeInt(hopList.size());
                for (Map.Entry<String, CachedHop> e : hopList) {
                    out.writeUTF(e.getKey());
                    CachedHop h = e.getValue();
                    out.writeLong(h.endpointHash);
                    out.writeLong(h.lastSeenMs);
                    out.writeBoolean(h.authoritative);
                    List<double[]> pts = clampPolyline(h.points, MAX_POINTS_PER_HOP);
                    out.writeInt(pts.size());
                    for (double[] p : pts) {
                        out.writeDouble(p[0]);
                        out.writeDouble(p[1]);
                        out.writeDouble(p[2]);
                    }
                }
            }
            if (Files.size(tmp) > MAX_DISK_CACHE_BYTES) {
                Files.deleteIfExists(tmp);
                return false;
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Throwable ignored) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Throwable ignored2) {
                }
            }
            return false;
        }
    }

    /**
     * Pure-Java V2 binary track cache reader with strict validation & TTL expiry (G1/G8/G9/G10/G15).
     * Rejects oversized files, invalid versions, NaN/Infinity coordinates, out-of-range angles/lengths,
     * and expired entries cleanly without poisoning the live cache.
     */
    public static boolean readCacheFile(Path file, Map<String, CachedRail> outRails,
                                        Map<String, CachedHop> outHops, long nowMs) {
        if (file == null || !Files.isRegularFile(file)) return false;
        try {
            long fileSize = Files.size(file);
            if (fileSize <= 0L || fileSize > MAX_DISK_CACHE_BYTES) {
                return false;
            }
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                if (in.readInt() != CACHE_MAGIC || in.readInt() != CACHE_VERSION) {
                    return false;
                }
                int railCnt = in.readInt();
                if (railCnt < 0 || railCnt > MAX_CACHED_RAILS) return false;
                for (int i = 0; i < railCnt; i++) {
                    String hex = in.readUTF();
                    PosKey p1 = new PosKey(in.readLong(), in.readLong(), in.readLong());
                    PosKey p2 = new PosKey(in.readLong(), in.readLong(), in.readLong());
                    int a1 = in.readByte();
                    int a2 = in.readByte();
                    int flags = in.readByte();
                    double len = in.readDouble();
                    double sp1 = in.readDouble();
                    double sp2 = in.readDouble();
                    long lastSeen = in.readLong();
                    int sc = in.readInt();
                    if (sc < 0 || sc > MAX_POINTS_PER_RAIL) return false;
                    double[][] samples = new double[sc][3];
                    boolean ptsValid = sc >= 2;
                    for (int k = 0; k < sc; k++) {
                        double x = in.readDouble();
                        double y = in.readDouble();
                        double z = in.readDouble();
                        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                            ptsValid = false;
                        }
                        samples[k][0] = x;
                        samples[k][1] = y;
                        samples[k][2] = z;
                    }
                    boolean expired = lastSeen > 0L && nowMs > lastSeen && (nowMs - lastSeen) > CACHE_TTL_MS;
                    boolean valid = ptsValid
                            && !hex.isEmpty()
                            && a1 >= -1 && a1 <= 15
                            && a2 >= -1 && a2 <= 15
                            && Double.isFinite(len) && len > 0.05 && len <= 50000.0
                            && Double.isFinite(sp1) && sp1 >= 0.0 && sp1 <= 200.0
                            && Double.isFinite(sp2) && sp2 >= 0.0 && sp2 <= 200.0
                            && !expired;
                    if (valid) {
                        outRails.put(hex, new CachedRail(
                                hex, p1, p2, a1, a2,
                                (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                                (flags & 8) != 0, (flags & 16) != 0,
                                len, sp1, sp2, lastSeen > 0L ? lastSeen : nowMs, samples));
                    }
                }
                int hopCnt = in.readInt();
                if (hopCnt < 0 || hopCnt > MAX_CACHED_HOPS) return false;
                for (int i = 0; i < hopCnt; i++) {
                    String hopKey = in.readUTF();
                    long epHash = in.readLong();
                    long lastSeen = in.readLong();
                    boolean auth = in.readBoolean();
                    int pc = in.readInt();
                    if (pc < 0 || pc > MAX_POINTS_PER_HOP) return false;
                    List<double[]> pts = new ArrayList<>(pc);
                    boolean ptsValid = pc >= 2;
                    for (int k = 0; k < pc; k++) {
                        double x = in.readDouble();
                        double y = in.readDouble();
                        double z = in.readDouble();
                        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                            ptsValid = false;
                        }
                        pts.add(new double[]{x, y, z});
                    }
                    boolean expired = lastSeen > 0L && nowMs > lastSeen && (nowMs - lastSeen) > CACHE_TTL_MS;
                    if (ptsValid && !hopKey.isEmpty() && !expired) {
                        outHops.put(hopKey, new CachedHop(pts, epHash, lastSeen > 0L ? lastSeen : nowMs, auth));
                    }
                }
                return true;
            }
        } catch (Throwable ignored) {
            outRails.clear();
            outHops.clear();
            return false;
        }
    }

    private static <T> List<T> safeCopy(Iterable<T> src) {
        if (src == null) return Collections.emptyList();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                List<T> out = new ArrayList<>();
                for (T item : src) {
                    if (item != null) out.add(item);
                }
                return out;
            } catch (Throwable ignored) {
            }
        }
        return Collections.emptyList();
    }

    private static Object readField(Object o, String name) {
        if (o == null || name == null) return null;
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
