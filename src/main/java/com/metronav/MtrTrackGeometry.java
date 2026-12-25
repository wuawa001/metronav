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
import org.mtr.core.data.SimplifiedRoute;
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
    public static final int CACHE_VERSION = 3;
    private static final double CURVE_SAMPLE_STEP = 8.0;
    private static final double RAIL_SIMPLIFY_EPS = 0.25;
    private static final double CURVE_SIMPLIFY_EPS = 1.0;

    // G7: Bounded A* & async build budgets (zero heavy CPU work under CACHE_LOCK or main thread)
    public static final int MAX_ASTAR_EXPANSIONS_PER_HOP = 4000;
    public static final int MAX_TOTAL_ASTAR_EXPANSIONS = 12000;
    private static final int MAX_ASTAR_HOPS_PER_PASS = 6;
    private static final int MAX_HARVEST_RAILS_PER_TICK = 256;
    private static final int MAX_RECONCILE_HEXIDS_PER_TICK = 2048;
    private static final int MAX_HARVEST_VEHICLES_PER_TICK = 64;
    public static final int MAX_SIM_RAILS_PER_BUILD = 2048;
    public static final int MAX_SIM_DEPOT_HOPS_PER_BUILD = 256;
    private static final long MAX_SIM_BUILD_BUDGET_MS = 1500L;

    // G8 / G1 / G14: Hard memory, disk, rail-fingerprint, and flush retention bounds
    public static final int MAX_CACHED_RAILS = 20000;
    public static final int MAX_CACHED_HOPS = 8000;
    public static final int MAX_POINTS_PER_RAIL = 512;
    public static final int MAX_POINTS_PER_HOP = 2048;
    public static final int MAX_RAIL_HEXIDS_PER_HOP = 256;
    public static final long MAX_DISK_CACHE_BYTES = 16L * 1024L * 1024L;
    public static final long MAX_TOTAL_TRACK_CACHE_BYTES = 64L * 1024L * 1024L;
    public static final long CACHE_TTL_MS = 14L * 24L * 3600L * 1000L;
    private static final long DISK_SAVE_INTERVAL_MS = 15000L;
    private static final long SIM_REFRESH_MIN_MS = 2500L;
    private static final long SIM_BUILD_TIMEOUT_MS = 10000L;
    private static final long CLIENT_REFRESH_MIN_MS = 1000L;
    private static final int MAX_PENDING_DISK_FLUSHES = 4;
    private static final int MAX_DISK_FLUSH_RETRIES = 3;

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

        /** Deterministic geometry fingerprint for G1 middle-track edit detection. */
        public long geometryHash() {
            long h = 0xcbf29ce484222325L;
            if (hexId != null) h = mix(h, WorldIdentity.fnv1a64(hexId));
            if (pos1 != null) h = mix(mix(mix(h, pos1.x), pos1.y), pos1.z);
            if (pos2 != null) h = mix(mix(mix(h, pos2.x), pos2.y), pos2.z);
            h = mix(h, angle1);
            h = mix(h, angle2);
            int flags = (allow1To2 ? 1 : 0) | (allow2To1 ? 2 : 0) | (canTurnBack ? 4 : 0)
                    | (isSiding ? 8 : 0) | (isPlatform ? 16 : 0);
            h = mix(h, flags);
            h = mix(h, Math.round(length * 4.0));
            h = mix(h, Math.round(speed1Mps * 2.0));
            h = mix(h, Math.round(speed2Mps * 2.0));
            return h == 0L ? 1L : h;
        }
    }

    public static final class CachedHop {
        public final List<double[]> points;
        public final long endpointHash;
        public final long lastSeenMs;
        public final boolean authoritative;
        public final long railFingerprint;
        public final List<String> railHexIds;

        public CachedHop(List<double[]> points, long endpointHash, long lastSeenMs, boolean authoritative) {
            this(points, endpointHash, lastSeenMs, authoritative, 0L, Collections.emptyList());
        }

        public CachedHop(List<double[]> points, long endpointHash, long lastSeenMs, boolean authoritative,
                         long railFingerprint, List<String> railHexIds) {
            this.points = points;
            this.endpointHash = endpointHash;
            this.lastSeenMs = lastSeenMs;
            this.authoritative = authoritative;
            this.railFingerprint = railFingerprint;
            if (railHexIds == null || railHexIds.isEmpty()) {
                this.railHexIds = Collections.emptyList();
            } else {
                int lim = Math.min(railHexIds.size(), MAX_RAIL_HEXIDS_PER_HOP);
                List<String> copy = new ArrayList<>(lim);
                for (int i = 0; i < lim; i++) {
                    String hx = railHexIds.get(i);
                    if (hx != null && !hx.isEmpty()) copy.add(hx);
                }
                this.railHexIds = copy.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(copy);
            }
        }
    }

    private static final class SampledHop {
        final String hopKey;
        final List<double[]> points;
        final long endpointHash;
        final boolean authoritative;
        final List<String> railHexIds;

        SampledHop(String hopKey, List<double[]> points, long endpointHash, boolean authoritative, List<String> railHexIds) {
            this.hopKey = hopKey;
            this.points = points;
            this.endpointHash = endpointHash;
            this.authoritative = authoritative;
            this.railHexIds = railHexIds != null ? railHexIds : Collections.emptyList();
        }
    }

    private static final class AstarPathResult {
        final List<double[]> points;
        final List<String> railHexIds;

        AstarPathResult(List<double[]> points, List<String> railHexIds) {
            this.points = points;
            this.railHexIds = railHexIds;
        }
    }

    private static final class AstarBatchOutcome {
        final Map<String, CachedHop> solved = new LinkedHashMap<>();
        final List<String> failedKeys = new ArrayList<>();
    }

    private static final class PendingDiskFlush {
        final String worldKey;
        final Path cacheFile;
        final List<CachedRail> rails;
        final Map<String, CachedHop> hops;
        int attempts;
        long nextRetryMs;

        PendingDiskFlush(String worldKey, Path cacheFile, List<CachedRail> rails, Map<String, CachedHop> hops) {
            this.worldKey = worldKey;
            this.cacheFile = cacheFile;
            this.rails = rails;
            this.hops = hops;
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
        final List<SimplifiedRoute> simplifiedRoutes = new ArrayList<>();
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
    private static final Map<String, PendingDiskFlush> pendingFlushes = new LinkedHashMap<>();
    private static boolean cacheDirty = false;
    private static long lastDiskSaveMs = 0L;
    private static String lastDebugSignature = "";

    // Async singleplayer Simulator index cache (G7: zero main-thread blocking)
    private static volatile RailwayIndex latestSimIndex = null;
    private static volatile String latestSimWorldKey = "";
    private static volatile long latestSimFingerprint = 0L;
    private static volatile long lastSimTriggerMs = 0L;
    private static final AtomicLong ACTIVE_SIM_BUILD_TOKEN = new AtomicLong(0L);
    private static final AtomicLong SIM_TOKEN_SEQ = new AtomicLong(0L);
    private static volatile boolean simForceRefresh = false;
    private static volatile boolean simHasRemainingWork = false;

    // Async multiplayer / cold-start client index cache (G7: buildMerged never runs on main thread)
    private static volatile RailwayIndex latestClientIndex = null;
    private static volatile String latestClientWorldKey = "";
    private static volatile long latestClientFingerprint = 0L;
    private static volatile long lastClientTriggerMs = 0L;
    private static final AtomicLong ACTIVE_CLIENT_BUILD_TOKEN = new AtomicLong(0L);
    private static final AtomicLong CLIENT_TOKEN_SEQ = new AtomicLong(0L);

    // Async MP A* and sharded client harvest / reconciliation state (G1 / G7)
    private static final AtomicBoolean mpAstarInFlight = new AtomicBoolean(false);
    private static final AtomicBoolean harvestInFlight = new AtomicBoolean(false);
    private static int harvestRailCursor = 0;
    private static int mpReconcileCursor = 0;
    private static double mpReconcileAnchorX = Double.NaN;
    private static double mpReconcileAnchorZ = Double.NaN;
    private static boolean mpReconcileAnchorValid = false;
    private static final Set<String> mpReconcileSeenHexIds = new HashSet<>();

    // Cached reflection handles for Platform position1 / position2 (G16 zero per-call lookup)
    private static volatile boolean savedRailPosFieldsInit = false;
    private static Field fieldSavedRailPos1 = null;
    private static Field fieldSavedRailPos2 = null;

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

    /** Returns true if the current world does not yet have a warmed background RailwayIndex (G7). */
    public static boolean needsWarmIndex(Minecraft mc) {
        if (mc == null || mc.level == null) return false;
        String wk = WorldIdentity.computeWorldKey(mc);
        if (wk.isEmpty()) return false;
        if (latestSimIndex != null && wk.equals(latestSimWorldKey)) return false;
        if (latestClientIndex != null && wk.equals(latestClientWorldKey)) return false;
        return ACTIVE_SIM_BUILD_TOKEN.get() == 0L && ACTIVE_CLIENT_BUILD_TOKEN.get() == 0L;
    }

    /** Returns count of cached curved hops currently held in memory for the active world. */
    public static int cachedHopCount() {
        synchronized (CACHE_LOCK) {
            return cachedHops.size();
        }
    }

    /**
     * Pure-Java authoritative hop curve importer (unit-testable without Minecraft instance).
     * Stores server-provided real track polylines into {@code cachedHops} so multiplayer clients
     * immediately render 100% curved tracks across the entire city without visiting every rail chunk.
     */
    public static int importServerCurvesDirect(Map<String, List<double[]>> serverHops) {
        if (serverHops == null || serverHops.isEmpty()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int imported = 0;
        synchronized (CACHE_LOCK) {
            for (Map.Entry<String, List<double[]>> e : serverHops.entrySet()) {
                String hopKey = e.getKey();
                List<double[]> pts = e.getValue();
                if (hopKey == null || hopKey.isEmpty() || pts == null || pts.size() < 2) {
                    continue;
                }
                List<double[]> clean = new ArrayList<>(Math.min(pts.size(), MAX_POINTS_PER_HOP));
                for (double[] p : pts) {
                    if (p != null && p.length >= 3
                            && Double.isFinite(p[0]) && Double.isFinite(p[1]) && Double.isFinite(p[2])) {
                        clean.add(new double[]{p[0], p[1], p[2]});
                    }
                }
                if (clean.size() < 2) continue;
                List<double[]> bounded = clampPolyline(clean, MAX_POINTS_PER_HOP);
                cachedHops.put(hopKey, new CachedHop(bounded, 0L, now, true, 0L, Collections.emptyList()));
                failedHopRevision.remove(hopKey);
                failedHopRetryAfterMs.remove(hopKey);
                failedHopAttempts.remove(hopKey);
                imported++;
            }
            if (imported > 0) {
                cacheDirty = true;
                CACHE_REVISION.incrementAndGet();
            }
        }
        return imported;
    }

    /**
     * Imports authoritative server-extracted MTR track curves asynchronously onto the active world cache,
     * persists them to {@code config/metronav-tracks/*.bin}, and triggers an immediate UI/index rebuild.
     */
    public static void importServerCurves(Minecraft mc, Map<String, List<double[]>> serverHops, int bundleCrc) {
        if (mc == null || mc.level == null || serverHops == null || serverHops.isEmpty()) {
            return;
        }
        ensureWorldCache(mc);
        final long epoch = WORLD_EPOCH.get();
        final String wk = WorldIdentity.computeWorldKey(mc);
        final Path cacheDir = cacheDirFor(mc);
        TRACK_WORKER.execute(() -> {
            try {
                PendingDiskFlush flushSnap = null;
                int imported = 0;
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                        return;
                    }
                    imported = importServerCurvesDirect(serverHops);
                    if (imported > 0 && cacheDir != null && !wk.isEmpty()) {
                        lastDiskSaveMs = System.currentTimeMillis();
                        cacheDirty = false;
                        Path file = cacheFileForDir(cacheDir, wk);
                        flushSnap = enqueuePendingFlushLocked(
                                wk, file,
                                new ArrayList<>(cachedRails.values()),
                                new HashMap<>(cachedHops));
                    }
                }
                if (flushSnap != null) {
                    executeFlushAndTrack(flushSnap);
                }
                if (imported > 0) {
                    latestClientFingerprint = 0L;
                    lastClientTriggerMs = 0L;
                    MtrBridge.bumpDataGeneration();
                    System.out.println("[MetroNav] Imported " + imported
                            + " server MTR track curves (crc=" + Integer.toHexString(bundleCrc) + ")");
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /** Marks the cached singleplayer Simulator index for an immediate background refresh. */
    public static void requestSimRefresh() {
        simForceRefresh = true;
        lastSimTriggerMs = 0L;
    }

    /** Flushes dirty disk cache with failure retention and resets world-scoped state on disconnect (G14). */
    public static void onWorldUnload(Minecraft mc) {
        final PendingDiskFlush pendingSnap;
        synchronized (CACHE_LOCK) {
            if (!currentWorldKey.isEmpty() && cacheDirty) {
                Path cacheFile = cacheFileForDir(currentCacheDir, currentWorldKey);
                pendingSnap = enqueuePendingFlushLocked(
                        currentWorldKey, cacheFile,
                        new ArrayList<>(cachedRails.values()),
                        new HashMap<>(cachedHops));
                cacheDirty = false;
            } else {
                pendingSnap = null;
            }
            WORLD_EPOCH.incrementAndGet();
            currentWorldKey = "";
            cachedRails.clear();
            cachedHops.clear();
            failedHopRevision.clear();
            failedHopRetryAfterMs.clear();
            failedHopAttempts.clear();
            mpReconcileSeenHexIds.clear();
            lastDebugSignature = "";
            harvestRailCursor = 0;
            mpReconcileCursor = 0;
            mpReconcileAnchorValid = false;
        }
        latestSimIndex = null;
        latestSimWorldKey = "";
        latestSimFingerprint = 0L;
        lastSimTriggerMs = 0L;
        simHasRemainingWork = false;
        latestClientIndex = null;
        latestClientWorldKey = "";
        latestClientFingerprint = 0L;
        lastClientTriggerMs = 0L;
        cachedSimLookupKey = "";
        cachedSimRef = new WeakReference<>(null);
        ACTIVE_SIM_BUILD_TOKEN.set(0L);
        ACTIVE_CLIENT_BUILD_TOKEN.set(0L);
        if (pendingSnap != null) {
            submitFlushAsync(pendingSnap);
        }
    }

    private static PendingDiskFlush enqueuePendingFlushLocked(
            String wk, Path file, List<CachedRail> rails, Map<String, CachedHop> hops
    ) {
        if (wk == null || wk.isEmpty() || file == null || rails == null || hops == null) {
            return null;
        }
        if (!pendingFlushes.containsKey(wk) && pendingFlushes.size() >= MAX_PENDING_DISK_FLUSHES) {
            Iterator<String> it = pendingFlushes.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        PendingDiskFlush snap = new PendingDiskFlush(wk, file, rails, hops);
        pendingFlushes.put(wk, snap);
        return snap;
    }

    private static void submitFlushAsync(PendingDiskFlush snap) {
        if (snap == null) return;
        TRACK_WORKER.execute(() -> executeFlushAndTrack(snap));
    }

    private static boolean executeFlushAndTrack(PendingDiskFlush snap) {
        if (snap == null) return false;
        boolean ok = writeCacheFile(snap.cacheFile, snap.rails, snap.hops);
        synchronized (CACHE_LOCK) {
            if (ok) {
                if (pendingFlushes.get(snap.worldKey) == snap) {
                    pendingFlushes.remove(snap.worldKey);
                }
            } else {
                snap.attempts++;
                snap.nextRetryMs = System.currentTimeMillis() + 5000L * snap.attempts;
                if (snap.worldKey.equals(currentWorldKey)) {
                    // Live world is still active: restore dirty flag so next flush captures latest state
                    cacheDirty = true;
                    if (pendingFlushes.get(snap.worldKey) == snap) {
                        pendingFlushes.remove(snap.worldKey);
                    }
                } else if (pendingFlushes.get(snap.worldKey) == null) {
                    // Retain snapshot for retry / re-entry / shutdown flush (G14)
                    pendingFlushes.put(snap.worldKey, snap);
                }
            }
        }
        return ok;
    }

    /** Unit-testable G14 retention flush: queues snapshot and retains it on write failure for retry. */
    public static boolean flushSnapshotWithRetention(String worldKey, Path file,
                                                     Collection<CachedRail> rails,
                                                     Map<String, CachedHop> hops) {
        PendingDiskFlush snap;
        synchronized (CACHE_LOCK) {
            snap = enqueuePendingFlushLocked(
                    worldKey, file,
                    new ArrayList<>(rails != null ? rails : Collections.emptyList()),
                    new HashMap<>(hops != null ? hops : Collections.emptyMap()));
        }
        return executeFlushAndTrack(snap);
    }

    /** Returns count of retained unflushed snapshots awaiting retry or shutdown flush (G14). */
    public static int pendingFlushCount() {
        synchronized (CACHE_LOCK) {
            return pendingFlushes.size();
        }
    }

    /** Retries all retained pending disk flushes synchronously (used by shutdown hook and tests, G14). */
    public static boolean retryPendingFlushesSync() {
        List<PendingDiskFlush> snaps;
        synchronized (CACHE_LOCK) {
            if (pendingFlushes.isEmpty()) return true;
            snaps = new ArrayList<>(pendingFlushes.values());
        }
        boolean allOk = true;
        for (PendingDiskFlush snap : snaps) {
            if (!executeFlushAndTrack(snap)) {
                allOk = false;
            }
        }
        return allOk;
    }

    private static void flushDirtySync(long maxWaitMs) {
        List<PendingDiskFlush> toFlush = new ArrayList<>();
        synchronized (CACHE_LOCK) {
            if (!currentWorldKey.isEmpty() && cacheDirty) {
                Path cacheFile = cacheFileForDir(currentCacheDir, currentWorldKey);
                PendingDiskFlush cur = enqueuePendingFlushLocked(
                        currentWorldKey, cacheFile,
                        new ArrayList<>(cachedRails.values()),
                        new HashMap<>(cachedHops));
                cacheDirty = false;
                if (cur != null) {
                    toFlush.add(cur);
                }
            }
            for (PendingDiskFlush p : pendingFlushes.values()) {
                if (!toFlush.contains(p)) {
                    toFlush.add(p);
                }
            }
        }
        if (toFlush.isEmpty()) return;
        try {
            Future<?> fut = TRACK_WORKER.submit(() -> {
                for (PendingDiskFlush snap : toFlush) {
                    executeFlushAndTrack(snap);
                }
            });
            fut.get(maxWaitMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            // Direct fallback write if worker was busy during shutdown
            for (PendingDiskFlush snap : toFlush) {
                executeFlushAndTrack(snap);
            }
        }
    }

    /**
     * Fast change fingerprint (G16): mixes world key, collection sizes, station bounds,
     * platform endpoint coordinates, full route stop IDs, depot generation timestamps, and cache revision.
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
            RailwayIndex clientIdx = latestClientIndex;
            if (clientIdx != null) {
                h = mix(h, System.identityHashCode(clientIdx));
            }
        } catch (Throwable ignored) {
        }
        return h;
    }

    /** Unit-testable G16 data checksum including platform coordinates and full route stop lists. */
    public static long computeDataChecksum(Data d) {
        return mixDataChecksum(1469598103934665603L, d, 128);
    }

    private static long mixDataChecksum(long h, Data d, int maxRouteSample) {
        if (d == null) return h;
        try {
            h = mix(h, d.stations != null ? d.stations.size() : 0);
            h = mix(h, d.platforms != null ? d.platforms.size() : 0);
            h = mix(h, d.routes != null ? d.routes.size() : 0);
            h = mix(h, d.rails != null ? d.rails.size() : 0);
            // G16: Mix station names/colors/bounds
            if (d.stations != null && !d.stations.isEmpty()) {
                int sc = 0;
                for (Station st : d.stations) {
                    if (st == null) continue;
                    h = mix(h, st.getId());
                    h = mix(h, st.getColor());
                    String nm = st.getName();
                    if (nm != null) h = mix(h, nm.hashCode());
                    h = mix(h, st.getMinX());
                    h = mix(h, st.getMaxX());
                    h = mix(h, st.getMinZ());
                    h = mix(h, st.getMaxZ());
                    if (++sc >= 256) break;
                }
            }
            // G16: Mix platform coordinates (position1/position2 or midpoint) so moving platforms without changing counts invalidates fingerprint
            if (d.platforms != null && !d.platforms.isEmpty()) {
                int pSize = d.platforms.size();
                int stride = Math.max(1, pSize / 1024);
                int idx = 0;
                int pc = 0;
                for (Platform p : d.platforms) {
                    if (p == null) continue;
                    if (idx++ % stride != 0) continue;
                    h = mix(h, p.getId());
                    PosKey[] ends = platformEndpoints(p);
                    if (ends != null) {
                        h = mix(mix(mix(h, ends[0].x), ends[0].y), ends[0].z);
                        h = mix(mix(mix(h, ends[1].x), ends[1].y), ends[1].z);
                    } else {
                        Position mid = p.getMidPosition();
                        if (mid != null) {
                            h = mix(mix(mix(h, mid.getX()), mid.getY()), mid.getZ());
                        }
                    }
                    if (++pc >= 1024) break;
                }
            } else if (d.platformIdToPosition != null && !d.platformIdToPosition.isEmpty()) {
                final long[] acc = new long[]{h};
                final int[] cnt = new int[]{0};
                d.platformIdToPosition.forEach((Long pid, Position pos) -> {
                    if (cnt[0] >= 1024 || pid == null || pos == null) return;
                    long v = acc[0];
                    v = mix(v, pid);
                    v = mix(mix(mix(v, pos.getX()), pos.getY()), pos.getZ());
                    acc[0] = v;
                    cnt[0]++;
                });
                h = acc[0];
            }
            // G16: Mix route metadata and ALL stop platform IDs (catches intermediate stop edits without changing count)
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
                    for (int k = 0; k < rsz; k++) {
                        RoutePlatformData rpd = rpds.get(k);
                        Platform p = rpd != null ? rpd.getPlatform() : null;
                        if (p != null) {
                            h = mix(h, p.getId());
                        }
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
    /**
     * Passively harvests a bounded batch of loaded rails & live vehicle PathData off the main thread (G1/G7/G11).
     * Main thread only copies bounded rail/vehicle refs (< 0.1ms); ALL heavy sampling runs unlocked on TRACK_WORKER,
     * and deleted-rail reconciliation shards across up to 2048 rails per pass so large networks (>256 rails) always reconcile.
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
        List<Rail> reconcileShard = new ArrayList<>();
        boolean startsSweep = false;
        boolean finishesSweep = false;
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
                    } else {
                        int start = harvestRailCursor % total;
                        for (int i = 0; i < MAX_HARVEST_RAILS_PER_TICK; i++) {
                            railBatch.add(allRails.get((start + i) % total));
                        }
                        harvestRailCursor = (start + MAX_HARVEST_RAILS_PER_TICK) % total;
                    }
                    // G1: Sharded reconciliation over ALL loaded rails (works regardless of total > 256)
                    if (mpReconcileCursor >= total) {
                        mpReconcileCursor = 0;
                    }
                    startsSweep = (mpReconcileCursor == 0);
                    int end = Math.min(total, mpReconcileCursor + MAX_RECONCILE_HEXIDS_PER_TICK);
                    for (int i = mpReconcileCursor; i < end; i++) {
                        reconcileShard.add(allRails.get(i));
                    }
                    finishesSweep = (end >= total);
                    mpReconcileCursor = finishesSweep ? 0 : end;
                } else {
                    // Loaded rails dropped to empty around player: allow single-pass nearby reconciliation
                    startsSweep = true;
                    finishesSweep = true;
                    mpReconcileCursor = 0;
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

        final boolean fStartsSweep = startsSweep;
        final boolean fFinishesSweep = finishesSweep;
        if (railBatch.isEmpty() && vehiclePaths.isEmpty() && !fFinishesSweep) {
            harvestInFlight.set(false);
            return false;
        }

        TRACK_WORKER.execute(() -> {
            try {
                long now = System.currentTimeMillis();
                // 1. Brief lock: snapshot existing CachedRail entries for fast unchanged check
                Map<String, CachedRail> existingSnap = new HashMap<>(railBatch.size() * 2 + 16);
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                        return;
                    }
                    for (Rail r : railBatch) {
                        if (r == null) continue;
                        try {
                            String hx = r.getHexId();
                            if (hx != null && !hx.isEmpty()) {
                                CachedRail ex = cachedRails.get(hx);
                                if (ex != null) existingSnap.put(hx, ex);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }

                // 2. UNLOCKED heavy sampling: RailMath + PathData + shard hexIds (zero CACHE_LOCK hold)
                List<CachedRail> sampledRails = new ArrayList<>();
                List<String> touchedUnchanged = new ArrayList<>();
                for (Rail r : railBatch) {
                    sampleRailUnlocked(r, existingSnap, now, sampledRails, touchedUnchanged);
                }
                List<SampledHop> sampledHops = new ArrayList<>();
                for (List<PathData> vp : vehiclePaths) {
                    samplePathListUnlocked(vp, 0L, platformSnap, null, existingSnap, now,
                            sampledRails, touchedUnchanged, sampledHops, null, 0L);
                }
                List<String> shardHexIds = new ArrayList<>(reconcileShard.size());
                for (Rail r : reconcileShard) {
                    if (r == null) continue;
                    try {
                        String hx = r.getHexId();
                        if (hx != null && !hx.isEmpty()) shardHexIds.add(hx);
                    } catch (Throwable ignored) {
                    }
                }

                // 3. Brief lock: commit sampled rails/hops, sharded MP reconciliation, and rail-fingerprint invalidation
                boolean changed = false;
                List<PendingDiskFlush> flushesToRun = null;
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                        return;
                    }
                    Set<String> mutatedRailHexIds = new HashSet<>();
                    for (String hx : touchedUnchanged) {
                        CachedRail ex = cachedRails.get(hx);
                        if (ex != null && now - ex.lastSeenMs > 3600_000L) {
                            cachedRails.put(hx, ex.withLastSeen(now));
                        }
                    }
                    for (CachedRail updated : sampledRails) {
                        if (commitRailLocked(updated, mutatedRailHexIds)) {
                            changed = true;
                        }
                    }
                    if (fStartsSweep) {
                        mpReconcileSeenHexIds.clear();
                        mpReconcileAnchorX = playerX;
                        mpReconcileAnchorZ = playerZ;
                        mpReconcileAnchorValid = Double.isFinite(playerX) && Double.isFinite(playerZ);
                    }
                    mpReconcileSeenHexIds.addAll(shardHexIds);
                    if (fFinishesSweep && mpReconcileAnchorValid && Double.isFinite(playerX) && Double.isFinite(playerZ)) {
                        if (reconcileNearbyMpRailsLocked(mpReconcileAnchorX, mpReconcileAnchorZ,
                                playerX, playerZ, mpReconcileSeenHexIds, mutatedRailHexIds)) {
                            changed = true;
                        }
                        mpReconcileSeenHexIds.clear();
                        mpReconcileAnchorValid = false;
                    }
                    if (!mutatedRailHexIds.isEmpty()) {
                        if (invalidateHopsReferencingRailsLocked(mutatedRailHexIds)) {
                            changed = true;
                        }
                    }
                    for (SampledHop sh : sampledHops) {
                        long rf = computeHopRailFingerprint(sh.railHexIds, cachedRails);
                        if (upsertHopLocked(sh.hopKey, sh.points, sh.endpointHash, now, sh.authoritative, rf, sh.railHexIds)) {
                            changed = true;
                        }
                    }
                    if (changed) {
                        cacheDirty = true;
                        CACHE_REVISION.incrementAndGet();
                    }
                    flushesToRun = collectDueFlushesLocked(cacheDir, wk, now);
                }

                // 4. UNLOCKED: disk flush & UI generation bump
                if (flushesToRun != null) {
                    for (PendingDiskFlush f : flushesToRun) {
                        executeFlushAndTrack(f);
                    }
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
     * Returns the unified {@link RailwayIndex} without EVER running {@code buildMerged}, A*, or holding
     * {@code CACHE_LOCK} across heavy work on the main/render thread (G7).
     * <ul>
     *   <li>Singleplayer: returns {@code latestSimIndex} immediately and refreshes asynchronously with budgets.</li>
     *   <li>Multiplayer / cold-start: returns {@code latestClientIndex} immediately and triggers an async
     *       {@code RailwayIndex.buildMerged} + unlocked curve attach on {@code TRACK_WORKER}.</li>
     * </ul>
     */
    public static RailwayIndex buildFullIndex(Minecraft mc) {
        ensureWorldCache(mc);
        String wk = WorldIdentity.computeWorldKey(mc);
        long epoch = WORLD_EPOCH.get();
        long now = System.currentTimeMillis();

        Simulator sim = findIntegratedSimulator(mc);
        if (sim != null) {
            long simFp = computeSimQuickFingerprint(sim);
            boolean needRefresh = simForceRefresh
                    || (simHasRemainingWork && now - lastSimTriggerMs >= SIM_REFRESH_MIN_MS)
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

        // G7: Multiplayer / SP cold-start builds run asynchronously off the main thread
        MinecraftClientData inst = null;
        MinecraftClientData dash = null;
        try {
            inst = MinecraftClientData.getInstance();
        } catch (Throwable ignored) {
        }
        try {
            dash = MinecraftClientData.getDashboardInstance();
        } catch (Throwable ignored) {
        }
        long clientFp = computeClientQuickFingerprint(inst, dash);
        boolean needClientRefresh = latestClientIndex == null
                || !wk.equals(latestClientWorldKey)
                || (clientFp != latestClientFingerprint && now - lastClientTriggerMs >= CLIENT_REFRESH_MIN_MS);
        if (needClientRefresh && (inst != null || dash != null)) {
            dispatchAsyncClientIndexBuild(mc, inst, dash, wk, epoch, clientFp);
        }
        RailwayIndex cached = latestClientIndex;
        if (cached != null && wk.equals(latestClientWorldKey)) {
            return cached;
        }
        return new RailwayIndex();
    }

    private static long computeClientQuickFingerprint(MinecraftClientData inst, MinecraftClientData dash) {
        long h = 1469598103934665603L;
        if (inst != null) {
            h = mixDataChecksum(h, inst, 64);
            h = mix(h, inst.simplifiedRoutes != null ? inst.simplifiedRoutes.size() : 0);
        }
        if (dash != null) {
            h = mixDataChecksum(h, dash, 64);
        }
        h = mix(h, CACHE_REVISION.get());
        return h;
    }

    private static SnapshotData captureClientDataSnapshot(MinecraftClientData src) {
        if (src == null) return null;
        SnapshotData snap = new SnapshotData();
        try {
            snap.stations.addAll(safeCopy(src.stations));
            snap.platforms.addAll(safeCopy(src.platforms));
            snap.routes.addAll(safeCopy(src.routes));
            snap.depots.addAll(safeCopy(src.depots));
            if (src.stationIdMap != null) {
                snap.stationIdMap.putAll(src.stationIdMap);
            }
            if (src.platformIdMap != null) {
                snap.platformIdMap.putAll(src.platformIdMap);
            }
            if (src.routeIdMap != null) {
                snap.routeIdMap.putAll(src.routeIdMap);
            }
            if (src.platformIdToPosition != null) {
                snap.platformIdToPosition.putAll(src.platformIdToPosition);
            }
            for (Route r : snap.routes) {
                if (r == null) continue;
                try {
                    List<RoutePlatformData> rpds = r.getRoutePlatforms();
                    if (rpds != null) {
                        snap.routePlatforms.put(r.getId(), new ArrayList<>(rpds));
                    }
                } catch (Throwable ignored) {
                }
            }
            if (src.simplifiedRoutes != null) {
                snap.simplifiedRoutes.addAll(safeCopy(src.simplifiedRoutes));
            }
            Object mapObj = readField(src, "simplifiedRouteIdMap");
            if (mapObj instanceof Map) {
                for (Object val : safeCopy(((Map<?, ?>) mapObj).values())) {
                    if (val instanceof SimplifiedRoute) {
                        snap.simplifiedRoutes.add((SimplifiedRoute) val);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return snap;
    }

    private static void dispatchAsyncClientIndexBuild(
            Minecraft mc, MinecraftClientData inst, MinecraftClientData dash,
            String wk, long epoch, long clientFp
    ) {
        long now = System.currentTimeMillis();
        long curToken = ACTIVE_CLIENT_BUILD_TOKEN.get();
        if (curToken != 0L && now - lastClientTriggerMs < SIM_BUILD_TIMEOUT_MS) {
            return;
        }
        final long myToken = CLIENT_TOKEN_SEQ.incrementAndGet();
        if (!ACTIVE_CLIENT_BUILD_TOKEN.compareAndSet(curToken, myToken)) {
            return;
        }
        lastClientTriggerMs = now;
        final Path cacheDir = cacheDirFor(mc);

        // Main thread ONLY takes shallow reference snapshots (G5: fresher inst BEFORE stale dash)
        final List<Data> snapSources = new ArrayList<>(2);
        final Map<Long, List<RoutePlatformData>> mergedRoutePlats = new HashMap<>();
        final List<SimplifiedRoute> mergedSimplified = new ArrayList<>();
        SnapshotData instSnap = captureClientDataSnapshot(inst);
        if (instSnap != null) {
            snapSources.add(instSnap);
            mergedRoutePlats.putAll(instSnap.routePlatforms);
            mergedSimplified.addAll(instSnap.simplifiedRoutes);
        }
        SnapshotData dashSnap = captureClientDataSnapshot(dash);
        if (dashSnap != null) {
            snapSources.add(dashSnap);
            for (Map.Entry<Long, List<RoutePlatformData>> e : dashSnap.routePlatforms.entrySet()) {
                List<RoutePlatformData> prev = mergedRoutePlats.get(e.getKey());
                if (prev == null || (prev.size() < 2 && e.getValue().size() >= 2)) {
                    mergedRoutePlats.put(e.getKey(), e.getValue());
                }
            }
            mergedSimplified.addAll(dashSnap.simplifiedRoutes);
        }

        TRACK_WORKER.execute(() -> {
            try {
                if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                    return;
                }
                RailwayIndex built = RailwayIndex.buildMerged(snapSources, mergedRoutePlats, mergedSimplified);
                List<PendingHopRequest> missingHops = new ArrayList<>();
                if (!built.routes.isEmpty()) {
                    Map<Long, Platform> platformById = collectPlatforms(snapSources);
                    attachCachedCurvesUnlocked(built, platformById, missingHops, epoch, wk);
                }
                if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                    return;
                }
                latestClientIndex = built;
                latestClientWorldKey = wk;
                latestClientFingerprint = clientFp;
                try {
                    MtrLiveTracker.updateStationPlatforms(built);
                } catch (Throwable ignored) {
                }
                MtrBridge.bumpDataGeneration();
                if (!missingHops.isEmpty()) {
                    dispatchAsyncMpAstar(cacheDir, wk, epoch, missingHops);
                }
            } catch (Throwable ignored) {
            } finally {
                ACTIVE_CLIENT_BUILD_TOKEN.compareAndSet(myToken, 0L);
            }
        });
    }

    /**
     * Pure synchronous builder from pre-captured {@link Data} snapshots (used by background worker
     * and offline verification tests). Heavy sampling, curve attachment, and A* all run OUTSIDE {@code CACHE_LOCK}.
     */
    public static RailwayIndex buildIndexFromSources(
            List<? extends Data> sources,
            Map<Long, List<RoutePlatformData>> routePlatformSnapshots,
            Map<Long, List<PathData>> depotPathSnapshots,
            Set<String> authoritativeRailHexIds,
            Set<Long> authoritativePlatformIds
    ) {
        return buildIndexFromSources(sources, routePlatformSnapshots, depotPathSnapshots,
                authoritativeRailHexIds, authoritativePlatformIds, 0, 0, 0L, null);
    }

    private static RailwayIndex buildIndexFromSources(
            List<? extends Data> sources,
            Map<Long, List<RoutePlatformData>> routePlatformSnapshots,
            Map<Long, List<PathData>> depotPathSnapshots,
            Set<String> authoritativeRailHexIds,
            Set<Long> authoritativePlatformIds,
            int maxRailSamples,
            int maxDepotHops,
            long deadlineMs,
            boolean[] budgetHitOut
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

        // 1. Brief lock: snapshot existing rails for unchanged-rail fast-path
        Map<String, CachedRail> existingRailsSnap;
        synchronized (CACHE_LOCK) {
            existingRailsSnap = new HashMap<>(cachedRails);
        }

        // 2. UNLOCKED heavy sampling: rails + depot paths (with explicit G7 budgets)
        List<CachedRail> sampledRails = new ArrayList<>();
        List<String> touchedUnchanged = new ArrayList<>();
        List<SampledHop> sampledHops = new ArrayList<>();
        int railsSampledCount = 0;
        boolean budgetHit = false;

        outerRails:
        for (Data src : sources) {
            if (src == null || src.rails == null) continue;
            for (Rail r : safeCopy(src.rails)) {
                if ((maxRailSamples > 0 && railsSampledCount >= maxRailSamples)
                        || (deadlineMs > 0L && System.currentTimeMillis() >= deadlineMs)) {
                    budgetHit = true;
                    break outerRails;
                }
                int before = sampledRails.size();
                sampleRailUnlocked(r, existingRailsSnap, now, sampledRails, touchedUnchanged);
                if (sampledRails.size() > before) {
                    railsSampledCount++;
                }
            }
        }

        int[] depotHopBudget = maxDepotHops > 0 ? new int[]{maxDepotHops} : null;
        for (Depot d : allDepots) {
            if ((depotHopBudget != null && depotHopBudget[0] <= 0)
                    || (deadlineMs > 0L && System.currentTimeMillis() >= deadlineMs)) {
                budgetHit = true;
                break;
            }
            try {
                List<PathData> dp = (depotPathSnapshots != null && depotPathSnapshots.containsKey(d.getId()))
                        ? depotPathSnapshots.get(d.getId())
                        : safeCopy(d.getPath());
                if (dp == null || dp.isEmpty()) continue;
                long firstPid = findDepotFirstPlatformId(d, sources, routePlatformSnapshots);
                samplePathListUnlocked(dp, firstPid, platformById, knownRouteHops, existingRailsSnap,
                        now, sampledRails, touchedUnchanged, sampledHops, depotHopBudget, deadlineMs);
            } catch (Throwable ignored) {
            }
        }
        if (budgetHitOut != null && budgetHitOut.length > 0) {
            budgetHitOut[0] = budgetHit;
        }

        // 3. Brief lock: commit sampled rails, Simulator reconciliation, rail-fingerprint invalidation, and sampled hops
        boolean changed = false;
        synchronized (CACHE_LOCK) {
            Set<String> mutatedRailHexIds = new HashSet<>();
            for (String hx : touchedUnchanged) {
                CachedRail ex = cachedRails.get(hx);
                if (ex != null && now - ex.lastSeenMs > 3600_000L) {
                    cachedRails.put(hx, ex.withLastSeen(now));
                }
            }
            for (CachedRail updated : sampledRails) {
                if (commitRailLocked(updated, mutatedRailHexIds)) {
                    changed = true;
                }
            }
            if (authoritativeRailHexIds != null && authoritativePlatformIds != null) {
                if (reconcileSimulatorLocked(authoritativeRailHexIds, authoritativePlatformIds, platformById, mutatedRailHexIds)) {
                    changed = true;
                }
            }
            if (!mutatedRailHexIds.isEmpty()) {
                if (invalidateHopsReferencingRailsLocked(mutatedRailHexIds)) {
                    changed = true;
                }
            }
            for (SampledHop sh : sampledHops) {
                long rf = computeHopRailFingerprint(sh.railHexIds, cachedRails);
                if (upsertHopLocked(sh.hopKey, sh.points, sh.endpointHash, now, sh.authoritative, rf, sh.railHexIds)) {
                    changed = true;
                }
            }
            if (changed) {
                cacheDirty = true;
                CACHE_REVISION.incrementAndGet();
            }
        }

        // 4. UNLOCKED curve attachment + optional UNLOCKED A* for missing hops
        List<PendingHopRequest> missingHops = new ArrayList<>();
        attachCachedCurvesUnlocked(index, platformById, missingHops, -1L, null);
        if (!missingHops.isEmpty() && (deadlineMs == 0L || System.currentTimeMillis() < deadlineMs)) {
            List<CachedRail> railsSnap;
            Map<String, CachedRail> railMapSnap;
            Set<String> existingHopKeys;
            long curRev;
            synchronized (CACHE_LOCK) {
                railsSnap = cachedRails.isEmpty() ? Collections.emptyList() : new ArrayList<>(cachedRails.values());
                railMapSnap = cachedRails.isEmpty() ? Collections.emptyMap() : new HashMap<>(cachedRails);
                existingHopKeys = new HashSet<>(cachedHops.keySet());
                curRev = CACHE_REVISION.get();
            }
            if (!railsSnap.isEmpty()) {
                AstarBatchOutcome outcome = solveMissingHopsUnlocked(missingHops, railsSnap, railMapSnap, existingHopKeys, now);
                boolean solvedAny = commitAstarOutcomeLocked(outcome, curRev, now, -1L, null);
                if (solvedAny) {
                    attachCachedCurvesUnlocked(index, platformById, null, -1L, null);
                }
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
                        long deadline = System.currentTimeMillis() + MAX_SIM_BUILD_BUDGET_MS;
                        boolean[] budgetHit = new boolean[]{false};
                        RailwayIndex built = buildIndexFromSources(
                                Collections.singletonList(finalSnap),
                                finalSnap.routePlatforms,
                                finalSnap.depotPaths,
                                finalSnap.railHexIds,
                                finalSnap.platformIds,
                                MAX_SIM_RAILS_PER_BUILD,
                                MAX_SIM_DEPOT_HOPS_PER_BUILD,
                                deadline,
                                budgetHit
                        );
                        List<PendingDiskFlush> flushesToRun;
                        int railsCount;
                        synchronized (CACHE_LOCK) {
                            if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey)) {
                                return;
                            }
                            railsCount = cachedRails.size();
                            flushesToRun = collectDueFlushesLocked(cacheDir, wk, System.currentTimeMillis());
                        }
                        if (flushesToRun != null) {
                            for (PendingDiskFlush f : flushesToRun) {
                                executeFlushAndTrack(f);
                            }
                        }
                        simHasRemainingWork = budgetHit[0];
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
                                + "/" + railsCount + "/sim";
                        if (!sig.equals(lastDebugSignature)) {
                            lastDebugSignature = sig;
                            NavigationSession.debugLog("RailwayIndex async-sim loaded: stations=" + built.stations.size()
                                    + " routes=" + built.routes.size()
                                    + " curves=" + built.curvedHopsLoaded + "/" + built.totalHopsLoaded
                                    + " cachedRails=" + railsCount
                                    + (budgetHit[0] ? " (incremental)" : ""));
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
                long now = System.currentTimeMillis();
                // 1. Brief lock: snapshot rails + existing hop keys
                List<CachedRail> railsSnap;
                Map<String, CachedRail> railMapSnap;
                Set<String> existingHopKeys;
                long curRev;
                synchronized (CACHE_LOCK) {
                    if (WORLD_EPOCH.get() != epoch || !wk.equals(currentWorldKey) || cachedRails.isEmpty()) {
                        return;
                    }
                    railsSnap = new ArrayList<>(cachedRails.values());
                    railMapSnap = new HashMap<>(cachedRails);
                    existingHopKeys = new HashSet<>(cachedHops.keySet());
                    curRev = CACHE_REVISION.get();
                }

                // 2. UNLOCKED A*: zero CACHE_LOCK contention while running rail graph search
                AstarBatchOutcome outcome = solveMissingHopsUnlocked(requests, railsSnap, railMapSnap, existingHopKeys, now);

                // 3. Brief lock: commit solved hops & flush if due
                boolean solvedAny = commitAstarOutcomeLocked(outcome, curRev, now, epoch, wk);
                List<PendingDiskFlush> flushesToRun = null;
                if (solvedAny) {
                    synchronized (CACHE_LOCK) {
                        if (WORLD_EPOCH.get() == epoch && wk.equals(currentWorldKey)) {
                            flushesToRun = collectDueFlushesLocked(cacheDir, wk, System.currentTimeMillis());
                        }
                    }
                }
                if (flushesToRun != null) {
                    for (PendingDiskFlush f : flushesToRun) {
                        executeFlushAndTrack(f);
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

    /** Computes deterministic rail geometry fingerprint for a hop's traversed rail hex IDs (G1). */
    public static long computeHopRailFingerprint(List<String> railHexIds, Map<String, CachedRail> rails) {
        if (railHexIds == null || railHexIds.isEmpty() || rails == null || rails.isEmpty()) {
            return 0L;
        }
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < railHexIds.size(); i++) {
            String hx = railHexIds.get(i);
            CachedRail r = rails.get(hx);
            if (r == null) {
                return 0L;
            }
            h = mix(h, WorldIdentity.fnv1a64(hx));
            h = mix(h, r.geometryHash());
        }
        return h == 0L ? 1L : h;
    }

    private static long computeHopRailFingerprintFromHashes(List<String> railHexIds, Map<String, Long> railGeomHashes) {
        if (railHexIds == null || railHexIds.isEmpty() || railGeomHashes == null || railGeomHashes.isEmpty()) {
            return 0L;
        }
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < railHexIds.size(); i++) {
            String hx = railHexIds.get(i);
            Long gh = railGeomHashes.get(hx);
            if (gh == null) {
                return 0L;
            }
            h = mix(h, WorldIdentity.fnv1a64(hx));
            h = mix(h, gh.longValue());
        }
        return h == 0L ? 1L : h;
    }

    /**
     * G6: Only allow reusing a same-direction station-pair fallback curve across distinct platform IDs
     * when BOTH endpoints physically coincide (<= 4.0m XZ) with the donor curve (never parallel offset tracks).
     */
    public static boolean canReuseSameDirectionFallback(double[] startMid, double[] endMid, List<double[]> donorCurve) {
        if (startMid == null || endMid == null || donorCurve == null || donorCurve.size() < 2) {
            return false;
        }
        double[] cStart = donorCurve.get(0);
        double[] cEnd = donorCurve.get(donorCurve.size() - 1);
        double dStartSq = (startMid[0] - cStart[0]) * (startMid[0] - cStart[0])
                + (startMid[2] - cStart[2]) * (startMid[2] - cStart[2]);
        double dEndSq = (endMid[0] - cEnd[0]) * (endMid[0] - cEnd[0])
                + (endMid[2] - cEnd[2]) * (endMid[2] - cEnd[2]);
        return dStartSq <= 16.0 && dEndSq <= 16.0;
    }

    /**
     * G7 / G6 / G1: Attaches cached curves completely OUTSIDE {@code CACHE_LOCK}.
     * Only acquires {@code CACHE_LOCK} briefly to snapshot hops/rail hashes and commit any stale-hop evictions.
     */
    private static void attachCachedCurvesUnlocked(
            RailwayIndex index,
            Map<Long, Platform> platformById,
            List<PendingHopRequest> missingOut,
            long expectedEpoch,
            String expectedWorldKey
    ) {
        final Map<String, CachedHop> hopsSnap;
        final Map<String, Long> railGeomHashesSnap;
        final Map<String, Long> failedRevSnap;
        final Map<String, Long> failedRetrySnap;
        final boolean hasRails;
        final long curRev;
        synchronized (CACHE_LOCK) {
            if (expectedEpoch >= 0L && (WORLD_EPOCH.get() != expectedEpoch
                    || (expectedWorldKey != null && !expectedWorldKey.equals(currentWorldKey)))) {
                return;
            }
            hopsSnap = new HashMap<>(cachedHops);
            hasRails = !cachedRails.isEmpty();
            curRev = CACHE_REVISION.get();
            railGeomHashesSnap = new HashMap<>(cachedRails.size() * 2 + 1);
            for (Map.Entry<String, CachedRail> re : cachedRails.entrySet()) {
                if (re.getValue() != null) {
                    railGeomHashesSnap.put(re.getKey(), re.getValue().geometryHash());
                }
            }
            if (missingOut != null) {
                failedRevSnap = new HashMap<>(failedHopRevision);
                failedRetrySnap = new HashMap<>(failedHopRetryAfterMs);
            } else {
                failedRevSnap = Collections.emptyMap();
                failedRetrySnap = Collections.emptyMap();
            }
        }

        // G6: Isolate fallback curves by station pair + color + express mode + base line name
        Map<String, List<double[]>> stationColorCurve = new HashMap<>();
        Set<String> staleHopKeys = new HashSet<>();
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

                    CachedHop ch = hopsSnap.get(hopKey);
                    if (ch != null) {
                        // G1: Invalidate stale hop if either platform moved OR intermediate rails changed geometry
                        boolean endpointStale = curHash != 0L && ch.endpointHash != 0L && ch.endpointHash != curHash;
                        boolean railFpStale = false;
                        if (!endpointStale && ch.railFingerprint != 0L && !ch.railHexIds.isEmpty()) {
                            long liveRf = computeHopRailFingerprintFromHashes(ch.railHexIds, railGeomHashesSnap);
                            if (liveRf != 0L && liveRf != ch.railFingerprint) {
                                railFpStale = true;
                            }
                        }
                        if (endpointStale || railFpStale) {
                            staleHopKeys.add(hopKey);
                            hopsSnap.remove(hopKey);
                            ch = null;
                        } else {
                            curve = ch.points;
                        }
                    }

                    if (curve == null && missingOut != null && missingOut.size() < MAX_ASTAR_HOPS_PER_PASS
                            && hasRails && platA != null && platB != null
                            && queuedKeys.add(hopKey)) {
                        Long failedAt = failedRevSnap.get(hopKey);
                        long retryAfter = failedRetrySnap.getOrDefault(hopKey, 0L);
                        // G7: Respect both revision watermark AND exponential retry cooldown
                        if (staleHopKeys.contains(hopKey)
                                || ((failedAt == null || failedAt.longValue() != curRev) && nowMs >= retryAfter)) {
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

        // Second pass (G6):
        // 1) Allow exact reversed platform pair (pB->pA) ONLY (true single-track bidirectional rail).
        // 2) Allow same-direction station-pair fallback ONLY for platform-less SimplifiedRoutes OR physically coincident tracks (<=4m).
        // 3) NEVER mirror opposite-direction parallel tracks (sB>sA) across distinct platform IDs.
        for (RailwayIndex.RouteNode rn : index.routes.values()) {
            int n = rn.stationIds.size();
            String expTag = rn.express ? "E" : "L";
            String lineFam = NavText.baseLineName(NavText.lineName(rn.name, rn.express));
            for (int i = 0; i < rn.hopCurves.size(); i++) {
                if (rn.hopCurves.get(i) != null) continue;
                int j = (i + 1) % n;
                long pA = i < rn.platformIds.size() ? rn.platformIds.get(i) : 0L;
                long pB = j < rn.platformIds.size() ? rn.platformIds.get(j) : 0L;

                // 1) Exact reversed physical platform pair (single-track bidirectional)
                if (pA != 0L && pB != 0L) {
                    CachedHop revPlatHop = hopsSnap.get(pB + "->" + pA);
                    if (revPlatHop != null && revPlatHop.points != null && revPlatHop.points.size() >= 2) {
                        List<double[]> revPts = revPlatHop.points;
                        List<double[]> flipped = new ArrayList<>(revPts.size());
                        for (int k = revPts.size() - 1; k >= 0; k--) {
                            flipped.add(revPts.get(k));
                        }
                        rn.hopCurves.set(i, flipped);
                        curvedHops++;
                        continue;
                    }
                }

                // 2) Same-direction fallback ONLY if platform-less OR endpoints physically coincide (<=4m)
                long sA = rn.stationIds.get(i);
                long sB = rn.stationIds.get(j);
                int col = rn.color & 0xFFFFFF;
                List<double[]> same = stationColorCurve.get(sA + ">" + sB + "|" + col + "|" + expTag + "|" + lineFam);
                if (same != null && same.size() >= 2) {
                    boolean allow = false;
                    if (pA == 0L || pB == 0L) {
                        allow = true;
                    } else {
                        double[] startMid = platformMidPoint(platformById.get(pA));
                        double[] endMid = platformMidPoint(platformById.get(pB));
                        allow = canReuseSameDirectionFallback(startMid, endMid, same);
                    }
                    if (allow) {
                        rn.hopCurves.set(i, same);
                        curvedHops++;
                    }
                }
            }
        }

        if (!staleHopKeys.isEmpty()) {
            synchronized (CACHE_LOCK) {
                if (expectedEpoch < 0L || (WORLD_EPOCH.get() == expectedEpoch
                        && (expectedWorldKey == null || expectedWorldKey.equals(currentWorldKey)))) {
                    for (String hk : staleHopKeys) {
                        cachedHops.remove(hk);
                        failedHopRevision.remove(hk);
                        failedHopRetryAfterMs.remove(hk);
                        failedHopAttempts.remove(hk);
                    }
                    cacheDirty = true;
                    CACHE_REVISION.incrementAndGet();
                }
            }
        }

        index.totalHopsLoaded = totalHops;
        index.curvedHopsLoaded = curvedHops;
    }

    /** G7: Runs adjacency build + bounded rail graph A* completely OUTSIDE {@code CACHE_LOCK}. */
    private static AstarBatchOutcome solveMissingHopsUnlocked(
            List<PendingHopRequest> requests,
            List<CachedRail> railsSnap,
            Map<String, CachedRail> railMapSnap,
            Set<String> existingHopKeys,
            long nowMs
    ) {
        AstarBatchOutcome outcome = new AstarBatchOutcome();
        if (requests == null || requests.isEmpty() || railsSnap == null || railsSnap.isEmpty()) {
            return outcome;
        }
        Map<PosKey, List<CachedRail>> railAdj = buildAdjacency(railsSnap);
        int[] globalBudget = new int[]{MAX_TOTAL_ASTAR_EXPANSIONS};

        for (PendingHopRequest req : requests) {
            if (globalBudget[0] <= 0) {
                break;
            }
            if (existingHopKeys.contains(req.hopKey) || outcome.solved.containsKey(req.hopKey)) {
                continue;
            }
            AstarPathResult res = findRailGraphPathWithRails(req.a1, req.a2, req.b1, req.b2, railAdj, globalBudget);
            if (res != null && res.points != null && res.points.size() >= 2) {
                long rf = computeHopRailFingerprint(res.railHexIds, railMapSnap);
                outcome.solved.put(req.hopKey, new CachedHop(
                        clampPolyline(res.points, MAX_POINTS_PER_HOP),
                        req.endpointHash, nowMs, false, rf, res.railHexIds));
            } else if (globalBudget[0] > 0) {
                outcome.failedKeys.add(req.hopKey);
            }
        }
        return outcome;
    }

    private static boolean commitAstarOutcomeLocked(
            AstarBatchOutcome outcome, long curRev, long nowMs, long expectedEpoch, String expectedWorldKey
    ) {
        if (outcome == null || (outcome.solved.isEmpty() && outcome.failedKeys.isEmpty())) {
            return false;
        }
        boolean solvedAny = false;
        synchronized (CACHE_LOCK) {
            if (expectedEpoch >= 0L && (WORLD_EPOCH.get() != expectedEpoch
                    || (expectedWorldKey != null && !expectedWorldKey.equals(currentWorldKey)))) {
                return false;
            }
            for (Map.Entry<String, CachedHop> e : outcome.solved.entrySet()) {
                CachedHop existing = cachedHops.get(e.getKey());
                if (existing != null && existing.authoritative) {
                    continue;
                }
                cachedHops.put(e.getKey(), e.getValue());
                failedHopRevision.remove(e.getKey());
                failedHopRetryAfterMs.remove(e.getKey());
                failedHopAttempts.remove(e.getKey());
                solvedAny = true;
            }
            for (String hk : outcome.failedKeys) {
                if (cachedHops.containsKey(hk)) continue;
                failedHopRevision.put(hk, curRev);
                int attempts = Math.min(4, failedHopAttempts.getOrDefault(hk, 0) + 1);
                failedHopAttempts.put(hk, attempts);
                long backoffMs = 15_000L << Math.min(3, attempts - 1); // 15s, 30s, 60s, 120s
                failedHopRetryAfterMs.put(hk, nowMs + backoffMs);
            }
            if (solvedAny) {
                cacheDirty = true;
                CACHE_REVISION.incrementAndGet();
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
        AstarPathResult res = findRailGraphPathWithRails(a1, a2, b1, b2, adj, remainingGlobalBudget);
        return res != null ? res.points : null;
    }

    private static AstarPathResult findRailGraphPathWithRails(PosKey a1, PosKey a2, PosKey b1, PosKey b2,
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
        List<String> usedRailHexIds = new ArrayList<>(Math.min(chain.size(), MAX_RAIL_HEXIDS_PER_HOP));
        appendPointDedup(raw, sx, sy, sz);
        for (SearchNode step : chain) {
            if (step.rail.hexId != null && !step.rail.hexId.isEmpty() && usedRailHexIds.size() < MAX_RAIL_HEXIDS_PER_HOP) {
                usedRailHexIds.add(step.rail.hexId);
            }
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
        return new AstarPathResult(
                clampPolyline(simplifyPolyline(raw, CURVE_SIMPLIFY_EPS), MAX_POINTS_PER_HOP),
                usedRailHexIds);
    }

    /** G7: Samples rail geometry completely OUTSIDE {@code CACHE_LOCK}. */
    private static void sampleRailUnlocked(Rail rail, Map<String, CachedRail> existingSnap, long nowMs,
                                           List<CachedRail> outUpdated, List<String> outTouchedUnchanged) {
        if (rail == null) return;
        try {
            String hexId = rail.getHexId();
            if (hexId == null || hexId.isEmpty() || rail.railMath == null) {
                return;
            }
            double len = rail.railMath.getLength();
            if (!Double.isFinite(len) || len <= 0.05 || len > 50000.0) {
                return;
            }
            Position p1 = (Position) readField(rail, "position1");
            Position p2 = (Position) readField(rail, "position2");
            if (p1 == null || p2 == null) {
                return;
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

            CachedRail existing = existingSnap != null ? existingSnap.get(hexId) : null;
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
                if (nowMs - existing.lastSeenMs > 3600_000L && outTouchedUnchanged != null) {
                    outTouchedUnchanged.add(hexId);
                }
                return;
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
                return;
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
            outUpdated.add(updated);
            if (existingSnap != null) {
                existingSnap.put(hexId, updated);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean commitRailLocked(CachedRail updated, Set<String> mutatedRailHexIds) {
        if (updated == null || updated.hexId == null || updated.hexId.isEmpty()) return false;
        CachedRail existing = cachedRails.get(updated.hexId);
        if (existing != null && existing.sameGeometry(updated)) {
            if (updated.lastSeenMs - existing.lastSeenMs > 3600_000L) {
                cachedRails.put(updated.hexId, existing.withLastSeen(updated.lastSeenMs));
            }
            return false;
        }
        cachedRails.put(updated.hexId, updated);
        if (existing != null && mutatedRailHexIds != null) {
            mutatedRailHexIds.add(updated.hexId);
        }
        failedHopRevision.clear();
        failedHopRetryAfterMs.clear();
        failedHopAttempts.clear();
        return true;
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
                                                    Map<Long, Platform> platformById,
                                                    Set<String> mutatedRailHexIds) {
        boolean changed = false;
        boolean railsRemoved = false;
        Iterator<Map.Entry<String, CachedRail>> rit = cachedRails.entrySet().iterator();
        while (rit.hasNext()) {
            Map.Entry<String, CachedRail> re = rit.next();
            if (!activeRailHexIds.contains(re.getKey())) {
                if (mutatedRailHexIds != null) {
                    mutatedRailHexIds.add(re.getKey());
                }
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

    /**
     * G1: Reconciles deleted multiplayer rails whose endpoints stayed within 56m of BOTH sweep start
     * and sweep end positions across a completed sharded sweep (works for networks of any size > 256 rails).
     */
    public static int reconcileMpRailSweep(Map<String, CachedRail> railsMap,
                                           double anchorX, double anchorZ,
                                           double currentX, double currentZ,
                                           Set<String> loadedRailHexIds,
                                           Set<String> removedOut) {
        if (railsMap == null || railsMap.isEmpty() || loadedRailHexIds == null) return 0;
        final double radiusSq = 56.0 * 56.0;
        int removedCount = 0;
        Iterator<Map.Entry<String, CachedRail>> it = railsMap.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, CachedRail> e = it.next();
            if (loadedRailHexIds.contains(e.getKey())) continue;
            CachedRail r = e.getValue();
            if (r == null || r.pos1 == null || r.pos2 == null) continue;
            double a1 = (r.pos1.x - anchorX) * (r.pos1.x - anchorX) + (r.pos1.z - anchorZ) * (r.pos1.z - anchorZ);
            double a2 = (r.pos2.x - anchorX) * (r.pos2.x - anchorX) + (r.pos2.z - anchorZ) * (r.pos2.z - anchorZ);
            double c1 = (r.pos1.x - currentX) * (r.pos1.x - currentX) + (r.pos1.z - currentZ) * (r.pos1.z - currentZ);
            double c2 = (r.pos2.x - currentX) * (r.pos2.x - currentX) + (r.pos2.z - currentZ) * (r.pos2.z - currentZ);
            if (a1 <= radiusSq && a2 <= radiusSq && c1 <= radiusSq && c2 <= radiusSq) {
                if (removedOut != null) {
                    removedOut.add(e.getKey());
                }
                it.remove();
                removedCount++;
            }
        }
        return removedCount;
    }

    private static boolean reconcileNearbyMpRailsLocked(double anchorX, double anchorZ,
                                                        double currentX, double currentZ,
                                                        Set<String> loadedRailHexIds,
                                                        Set<String> mutatedRailHexIds) {
        int removed = reconcileMpRailSweep(cachedRails, anchorX, anchorZ, currentX, currentZ, loadedRailHexIds, mutatedRailHexIds);
        if (removed > 0) {
            failedHopRevision.clear();
            failedHopRetryAfterMs.clear();
            failedHopAttempts.clear();
            return true;
        }
        return false;
    }

    /**
     * G1: Invalidates EVERY cached hop (BOTH authoritative and synthesized) referencing any mutated or deleted
     * rail hex ID, plus any legacy synthesized hop lacking rail tracking.
     */
    public static int invalidateHopsForMutatedRails(Map<String, CachedHop> hopsMap, Set<String> mutatedRailHexIds) {
        if (hopsMap == null || hopsMap.isEmpty() || mutatedRailHexIds == null || mutatedRailHexIds.isEmpty()) {
            return 0;
        }
        int invalidated = 0;
        Iterator<Map.Entry<String, CachedHop>> it = hopsMap.entrySet().iterator();
        while (it.hasNext()) {
            CachedHop ch = it.next().getValue();
            if (ch == null) {
                it.remove();
                invalidated++;
                continue;
            }
            boolean hit = false;
            if (!ch.railHexIds.isEmpty()) {
                for (int i = 0; i < ch.railHexIds.size(); i++) {
                    if (mutatedRailHexIds.contains(ch.railHexIds.get(i))) {
                        hit = true;
                        break;
                    }
                }
            } else if (!ch.authoritative) {
                hit = true;
            }
            if (hit) {
                it.remove();
                invalidated++;
            }
        }
        return invalidated;
    }

    private static boolean invalidateHopsReferencingRailsLocked(Set<String> mutatedRailHexIds) {
        int removed = invalidateHopsForMutatedRails(cachedHops, mutatedRailHexIds);
        if (removed > 0) {
            failedHopRevision.clear();
            failedHopRetryAfterMs.clear();
            failedHopAttempts.clear();
            return true;
        }
        return false;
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
     * completely OUTSIDE {@code CACHE_LOCK} (G7/G17/G1).
     */
    private static void samplePathListUnlocked(List<PathData> path, long leadingFirstPlatformId,
                                               Map<Long, Platform> platformById,
                                               Set<String> knownRouteHops,
                                               Map<String, CachedRail> existingRailsSnap,
                                               long nowMs,
                                               List<CachedRail> outRails,
                                               List<String> outTouchedUnchanged,
                                               List<SampledHop> outHops,
                                               int[] hopBudget,
                                               long deadlineMs) {
        if (path == null || path.isEmpty()) {
            return;
        }
        List<Integer> stopIdxs = new ArrayList<>();
        for (int i = 0; i < path.size(); i++) {
            PathData pd = path.get(i);
            if (pd == null) continue;
            try {
                Rail r = pd.getRail();
                if (r != null) {
                    sampleRailUnlocked(r, existingRailsSnap, nowMs, outRails, outTouchedUnchanged);
                }
            } catch (Throwable ignored) {
            }
            long sid = pd.getSavedRailBaseId();
            if (sid != 0L && isValidPlatformStop(pd, sid, platformById)) {
                stopIdxs.add(i);
            }
        }
        if (stopIdxs.isEmpty()) {
            return;
        }

        // First hop of a Depot: Depot.path[0] starts right after the first platform of route 0.
        if (leadingFirstPlatformId != 0L
                && (hopBudget == null || hopBudget[0] > 0)
                && (deadlineMs <= 0L || System.currentTimeMillis() < deadlineMs)) {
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
                    if (curve != null && curve.size() >= 2) {
                        List<String> hexIds = collectPathRailHexIds(path, 0, firstStopIdx);
                        outHops.add(new SampledHop(hopKey, curve, epHash, true, hexIds));
                        if (hopBudget != null) hopBudget[0]--;
                    }
                }
            }
        }

        for (int k = 0; k + 1 < stopIdxs.size(); k++) {
            if ((hopBudget != null && hopBudget[0] <= 0)
                    || (deadlineMs > 0L && System.currentTimeMillis() >= deadlineMs)) {
                break;
            }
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
            if (curve != null && curve.size() >= 2) {
                List<String> hexIds = collectPathRailHexIds(path, a, b);
                outHops.add(new SampledHop(hopKey, curve, epHash, true, hexIds));
                if (hopBudget != null) hopBudget[0]--;
            }
        }
    }

    private static List<String> collectPathRailHexIds(List<PathData> path, int startIdx, int endIdx) {
        List<String> out = new ArrayList<>(Math.min(endIdx - startIdx + 1, MAX_RAIL_HEXIDS_PER_HOP));
        Set<String> seen = new HashSet<>();
        for (int idx = startIdx; idx <= endIdx && out.size() < MAX_RAIL_HEXIDS_PER_HOP; idx++) {
            PathData pd = path.get(idx);
            if (pd == null) continue;
            try {
                Rail r = pd.getRail();
                if (r != null) {
                    String hx = r.getHexId();
                    if (hx != null && !hx.isEmpty() && seen.add(hx)) {
                        out.add(hx);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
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

    private static boolean upsertHopLocked(String hopKey, List<double[]> curve, long epHash, long nowMs,
                                           boolean auth, long railFingerprint, List<String> railHexIds) {
        List<double[]> bounded = clampPolyline(curve, MAX_POINTS_PER_HOP);
        CachedHop prev = cachedHops.get(hopKey);
        if (prev != null && prev.authoritative == auth
                && (epHash == 0L || prev.endpointHash == epHash)
                && (railFingerprint == 0L || prev.railFingerprint == railFingerprint)
                && curvesRoughlyEqual(prev.points, bounded)) {
            if (nowMs - prev.lastSeenMs > 3600_000L) {
                cachedHops.put(hopKey, new CachedHop(prev.points, prev.endpointHash, nowMs, auth,
                        prev.railFingerprint, prev.railHexIds));
            }
            return false;
        }
        cachedHops.put(hopKey, new CachedHop(bounded, epHash, nowMs, auth, railFingerprint, railHexIds));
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
        if (!savedRailPosFieldsInit) {
            Field f1 = null;
            Field f2 = null;
            Class<?> c = p.getClass();
            while (c != null && (f1 == null || f2 == null)) {
                try {
                    if (f1 == null) {
                        f1 = c.getDeclaredField("position1");
                        f1.setAccessible(true);
                    }
                } catch (NoSuchFieldException ignored) {
                }
                try {
                    if (f2 == null) {
                        f2 = c.getDeclaredField("position2");
                        f2.setAccessible(true);
                    }
                } catch (NoSuchFieldException ignored) {
                }
                c = c.getSuperclass();
            }
            fieldSavedRailPos1 = f1;
            fieldSavedRailPos2 = f2;
            savedRailPosFieldsInit = true;
        }
        try {
            Object o1 = fieldSavedRailPos1 != null ? fieldSavedRailPos1.get(p) : readField(p, "position1");
            Object o2 = fieldSavedRailPos2 != null ? fieldSavedRailPos2.get(p) : readField(p, "position2");
            if (o1 instanceof Position && o2 instanceof Position) {
                return new PosKey[]{PosKey.of((Position) o1), PosKey.of((Position) o2)};
            }
        } catch (Throwable ignored) {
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

        final PendingDiskFlush oldPendingSnap;
        final long newEpoch;
        final Path loadNewFile;

        synchronized (CACHE_LOCK) {
            if (key.equals(currentWorldKey)) {
                return;
            }
            if (!currentWorldKey.isEmpty() && cacheDirty) {
                Path oldFile = cacheFileForDir(currentCacheDir, currentWorldKey);
                oldPendingSnap = enqueuePendingFlushLocked(
                        currentWorldKey, oldFile,
                        new ArrayList<>(cachedRails.values()),
                        new HashMap<>(cachedHops));
            } else {
                oldPendingSnap = null;
            }
            currentWorldKey = key;
            currentCacheDir = dir;
            newEpoch = WORLD_EPOCH.incrementAndGet();
            cachedRails.clear();
            cachedHops.clear();
            failedHopRevision.clear();
            failedHopRetryAfterMs.clear();
            failedHopAttempts.clear();
            mpReconcileSeenHexIds.clear();
            cacheDirty = false;
            lastDebugSignature = "";
            harvestRailCursor = 0;
            mpReconcileCursor = 0;
            mpReconcileAnchorValid = false;

            // G14: If the player re-entered a world whose prior flush was still pending/failed, restore immediately
            PendingDiskFlush reentered = pendingFlushes.remove(key);
            if (reentered != null) {
                for (CachedRail r : reentered.rails) {
                    if (r != null && r.hexId != null) {
                        cachedRails.put(r.hexId, r);
                    }
                }
                for (Map.Entry<String, CachedHop> he : reentered.hops.entrySet()) {
                    if (he.getKey() != null && he.getValue() != null) {
                        cachedHops.put(he.getKey(), he.getValue());
                    }
                }
                cacheDirty = true;
                CACHE_REVISION.incrementAndGet();
            }
            loadNewFile = cacheFileForDir(dir, key);
        }

        latestSimIndex = null;
        latestSimWorldKey = "";
        latestSimFingerprint = 0L;
        lastSimTriggerMs = 0L;
        simHasRemainingWork = false;
        latestClientIndex = null;
        latestClientWorldKey = "";
        latestClientFingerprint = 0L;
        lastClientTriggerMs = 0L;
        ACTIVE_SIM_BUILD_TOKEN.set(0L);
        ACTIVE_CLIENT_BUILD_TOKEN.set(0L);

        // G7 / G14: Offload both old-world retained flush and new-world binary cache read onto background worker
        if (oldPendingSnap != null) {
            submitFlushAsync(oldPendingSnap);
        }
        if (loadNewFile != null) {
            final Path trackCacheRoot = dir;
            final Path activeTrackFile = loadNewFile;
            TRACK_WORKER.execute(() -> {
                com.metronav.map.ServerMapSync.pruneCacheRootIfNeeded(
                        trackCacheRoot, MAX_TOTAL_TRACK_CACHE_BYTES, activeTrackFile);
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
                    // Preserve any freshly harvested or re-entry-restored entries learned while disk load ran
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

    /** Collects current dirty world snapshot (if interval elapsed) plus any due failed-flush retries (G14). */
    private static List<PendingDiskFlush> collectDueFlushesLocked(Path dir, String key, long now) {
        List<PendingDiskFlush> due = null;
        if (cacheDirty && key != null && !key.isEmpty() && dir != null && (now - lastDiskSaveMs >= DISK_SAVE_INTERVAL_MS)) {
            lastDiskSaveMs = now;
            cacheDirty = false;
            Path file = cacheFileForDir(dir, key);
            PendingDiskFlush cur = enqueuePendingFlushLocked(
                    key, file,
                    new ArrayList<>(cachedRails.values()),
                    new HashMap<>(cachedHops));
            if (cur != null) {
                due = new ArrayList<>(2);
                due.add(cur);
            }
        }
        if (!pendingFlushes.isEmpty()) {
            for (PendingDiskFlush p : pendingFlushes.values()) {
                if (p.attempts > 0 && p.attempts < MAX_DISK_FLUSH_RETRIES && now >= p.nextRetryMs) {
                    if (due == null) due = new ArrayList<>(2);
                    if (!due.contains(p)) due.add(p);
                }
            }
        }
        return due;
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
                    // V3 (G1): Persist intermediate rail fingerprint + rail hex IDs
                    out.writeLong(h.railFingerprint);
                    int rcnt = Math.min(h.railHexIds.size(), MAX_RAIL_HEXIDS_PER_HOP);
                    out.writeInt(rcnt);
                    for (int r = 0; r < rcnt; r++) {
                        out.writeUTF(h.railHexIds.get(r));
                    }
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
                if (in.readInt() != CACHE_MAGIC) {
                    return false;
                }
                int ver = in.readInt();
                if (ver != 2 && ver != CACHE_VERSION) {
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
                    long railFp = 0L;
                    List<String> railHexIds = Collections.emptyList();
                    if (ver >= 3) {
                        railFp = in.readLong();
                        int rcnt = in.readInt();
                        if (rcnt < 0 || rcnt > MAX_RAIL_HEXIDS_PER_HOP) return false;
                        if (rcnt > 0) {
                            List<String> ids = new ArrayList<>(rcnt);
                            for (int r = 0; r < rcnt; r++) {
                                String hx = in.readUTF();
                                if (!hx.isEmpty()) ids.add(hx);
                            }
                            railHexIds = ids;
                        }
                    }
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
                        outHops.put(hopKey, new CachedHop(pts, epHash, lastSeen > 0L ? lastSeen : nowMs, auth, railFp, railHexIds));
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
