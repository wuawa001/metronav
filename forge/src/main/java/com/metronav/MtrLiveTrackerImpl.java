package com.metronav;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.metronav.map.ServerMapSync;
import com.metronav.nav.LiveTrainInfo;
import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.metronav.nav.RailwayIndex;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Station;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.data.ArrivalsCacheClient;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.packet.PacketForwardClientRequest;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Package-private MTR 4.0.5 implementation backing {@link MtrLiveTracker}.
 * Isolated into its own class so {@link MtrLiveTracker} holds zero {@code org.mtr.*}
 * bytecode references and can circuit-break cleanly on incompatible MTR versions (T1).
 */
final class MtrLiveTrackerImpl {
    private MtrLiveTrackerImpl() {}

    private static volatile boolean reflectInitialized = false;
    private static volatile boolean reflectUnsupported = false;
    private static Field fieldSidingVehicles;
    private static Field fieldVehicleSpeed;
    private static Field fieldVehicleRailProgress;
    private static Field fieldVehicleDeviation;
    private static Object registryClientObj;
    private static Method methodSendPacket;

    private static synchronized void ensureReflectInit() {
        if (reflectInitialized) return;
        try {
            Class<?> sidingCls = Class.forName("org.mtr.core.data.Siding");
            Class<?> vehicleCls = Class.forName("org.mtr.core.data.Vehicle");
            Class<?> vehicleSchemaCls;
            try {
                vehicleSchemaCls = Class.forName("org.mtr.core.generated.data.VehicleSchema");
            } catch (Throwable ignored) {
                vehicleSchemaCls = vehicleCls;
            }
            fieldSidingVehicles = findField(sidingCls, "vehicles");
            fieldVehicleSpeed = findField(vehicleSchemaCls, "speed");
            fieldVehicleRailProgress = findField(vehicleSchemaCls, "railProgress");
            fieldVehicleDeviation = findField(vehicleCls, "deviation");
            try {
                Class<?> initClientClass = Class.forName("org.mtr.mod.InitClient");
                Field f = initClientClass.getDeclaredField("REGISTRY_CLIENT");
                f.setAccessible(true);
                Object reg = f.get(null);
                if (reg != null) {
                    Method send = reg.getClass().getMethod("sendPacketToServer",
                            Class.forName("org.mtr.mapping.registry.PacketHandler"));
                    registryClientObj = reg;
                    methodSendPacket = send;
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            reflectUnsupported = true;
            System.out.println("[MetroNav] Live train reflection disabled (incompatible MTR version): "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            reflectInitialized = true;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static final ExecutorService LIVE_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MetroNav-LiveWorker");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private static final long SIM_SNAPSHOT_INTERVAL_MS = 150L;
    private static final long SIM_CACHE_TTL_MS = 5000L;
    private static final long SIM_WATCHDOG_MS = 5000L;
    private static final long MP_MERGE_INTERVAL_MS = 100L;
    private static final long MP_DEPARTURES_INTERVAL_MS = 6000L;
    private static final long MP_ROUTES_RETRY_MS = 20000L;
    private static final long MP_INFLIGHT_TIMEOUT_MS = 12000L;
    private static final long MANUAL_REFRESH_COOLDOWN_MS = 2000L;
    private static final int MP_MAX_CONSECUTIVE_TIMEOUTS = 3;

    private static final Object PUBLISH_LOCK = new Object();
    private static volatile String activeWorldKey = "";
    private static final AtomicLong WORLD_EPOCH = new AtomicLong(0L);
    private static volatile long lastManualRefreshMs = 0L;

    // Singleplayer non-blocking async double-buffer state (T3/T12)
    private static volatile List<LiveTrainInfo> cachedSimTrains = Collections.emptyList();
    private static volatile long cachedSimSnapMs = 0L;
    private static volatile long lastSimTriggerMs = 0L;
    private static final AtomicLong ACTIVE_SIM_TOKEN = new AtomicLong(0L);
    private static final AtomicLong SIM_TOKEN_SEQ = new AtomicLong(0L);
    private static volatile String lastLiveLogSig = "";
    private static final Map<Long, double[]> simPrevPosHeading = new HashMap<>();
    private static long simHeadingEpoch = -1L;

    // Multiplayer throttled snapshot + background map-API timetable cache (T4-T9/S1/S2)
    private static final long SERVER_TRAINS_TTL_MS = 3500L;
    private static volatile List<LiveTrainInfo> cachedServerTrains = Collections.emptyList();
    private static volatile long cachedServerSnapMs = 0L;
    private static final Map<Long, double[]> serverPrevPosHeading = new HashMap<>();
    private static long serverHeadingEpoch = -1L;

    private static volatile List<LiveTrainInfo> cachedMpTrains = Collections.emptyList();
    private static volatile long cachedMpSnapMs = 0L;
    private static volatile long lastMpMergeTriggerMs = 0L;
    private static final AtomicBoolean mpMergeInFlight = new AtomicBoolean(false);
    private static final Map<Long, double[]> mpPrevPosHeading = new HashMap<>();
    private static long mpHeadingEpoch = -1L;

    // S3: Thread-safe immutable station -> platform IDs snapshot updated from RailwayIndex
    private static volatile Map<Long, long[]> cachedStationPlatforms = Collections.emptyMap();

    private static final class RawVehicleSample {
        final long id;
        final double x, z;
        final double rawSpeed;
        final boolean onRoute;
        final boolean closeToDepot;
        final int color;
        final long routeId;
        final String routeName;
        final String destination;
        final String thisStation;
        final String prevStation;
        final String nextStation;
        final boolean doorsOpen;
        final boolean manual;
        final double distToStop;
        final int carCount;
        final int passengers;
        final long deviationMs;

        RawVehicleSample(long id, double x, double z, double rawSpeed, boolean onRoute, boolean closeToDepot,
                         int color, long routeId, String routeName, String destination,
                         String thisStation, String prevStation, String nextStation,
                         boolean doorsOpen, boolean manual, double distToStop,
                         int carCount, int passengers, long deviationMs) {
            this.id = id;
            this.x = x;
            this.z = z;
            this.rawSpeed = rawSpeed;
            this.onRoute = onRoute;
            this.closeToDepot = closeToDepot;
            this.color = color;
            this.routeId = routeId;
            this.routeName = routeName;
            this.destination = destination;
            this.thisStation = thisStation;
            this.prevStation = prevStation;
            this.nextStation = nextStation;
            this.doorsOpen = doorsOpen;
            this.manual = manual;
            this.distToStop = distToStop;
            this.carCount = carCount;
            this.passengers = passengers;
            this.deviationMs = deviationMs;
        }
    }

    private static final class RouteSchedule {
        final long[] durations;
        final long[] dwells;

        RouteSchedule(long[] durations, long[] dwells) {
            this.durations = durations;
            this.dwells = dwells;
        }
    }

    private static final class RouteDepartureEntry {
        final long routeId;
        final long deviationMs;
        final long[] offsetsMs;

        RouteDepartureEntry(long routeId, long deviationMs, long[] offsetsMs) {
            this.routeId = routeId;
            this.deviationMs = deviationMs;
            this.offsetsMs = offsetsMs;
        }
    }

    private static final Object MP_API_LOCK = new Object();
    private static final AtomicLong MP_REQ_GEN = new AtomicLong(0L);
    private static long mpLastAppliedRoutesGen = 0L;
    private static long mpLastAppliedDepsGen = 0L;
    private static int mpDimensionIndex = -1;
    private static boolean mpSchedulesLoaded = false;
    private static long mpLastRoutesReqMs = 0L;
    private static long mpLastDepsReqMs = 0L;
    private static boolean mpRoutesInFlight = false;
    private static boolean mpDepsInFlight = false;
    private static int mpConsecutiveTimeouts = 0;
    private static boolean mpPollingDisabled = false;
    private static Map<Long, RouteSchedule> mpRouteSchedules = Collections.emptyMap();
    private static List<RouteDepartureEntry> mpDepartures = Collections.emptyList();
    private static long mpDeparturesReceivedLocalMs = 0L;

    static void updateStationPlatforms(RailwayIndex index) {
        if (index != null && index.stationPlatformIds != null && !index.stationPlatformIds.isEmpty()) {
            cachedStationPlatforms = index.stationPlatformIds;
        }
    }

    static void onWorldUnload() {
        synchronized (PUBLISH_LOCK) {
            WORLD_EPOCH.incrementAndGet();
            activeWorldKey = "";
            cachedSimTrains = Collections.emptyList();
            cachedSimSnapMs = 0L;
            cachedServerTrains = Collections.emptyList();
            cachedServerSnapMs = 0L;
            cachedMpTrains = Collections.emptyList();
            cachedMpSnapMs = 0L;
        }
        lastSimTriggerMs = 0L;
        ACTIVE_SIM_TOKEN.set(0L);
        lastMpMergeTriggerMs = 0L;
        cachedStationPlatforms = Collections.emptyMap();
        lastLiveLogSig = "";
        synchronized (MP_API_LOCK) {
            long gen = MP_REQ_GEN.incrementAndGet();
            mpLastAppliedRoutesGen = gen;
            mpLastAppliedDepsGen = gen;
            mpDimensionIndex = -1;
            mpSchedulesLoaded = false;
            mpLastRoutesReqMs = 0L;
            mpLastDepsReqMs = 0L;
            mpRoutesInFlight = false;
            mpDepsInFlight = false;
            mpConsecutiveTimeouts = 0;
            mpPollingDisabled = false;
            mpRouteSchedules = Collections.emptyMap();
            mpDepartures = Collections.emptyList();
            mpDeparturesReceivedLocalMs = 0L;
        }
    }

    /** Atomically publishes singleplayer snapshot ONLY if world epoch and key still match (T3). */
    static boolean publishSimTrainsIfCurrent(long reqEpoch, String reqWorldKey, List<LiveTrainInfo> out, long snapMs) {
        synchronized (PUBLISH_LOCK) {
            if (WORLD_EPOCH.get() != reqEpoch || reqWorldKey == null || !reqWorldKey.equals(activeWorldKey)) {
                return false;
            }
            cachedSimTrains = (out == null || out.isEmpty()) ? Collections.emptyList() : Collections.unmodifiableList(out);
            cachedSimSnapMs = snapMs;
            return true;
        }
    }

    /** Atomically publishes multiplayer snapshot ONLY if world epoch and key still match (T3). */
    static boolean publishMpTrainsIfCurrent(long reqEpoch, String reqWorldKey, List<LiveTrainInfo> out, long snapMs) {
        synchronized (PUBLISH_LOCK) {
            if (WORLD_EPOCH.get() != reqEpoch || reqWorldKey == null || !reqWorldKey.equals(activeWorldKey)) {
                return false;
            }
            cachedMpTrains = (out == null || out.isEmpty()) ? Collections.emptyList() : Collections.unmodifiableList(out);
            cachedMpSnapMs = snapMs;
            return true;
        }
    }

    static long currentWorldEpochForTest() {
        return WORLD_EPOCH.get();
    }

    static List<LiveTrainInfo> currentSimTrainsForTest() {
        return cachedSimTrains;
    }

    static void switchWorldForTest(String key) {
        synchronized (PUBLISH_LOCK) {
            WORLD_EPOCH.incrementAndGet();
            activeWorldKey = key != null ? key : "";
            cachedSimTrains = Collections.emptyList();
            cachedSimSnapMs = 0L;
            cachedServerTrains = Collections.emptyList();
            cachedServerSnapMs = 0L;
            cachedMpTrains = Collections.emptyList();
            cachedMpSnapMs = 0L;
        }
    }

    static void requestRefresh() {
        long now = System.currentTimeMillis();
        if (now - lastManualRefreshMs < MANUAL_REFRESH_COOLDOWN_MS) {
            return;
        }
        lastManualRefreshMs = now;
        lastSimTriggerMs = 0L;
        lastMpMergeTriggerMs = 0L;
        synchronized (MP_API_LOCK) {
            long gen = MP_REQ_GEN.incrementAndGet();
            mpLastAppliedRoutesGen = gen;
            mpLastAppliedDepsGen = gen;
            mpSchedulesLoaded = false;
            mpLastRoutesReqMs = 0L;
            mpLastDepsReqMs = 0L;
            mpRoutesInFlight = false;
            mpDepsInFlight = false;
            mpConsecutiveTimeouts = 0;
            mpPollingDisabled = false;
        }
    }

    static List<LiveTrainInfo> getLiveTrains(RailwayIndex index) {
        ensureReflectInit();
        if (reflectUnsupported) {
            return Collections.emptyList();
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null) {
                if (!activeWorldKey.isEmpty()) {
                    onWorldUnload();
                }
                return Collections.emptyList();
            }
            if (index != null) {
                updateStationPlatforms(index);
            }
            checkWorldChange(mc);
            final String snapWorldKey;
            final long snapEpoch;
            synchronized (PUBLISH_LOCK) {
                snapWorldKey = activeWorldKey;
                snapEpoch = WORLD_EPOCH.get();
            }
            long now = System.currentTimeMillis();

            Simulator sim = MtrTrackGeometry.findIntegratedSimulator(mc);
            if (sim != null) {
                long curTok = ACTIVE_SIM_TOKEN.get();
                if (curTok != 0L && now - lastSimTriggerMs > SIM_WATCHDOG_MS) {
                    ACTIVE_SIM_TOKEN.compareAndSet(curTok, 0L);
                }
                // T12: Adaptive interval slows slightly on huge networks (>100 trains) to keep sim tick light
                long simInterval = cachedSimTrains.size() > 100 ? 300L : SIM_SNAPSHOT_INTERVAL_MS;
                if (now - lastSimTriggerMs >= simInterval && ACTIVE_SIM_TOKEN.get() == 0L) {
                    long nextTok = SIM_TOKEN_SEQ.incrementAndGet();
                    if (ACTIVE_SIM_TOKEN.compareAndSet(0L, nextTok)) {
                        lastSimTriggerMs = now;
                        dispatchSimulatorSnapshot(sim, snapWorldKey, snapEpoch, nextTok);
                    }
                }
                if (cachedSimSnapMs > 0L && now - cachedSimSnapMs > SIM_CACHE_TTL_MS) {
                    return Collections.emptyList();
                }
                return cachedSimTrains;
            }

            // On-demand 0x05 subscription heartbeat while map is open (0 B/s when closed)
            try {
                ServerMapSync.get().heartbeatLiveTrains();
            } catch (Throwable ignored) {
            }
            if (cachedServerSnapMs > 0L && (now - cachedServerSnapMs) <= SERVER_TRAINS_TTL_MS) {
                return cachedServerTrains;
            }

            maybePollMultiplayerApi(mc, now);
            if (now - lastMpMergeTriggerMs >= MP_MERGE_INTERVAL_MS && mpMergeInFlight.compareAndSet(false, true)) {
                lastMpMergeTriggerMs = now;
                dispatchMultiplayerMerge(index, snapWorldKey, snapEpoch, now);
            }
            if (cachedMpSnapMs > 0L && now - cachedMpSnapMs > 45000L) {
                return Collections.emptyList();
            }
            return cachedMpTrains;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static void checkWorldChange(Minecraft mc) {
        String key = WorldIdentity.computeWorldKey(mc);
        synchronized (PUBLISH_LOCK) {
            if (key.equals(activeWorldKey)) {
                return;
            }
            WORLD_EPOCH.incrementAndGet();
            activeWorldKey = key;
            cachedSimTrains = Collections.emptyList();
            cachedSimSnapMs = 0L;
            cachedServerTrains = Collections.emptyList();
            cachedServerSnapMs = 0L;
            cachedMpTrains = Collections.emptyList();
            cachedMpSnapMs = 0L;
        }
        lastSimTriggerMs = 0L;
        ACTIVE_SIM_TOKEN.set(0L);
        lastMpMergeTriggerMs = 0L;
        cachedStationPlatforms = Collections.emptyMap();
        synchronized (MP_API_LOCK) {
            long gen = MP_REQ_GEN.incrementAndGet();
            mpLastAppliedRoutesGen = gen;
            mpLastAppliedDepsGen = gen;
            mpDimensionIndex = -1;
            mpSchedulesLoaded = false;
            mpLastRoutesReqMs = 0L;
            mpLastDepsReqMs = 0L;
            mpRoutesInFlight = false;
            mpDepsInFlight = false;
            mpConsecutiveTimeouts = 0;
            mpPollingDisabled = false;
            mpRouteSchedules = Collections.emptyMap();
            mpDepartures = Collections.emptyList();
            mpDeparturesReceivedLocalMs = 0L;
        }
    }

    private static String mtrDimensionName(Minecraft mc) {
        if (mc == null || mc.level == null || mc.level.dimension() == null) return "minecraft/overworld";
        ResourceLocation loc = mc.level.dimension().location();
        return loc.getNamespace() + "/" + loc.getPath();
    }

    static void onServerLiveTrainsSnapshot(List<LiveTrainInfo> rawList) {
        if (rawList == null) return;
        final long reqEpoch;
        final String reqWorldKey;
        synchronized (PUBLISH_LOCK) {
            reqEpoch = WORLD_EPOCH.get();
            reqWorldKey = activeWorldKey;
        }
        if (reqWorldKey == null || reqWorldKey.isEmpty()) {
            return;
        }
        final long snapMs = System.currentTimeMillis();
        LIVE_WORKER.execute(() -> {
            try {
                if (WORLD_EPOCH.get() != reqEpoch || !reqWorldKey.equals(activeWorldKey)) {
                    return;
                }
                if (serverHeadingEpoch != reqEpoch) {
                    serverPrevPosHeading.clear();
                    serverHeadingEpoch = reqEpoch;
                }
                List<LiveTrainInfo> out = new ArrayList<>(rawList.size());
                Set<Long> seenIds = new HashSet<>(rawList.size() * 2 + 1);
                for (int i = 0; i < rawList.size(); i++) {
                    LiveTrainInfo t = rawList.get(i);
                    if (t == null || !seenIds.add(t.id)) continue;
                    double hx = 0.0, hz = 0.0;
                    boolean velValid = true;
                    double[] prev = serverPrevPosHeading.get(t.id);
                    if (prev != null) {
                        double dx = t.x - prev[0];
                        double dz = t.z - prev[1];
                        double d = Math.hypot(dx, dz);
                        if (d > 160.0) {
                            prev[0] = t.x;
                            prev[1] = t.z;
                            prev[2] = 0.0;
                            prev[3] = 0.0;
                            velValid = false;
                        } else if (d > 0.08) {
                            hx = dx / d;
                            hz = dz / d;
                            if ((prev[2] != 0.0 || prev[3] != 0.0) && t.speedMps > 2.0
                                    && (hx * prev[2] + hz * prev[3]) < -0.5) {
                                velValid = false;
                            }
                            prev[0] = t.x;
                            prev[1] = t.z;
                            prev[2] = hx;
                            prev[3] = hz;
                        } else {
                            hx = prev[2];
                            hz = prev[3];
                        }
                    } else {
                        serverPrevPosHeading.put(t.id, new double[]{t.x, t.z, 0.0, 0.0});
                        velValid = false;
                    }
                    boolean moving = velValid
                            && t.status != LiveTrainInfo.Status.BOARDING
                            && t.status != LiveTrainInfo.Status.STOPPED
                            && t.status != LiveTrainInfo.Status.DEPOT
                            && t.speedMps >= 0.35;
                    double vx = moving ? hx * t.speedMps : 0.0;
                    double vz = moving ? hz * t.speedMps : 0.0;
                    out.add(new LiveTrainInfo(
                            t.id, t.x, t.z, vx, vz, hx, hz, snapMs,
                            t.color, t.routeId, t.routeName, t.destination,
                            t.currentStation, t.nextStation, t.speedMps, t.speedKmh,
                            t.status, t.doorsOpen, t.manual, false,
                            t.carCount, t.passengerCount, t.deviationMs, t.distToStop
                    ));
                }
                serverPrevPosHeading.keySet().retainAll(seenIds);
                synchronized (PUBLISH_LOCK) {
                    if (WORLD_EPOCH.get() == reqEpoch && reqWorldKey.equals(activeWorldKey)) {
                        cachedServerTrains = out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
                        cachedServerSnapMs = snapMs;
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }

    // -------------------------------------------------------------------------
    // Singleplayer Non-Blocking Async Simulator Snapshot (T3 / T12)
    // -------------------------------------------------------------------------

    private static void dispatchSimulatorSnapshot(Simulator sim, String reqWorldKey, long reqEpoch, long reqToken) {
        try {
            sim.run(() -> {
                List<RawVehicleSample> rawSamples = new ArrayList<>();
                long snapMs = System.currentTimeMillis();
                int sidingCount = 0;
                try {
                    if (WORLD_EPOCH.get() != reqEpoch || !reqWorldKey.equals(activeWorldKey)) {
                        return;
                    }
                    Field fVeh = fieldSidingVehicles;
                    if (sim.sidings != null && fVeh != null) {
                        sidingCount = sim.sidings.size();
                        for (Siding siding : sim.sidings) {
                            if (siding == null) continue;
                            Object vehObj;
                            try {
                                vehObj = fVeh.get(siding);
                            } catch (Throwable ignored) {
                                continue;
                            }
                            if (!(vehObj instanceof Iterable)) continue;
                            for (Object vo : (Iterable<?>) vehObj) {
                                if (!(vo instanceof Vehicle)) continue;
                                if (rawSamples.size() >= MtrLiveTracker.MAX_TOTAL_MP_TRAINS) break;
                                try {
                                    RawVehicleSample s = captureRawVehicle((Vehicle) vo);
                                    if (s != null) {
                                        rawSamples.add(s);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                            if (rawSamples.size() >= MtrLiveTracker.MAX_TOTAL_MP_TRAINS) break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                final int finalSidings = sidingCount;
                LIVE_WORKER.execute(() -> {
                    try {
                        if (WORLD_EPOCH.get() != reqEpoch || !reqWorldKey.equals(activeWorldKey)) {
                            return;
                        }
                        if (simHeadingEpoch != reqEpoch) {
                            simPrevPosHeading.clear();
                            simHeadingEpoch = reqEpoch;
                        }
                        List<LiveTrainInfo> out = buildFromRawSamples(rawSamples, snapMs, simPrevPosHeading);
                        // T3: Re-verify epoch & worldKey atomically under PUBLISH_LOCK immediately before write
                        if (!publishSimTrainsIfCurrent(reqEpoch, reqWorldKey, out, snapMs)) {
                            return;
                        }
                        String logSig = reqWorldKey + "|sim|" + (out.isEmpty() ? "0" : "ok");
                        if (!logSig.equals(lastLiveLogSig)) {
                            lastLiveLogSig = logSig;
                            NavigationSession.debugLog("LiveTrains snapshot: mode=sim count=" + out.size() + " sidings=" + finalSidings);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        ACTIVE_SIM_TOKEN.compareAndSet(reqToken, 0L);
                    }
                });
            });
        } catch (Throwable t) {
            ACTIVE_SIM_TOKEN.compareAndSet(reqToken, 0L);
        }
    }

    private static RawVehicleSample captureRawVehicle(Vehicle v) {
        if (v == null || !v.isValid()) {
            return null;
        }
        double rawSpeed = readDoubleField(v, fieldVehicleSpeed, 0.0);
        double speedMps = LiveTrainInfo.rawSpeedToMps(rawSpeed);
        boolean onRoute = v.getIsOnRoute();
        boolean closeToDepot = v.closeToDepot();
        if (!onRoute && (closeToDepot || speedMps < 0.15)) {
            return null;
        }
        Vector head = v.getHeadPosition();
        if (head == null || !Double.isFinite(head.x) || !Double.isFinite(head.z)) {
            return null;
        }

        VehicleExtraData extra = v.vehicleExtraData;
        int col = 0;
        long rid = 0L;
        String rname = "";
        String dest = "";
        String thisSt = "";
        String prevSt = "";
        String nextSt = "";
        boolean doorsOpen = false;
        boolean manual = false;
        double distToStop = Double.NaN;
        int carCount = 0;
        final int[] riders = new int[]{0};

        if (extra != null) {
            col = extra.getThisRouteColor();
            if (col == 0) col = extra.getPreviousRouteColor();
            rid = extra.getThisRouteId();
            if (rid == 0L) rid = extra.getPreviousRouteId();
            rname = extra.getThisRouteName();
            if (rname == null || rname.isEmpty()) rname = extra.getPreviousRouteName();
            dest = extra.getThisRouteDestination();
            if (dest == null || dest.isEmpty()) dest = extra.getPreviousRouteDestination();
            thisSt = extra.getThisStationName();
            prevSt = extra.getPreviousStationName();
            nextSt = extra.getNextStationName();
            doorsOpen = extra.getDoorMultiplier() > 0;
            manual = extra.getIsCurrentlyManual();
            double railProg = readDoubleField(v, fieldVehicleRailProgress, Double.NaN);
            double stopPt = extra.getStoppingPoint();
            if (Double.isFinite(railProg) && Double.isFinite(stopPt) && stopPt > railProg) {
                distToStop = stopPt - railProg;
            }
            if (extra.immutableVehicleCars != null) {
                carCount = extra.immutableVehicleCars.size();
            }
            try {
                extra.iterateRidingEntities(e -> riders[0]++);
            } catch (Throwable ignored) {
            }
        }
        long deviationMs = readLongField(v, fieldVehicleDeviation, 0L);
        return new RawVehicleSample(
                v.getId(), head.x, head.z, rawSpeed, onRoute, closeToDepot,
                col, rid, rname, dest, thisSt, prevSt, nextSt,
                doorsOpen, manual, distToStop, carCount, riders[0], deviationMs
        );
    }

    private static List<LiveTrainInfo> buildFromRawSamples(List<RawVehicleSample> samples, long snapMs,
                                                           Map<Long, double[]> headingCache) {
        List<LiveTrainInfo> out = new ArrayList<>(samples.size());
        Set<Long> seenIds = new HashSet<>(samples.size() * 2 + 1);
        for (int i = 0; i < samples.size(); i++) {
            RawVehicleSample s = samples.get(i);
            if (s == null) continue;
            // S4 / R12: Deduplicate vehicles appearing across multiple sidings or duplicate client snapshots
            if (!seenIds.add(s.id)) continue;
            double speedMps = LiveTrainInfo.rawSpeedToMps(s.rawSpeed);
            double speedKmh = LiveTrainInfo.rawSpeedToKmh(s.rawSpeed);

            double hx = 0.0;
            double hz = 0.0;
            boolean velocityValid = true;
            double[] prev = headingCache.get(s.id);
            if (prev != null) {
                double dx = s.x - prev[0];
                double dz = s.z - prev[1];
                double d = Math.hypot(dx, dz);
                if (d > 120.0) {
                    prev[0] = s.x;
                    prev[1] = s.z;
                    prev[2] = 0.0;
                    prev[3] = 0.0;
                    velocityValid = false;
                } else if (d > 0.08) {
                    hx = dx / d;
                    hz = dz / d;
                    if ((prev[2] != 0.0 || prev[3] != 0.0) && speedMps > 2.0
                            && (hx * prev[2] + hz * prev[3]) < -0.5) {
                        velocityValid = false;
                    }
                    prev[0] = s.x;
                    prev[1] = s.z;
                    prev[2] = hx;
                    prev[3] = hz;
                } else {
                    hx = prev[2];
                    hz = prev[3];
                }
            } else {
                headingCache.put(s.id, new double[]{s.x, s.z, 0.0, 0.0});
                velocityValid = false;
            }

            LiveTrainInfo.Status status = LiveTrainInfo.classifyStatus(
                    speedMps, s.doorsOpen, s.manual, s.closeToDepot, s.distToStop);
            String thisSt = LiveTrainInfo.cleanDisplayName(s.thisStation);
            String prevSt = LiveTrainInfo.cleanDisplayName(s.prevStation);
            String nextSt = LiveTrainInfo.cleanDisplayName(s.nextStation);
            String curStation = !thisSt.isEmpty() ? thisSt : prevSt;

            boolean moving = velocityValid
                    && status != LiveTrainInfo.Status.BOARDING
                    && status != LiveTrainInfo.Status.STOPPED
                    && status != LiveTrainInfo.Status.DEPOT
                    && speedMps >= 0.35;
            double vx = moving ? hx * speedMps : 0.0;
            double vz = moving ? hz * speedMps : 0.0;

            out.add(new LiveTrainInfo(
                    s.id, s.x, s.z, vx, vz, hx, hz, snapMs,
                    s.color, s.routeId, s.routeName, LiveTrainInfo.cleanDisplayName(s.destination),
                    curStation, nextSt, speedMps, speedKmh,
                    status, s.doorsOpen, s.manual, false,
                    s.carCount, s.passengers, s.deviationMs, s.distToStop
            ));
        }
        headingCache.keySet().retainAll(seenIds);
        return out;
    }

    private static double readDoubleField(Object obj, Field f, double fallback) {
        if (f == null || obj == null) return fallback;
        try {
            return f.getDouble(obj);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static long readLongField(Object obj, Field f, long fallback) {
        if (f == null || obj == null) return fallback;
        try {
            return f.getLong(obj);
        } catch (Throwable t) {
            return fallback;
        }
    }

    // -------------------------------------------------------------------------
    // Multiplayer Hybrid: Nearby Physics Vehicles + Distant Curved Schedule API
    // -------------------------------------------------------------------------

    private static void dispatchMultiplayerMerge(RailwayIndex index, String reqWorldKey, long reqEpoch, long nowMs) {
        List<RawVehicleSample> nearbyRaw = new ArrayList<>();
        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null && inst.vehicles != null && !inst.vehicles.isEmpty()) {
                List<VehicleExtension> copy = new ArrayList<>();
                try {
                    for (VehicleExtension v : inst.vehicles) {
                        if (v != null) copy.add(v);
                    }
                } catch (Throwable ignored) {
                }
                for (int i = 0; i < copy.size(); i++) {
                    try {
                        RawVehicleSample sample = captureRawVehicle(copy.get(i));
                        if (sample != null) {
                            nearbyRaw.add(sample);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        LIVE_WORKER.execute(() -> {
            try {
                if (WORLD_EPOCH.get() != reqEpoch || !reqWorldKey.equals(activeWorldKey)) {
                    return;
                }
                if (mpHeadingEpoch != reqEpoch) {
                    mpPrevPosHeading.clear();
                    mpHeadingEpoch = reqEpoch;
                }
                List<LiveTrainInfo> liveNearby = buildFromRawSamples(nearbyRaw, nowMs, mpPrevPosHeading);
                List<LiveTrainInfo> merged = mergeMultiplayerTrains(index, liveNearby, nowMs);
                // T3: Atomic epoch & worldKey re-check under PUBLISH_LOCK before publishing
                publishMpTrainsIfCurrent(reqEpoch, reqWorldKey, merged, nowMs);
            } catch (Throwable ignored) {
            } finally {
                mpMergeInFlight.set(false);
            }
        });
    }

    private static List<LiveTrainInfo> mergeMultiplayerTrains(RailwayIndex index, List<LiveTrainInfo> liveNearby, long nowMs) {
        if (index == null || index.routes == null || index.routes.isEmpty()) {
            return liveNearby.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(liveNearby);
        }

        List<RouteDepartureEntry> deps;
        Map<Long, RouteSchedule> schedules;
        long receivedMs;
        synchronized (MP_API_LOCK) {
            deps = mpDepartures;
            schedules = mpRouteSchedules;
            receivedMs = mpDeparturesReceivedLocalMs;
        }
        if (deps.isEmpty() || receivedMs <= 0L || (nowMs - receivedMs) > 45000L) {
            return liveNearby.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(liveNearby);
        }

        long ageMs = Math.max(0L, nowMs - receivedMs);
        List<LiveTrainInfo> simCandidates = new ArrayList<>(64);
        Set<Long> usedSynthIds = new HashSet<>();
        Set<String> seenOffsetKeys = new HashSet<>();

        for (int eIdx = 0; eIdx < deps.size() && simCandidates.size() < MtrLiveTracker.MAX_TOTAL_MP_TRAINS; eIdx++) {
            RouteDepartureEntry entry = deps.get(eIdx);
            RailwayIndex.RouteNode route = index.routes.get(entry.routeId);
            if (route == null || route.stationPoints.size() < 2) continue;
            RouteSchedule sched = schedules.get(entry.routeId);
            long[] durs = sched != null ? sched.durations : null;
            long[] dwells = sched != null ? sched.dwells : null;

            for (int k = 0; k < entry.offsetsMs.length && simCandidates.size() < MtrLiveTracker.MAX_TOTAL_MP_TRAINS; k++) {
                try {
                    // R12: Deduplicate identical departure offsets on the same route (within 3s slot)
                    long coarseOffset = Math.round((entry.offsetsMs[k] + entry.deviationMs) / 3000.0);
                    if (!seenOffsetKeys.add(entry.routeId + "|" + coarseOffset)) {
                        continue;
                    }
                    long timeToEndMs = LiveTrainInfo.computeEffectiveTimeToEndMs(entry.offsetsMs[k], entry.deviationMs, ageMs);
                    long schedEndBucket = (receivedMs + entry.offsetsMs[k] + 7500L) / 15000L;
                    long synthId = allocateSyntheticTrainId(entry.routeId, schedEndBucket, usedSynthIds);
                    LiveTrainInfo simTrain = LiveTrainInfo.interpolateAlongRoute(
                            synthId, index, route, durs, dwells, timeToEndMs, entry.deviationMs, nowMs
                    );
                    if (simTrain != null) {
                        simCandidates.add(simTrain);
                    }
                } catch (Throwable ignored) {
                    // T4: Per-entry isolation ensures one malformed route cannot blank all other trains
                }
            }
        }

        List<LiveTrainInfo> keptSim = MtrLiveTracker.deduplicateSimulatedTrains(liveNearby, simCandidates);
        List<LiveTrainInfo> merged = new ArrayList<>(Math.min(MtrLiveTracker.MAX_TOTAL_MP_TRAINS, liveNearby.size() + keptSim.size()));
        for (int i = 0; i < liveNearby.size() && merged.size() < MtrLiveTracker.MAX_TOTAL_MP_TRAINS; i++) {
            merged.add(liveNearby.get(i));
        }
        for (int i = 0; i < keptSim.size() && merged.size() < MtrLiveTracker.MAX_TOTAL_MP_TRAINS; i++) {
            merged.add(keptSim.get(i));
        }
        return merged.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(merged);
    }

    private static long allocateSyntheticTrainId(long routeId, long schedEndBucket, Set<Long> usedIds) {
        for (int slot = 0; slot < 16; slot++) {
            long id = MtrLiveTracker.makeSyntheticTrainId(routeId, schedEndBucket, slot);
            if (usedIds.add(id)) {
                return id;
            }
        }
        long fallback = MtrLiveTracker.makeSyntheticTrainId(routeId, schedEndBucket, usedIds.size() + 17);
        usedIds.add(fallback);
        return fallback;
    }

    private static void maybePollMultiplayerApi(Minecraft mc, long nowMs) {
        if (registryClientObj == null || methodSendPacket == null) {
            return;
        }
        String targetDim = mtrDimensionName(mc);
        String reqWorldKey = activeWorldKey;
        long reqEpoch = WORLD_EPOCH.get();
        int dimToReqRoutes = -1;
        int dimToReqDeps = -1;
        long routesGen = 0L;
        long depsGen = 0L;

        synchronized (MP_API_LOCK) {
            if (mpPollingDisabled) {
                return;
            }
            if (mpRoutesInFlight && nowMs - mpLastRoutesReqMs > MP_INFLIGHT_TIMEOUT_MS) {
                mpRoutesInFlight = false;
                recordMpTimeoutLocked();
            }
            if (mpDepsInFlight && nowMs - mpLastDepsReqMs > MP_INFLIGHT_TIMEOUT_MS) {
                mpDepsInFlight = false;
                recordMpTimeoutLocked();
            }
            if (mpPollingDisabled) {
                return;
            }

            long backoffMult = 1L << Math.min(3, mpConsecutiveTimeouts);
            long routesRetry = MP_ROUTES_RETRY_MS * backoffMult;
            long depsInterval = MP_DEPARTURES_INTERVAL_MS * backoffMult;

            if (!mpSchedulesLoaded && !mpRoutesInFlight && (nowMs - mpLastRoutesReqMs >= routesRetry || mpLastRoutesReqMs == 0L)) {
                mpRoutesInFlight = true;
                mpLastRoutesReqMs = nowMs;
                dimToReqRoutes = mpDimensionIndex >= 0 ? mpDimensionIndex : 0;
                routesGen = MP_REQ_GEN.incrementAndGet();
            }
            if (mpSchedulesLoaded && mpDimensionIndex >= 0 && !mpDepsInFlight
                    && (nowMs - mpLastDepsReqMs >= depsInterval || mpLastDepsReqMs == 0L)) {
                mpDepsInFlight = true;
                mpLastDepsReqMs = nowMs;
                dimToReqDeps = mpDimensionIndex;
                depsGen = MP_REQ_GEN.incrementAndGet();
            }
        }

        if (dimToReqRoutes >= 0) {
            final int queriedDim = dimToReqRoutes;
            final long rg = routesGen;
            sendForwardRequestOnMainThread(mc, "/mtr/api/map/stations-and-routes?dimension=" + queriedDim, true,
                    (body, path) -> LIVE_WORKER.execute(() ->
                            handleStationsAndRoutesResponse(mc, reqWorldKey, reqEpoch, rg, targetDim, queriedDim, body)));
        }
        if (dimToReqDeps >= 0) {
            final long dg = depsGen;
            sendForwardRequestOnMainThread(mc, "/mtr/api/map/departures?dimension=" + dimToReqDeps, false,
                    (body, path) -> LIVE_WORKER.execute(() ->
                            handleDeparturesResponse(reqWorldKey, reqEpoch, dg, body)));
        }
    }

    private static void recordMpTimeoutLocked() {
        mpConsecutiveTimeouts++;
        if (mpConsecutiveTimeouts >= MP_MAX_CONSECUTIVE_TIMEOUTS) {
            mpPollingDisabled = true;
        }
    }

    private static void sendForwardRequestOnMainThread(Minecraft mc, String endpoint, boolean isRoutesReq,
                                                       BiConsumer<String, String> cb) {
        if (mc == null) return;
        Runnable sendTask = () -> {
            try {
                if (mc.level == null || registryClientObj == null || methodSendPacket == null) {
                    clearSingleInFlight(isRoutesReq);
                    return;
                }
                PacketForwardClientRequest pkt = new PacketForwardClientRequest(endpoint, "", cb);
                methodSendPacket.invoke(registryClientObj, pkt);
            } catch (Throwable ignored) {
                // T9: Only clear the in-flight flag of the request that actually failed to send
                clearSingleInFlight(isRoutesReq);
            }
        };
        try {
            if (mc.isSameThread()) {
                sendTask.run();
            } else {
                mc.execute(sendTask);
            }
        } catch (Throwable ignored) {
            clearSingleInFlight(isRoutesReq);
        }
    }

    private static void clearSingleInFlight(boolean isRoutesReq) {
        synchronized (MP_API_LOCK) {
            if (isRoutesReq) {
                mpRoutesInFlight = false;
            } else {
                mpDepsInFlight = false;
            }
        }
    }

    private static void handleStationsAndRoutesResponse(
            Minecraft mc, String reqWorldKey, long reqEpoch, long reqGen,
            String targetDim, int queriedDim, String body
    ) {
        int requeryDim = -1;
        long requeryGen = 0L;
        try {
            if (WORLD_EPOCH.get() != reqEpoch || !reqWorldKey.equals(activeWorldKey)
                    || body == null || body.isEmpty() || body.length() > MtrLiveTracker.MAX_API_BODY_CHARS) {
                return;
            }
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonObject data = root.has("data") && root.get("data").isJsonObject()
                    ? root.getAsJsonObject("data") : root;

            int resolvedDim = -1;
            if (data.has("dimensions") && data.get("dimensions").isJsonArray()) {
                JsonArray dims = data.getAsJsonArray("dimensions");
                for (int i = 0; i < dims.size() && i < 64; i++) {
                    String d = dims.get(i).getAsString();
                    if (targetDim.equalsIgnoreCase(d)) {
                        resolvedDim = i;
                        break;
                    }
                }
            }
            if (resolvedDim < 0) {
                synchronized (MP_API_LOCK) {
                    mpConsecutiveTimeouts = 0;
                    mpSchedulesLoaded = false;
                    mpDimensionIndex = -1;
                }
                return;
            }

            if (resolvedDim != queriedDim) {
                synchronized (MP_API_LOCK) {
                    if (WORLD_EPOCH.get() == reqEpoch && reqWorldKey.equals(activeWorldKey)
                            && reqGen >= mpLastAppliedRoutesGen) {
                        mpConsecutiveTimeouts = 0;
                        mpDimensionIndex = resolvedDim;
                        mpRoutesInFlight = true;
                        mpLastRoutesReqMs = System.currentTimeMillis();
                        requeryDim = resolvedDim;
                        requeryGen = MP_REQ_GEN.incrementAndGet();
                    }
                }
            } else {
                // T7: Do not permanently mark loaded if JSON is malformed / missing routes array
                if (!data.has("routes") || !data.get("routes").isJsonArray()) {
                    synchronized (MP_API_LOCK) {
                        mpConsecutiveTimeouts = 0;
                        mpDimensionIndex = resolvedDim;
                        mpSchedulesLoaded = false;
                    }
                    return;
                }
                Map<Long, RouteSchedule> parsed = new HashMap<>();
                JsonArray routesArr = data.getAsJsonArray("routes");
                int routeLimit = Math.min(routesArr.size(), MtrLiveTracker.MAX_API_ROUTES);
                for (int rIdx = 0; rIdx < routeLimit; rIdx++) {
                    try {
                        JsonElement el = routesArr.get(rIdx);
                        if (!el.isJsonObject()) continue;
                        JsonObject ro = el.getAsJsonObject();
                        if (!ro.has("id")) continue;
                        long rid = parseUnsignedHex(ro.get("id").getAsString());
                        if (rid == 0L) continue;
                        long[] durs = ro.has("durations") && ro.get("durations").isJsonArray()
                                ? readLongArray(ro.getAsJsonArray("durations"), MtrLiveTracker.MAX_API_STATIONS_PER_ROUTE) : null;
                        long[] dwells = null;
                        if (ro.has("stations") && ro.get("stations").isJsonArray()) {
                            JsonArray stArr = ro.getAsJsonArray("stations");
                            int stLim = Math.min(stArr.size(), MtrLiveTracker.MAX_API_STATIONS_PER_ROUTE);
                            dwells = new long[stLim];
                            for (int i = 0; i < stLim; i++) {
                                try {
                                    JsonElement se = stArr.get(i);
                                    if (se.isJsonObject() && se.getAsJsonObject().has("dwellTime")) {
                                        dwells[i] = se.getAsJsonObject().get("dwellTime").getAsLong();
                                    } else {
                                        dwells[i] = 5000L;
                                    }
                                } catch (Throwable ignored) {
                                    dwells[i] = 5000L;
                                }
                            }
                        }
                        parsed.put(rid, new RouteSchedule(durs, dwells));
                    } catch (Throwable ignored) {
                        // T8: Per-item isolation so one malformed route never aborts the whole payload
                    }
                }
                synchronized (MP_API_LOCK) {
                    if (WORLD_EPOCH.get() == reqEpoch && reqWorldKey.equals(activeWorldKey)
                            && reqGen >= mpLastAppliedRoutesGen) {
                        mpConsecutiveTimeouts = 0;
                        mpLastAppliedRoutesGen = reqGen;
                        mpDimensionIndex = resolvedDim;
                        mpRouteSchedules = parsed;
                        mpSchedulesLoaded = true;
                        mpLastDepsReqMs = 0L;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (requeryDim < 0) {
                synchronized (MP_API_LOCK) {
                    mpRoutesInFlight = false;
                }
            }
        }
        if (requeryDim >= 0) {
            final int rd = requeryDim;
            final long rg = requeryGen;
            sendForwardRequestOnMainThread(mc, "/mtr/api/map/stations-and-routes?dimension=" + rd, true,
                    (b2, p2) -> LIVE_WORKER.execute(() ->
                            handleStationsAndRoutesResponse(mc, reqWorldKey, reqEpoch, rg, targetDim, rd, b2)));
        }
    }

    private static void handleDeparturesResponse(String reqWorldKey, long reqEpoch, long reqGen, String body) {
        try {
            if (WORLD_EPOCH.get() != reqEpoch || !reqWorldKey.equals(activeWorldKey)
                    || body == null || body.isEmpty() || body.length() > MtrLiveTracker.MAX_API_BODY_CHARS) {
                return;
            }
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonObject data = root.has("data") && root.get("data").isJsonObject()
                    ? root.getAsJsonObject("data") : root;
            if (!data.has("departures") || !data.get("departures").isJsonArray()) {
                return;
            }
            long nowLocal = System.currentTimeMillis();
            List<RouteDepartureEntry> parsed = new ArrayList<>();
            JsonArray depRoutes = data.getAsJsonArray("departures");
            int routeLimit = Math.min(depRoutes.size(), MtrLiveTracker.MAX_API_ROUTES);
            for (int rIdx = 0; rIdx < routeLimit; rIdx++) {
                try {
                    JsonElement re = depRoutes.get(rIdx);
                    if (!re.isJsonObject()) continue;
                    JsonObject ro = re.getAsJsonObject();
                    if (!ro.has("id") || !ro.has("departures") || !ro.get("departures").isJsonArray()) continue;
                    long rid = parseUnsignedHex(ro.get("id").getAsString());
                    if (rid == 0L) continue;
                    JsonArray byDevArr = ro.getAsJsonArray("departures");
                    int devLimit = Math.min(byDevArr.size(), MtrLiveTracker.MAX_API_DEVIATION_GROUPS);
                    for (int dIdx = 0; dIdx < devLimit; dIdx++) {
                        try {
                            JsonElement de = byDevArr.get(dIdx);
                            if (!de.isJsonObject()) continue;
                            JsonObject devObj = de.getAsJsonObject();
                            long dev = devObj.has("deviation") ? devObj.get("deviation").getAsLong() : 0L;
                            if (!devObj.has("departures") || !devObj.get("departures").isJsonArray()) continue;
                            long[] offsets = readLongArray(devObj.getAsJsonArray("departures"), MtrLiveTracker.MAX_API_OFFSETS_PER_GROUP);
                            if (offsets != null && offsets.length > 0) {
                                parsed.add(new RouteDepartureEntry(rid, dev, offsets));
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                    // T8: Per-item isolation
                }
            }
            synchronized (MP_API_LOCK) {
                if (WORLD_EPOCH.get() == reqEpoch && reqWorldKey.equals(activeWorldKey)
                        && reqGen >= mpLastAppliedDepsGen) {
                    mpConsecutiveTimeouts = 0;
                    mpLastAppliedDepsGen = reqGen;
                    mpDepartures = parsed;
                    mpDeparturesReceivedLocalMs = nowLocal;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            synchronized (MP_API_LOCK) {
                mpDepsInFlight = false;
            }
        }
    }

    private static long parseUnsignedHex(String hex) {
        if (hex == null || hex.isEmpty()) return 0L;
        try {
            return Long.parseUnsignedLong(hex.trim(), 16);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static long[] readLongArray(JsonArray arr, int maxLen) {
        if (arr == null || arr.isEmpty()) return null;
        int n = Math.min(arr.size(), maxLen);
        long[] out = new long[n];
        for (int i = 0; i < n; i++) {
            try {
                out[i] = arr.get(i).getAsLong();
            } catch (Throwable t) {
                out[i] = 0L;
            }
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Station Next-Arrival Queries (S3: zero render-thread Simulator map reads)
    // -------------------------------------------------------------------------

    static List<MtrLiveTracker.NextArrival> queryStationArrivals(RailwayIndex index, long stationId,
                                                                 long preferRouteId, String preferLineName, int maxCount) {
        ensureReflectInit();
        if (reflectUnsupported || stationId == 0L || maxCount <= 0) {
            return Collections.emptyList();
        }
        try {
            LongArrayList pids = resolveStationPlatformIds(index, stationId);
            ObjectArrayList<ArrivalResponse> raw = (pids != null && !pids.isEmpty())
                    ? ArrivalsCacheClient.INSTANCE.requestArrivals(pids)
                    : null;
            if (raw == null || raw.isEmpty()) {
                return index == null ? Collections.emptyList()
                        : MtrLiveTracker.estimateArrivalsFromLiveTrains(
                                index, stationId, getLiveTrains(index), preferRouteId, preferLineName, maxCount);
            }
            long nowServerMs = System.currentTimeMillis() + ArrivalsCacheClient.INSTANCE.getMillisOffset();
            String normPrefer = (preferLineName != null && !preferLineName.isEmpty())
                    ? NavText.lineName(preferLineName) : "";

            List<MtrLiveTracker.NextArrival> matched = new ArrayList<>();
            List<MtrLiveTracker.NextArrival> fallback = new ArrayList<>();
            for (ArrivalResponse ar : raw) {
                if (ar == null) continue;
                long arrMs = ar.getArrival();
                long depMs = ar.getDeparture();
                if (depMs > 0L && depMs < nowServerMs - 2000L) {
                    continue;
                }
                long etaSec = MtrLiveTracker.computeEtaSeconds(arrMs, nowServerMs);
                if (etaSec > 3600L) {
                    continue;
                }
                boolean arrivingNow = arrMs <= nowServerMs + 3000L;
                String rName = ar.getRouteName() != null ? ar.getRouteName() : "";
                String dest = ar.getDestination() != null ? ar.getDestination() : "";
                String plat = ar.getPlatformName() != null ? ar.getPlatformName() : "";
                MtrLiveTracker.NextArrival item = new MtrLiveTracker.NextArrival(
                        ar.getRouteId(), rName, dest, plat, ar.getRouteColor(),
                        etaSec, arrivingNow, ar.getRealtime()
                );
                boolean isMatch = (preferRouteId != 0L && ar.getRouteId() == preferRouteId)
                        || (!normPrefer.isEmpty() && NavText.lineName(rName).equals(normPrefer));
                if (isMatch) {
                    matched.add(item);
                } else {
                    fallback.add(item);
                }
            }

            Comparator<MtrLiveTracker.NextArrival> bySoonest = Comparator.comparingLong(a -> a.etaSeconds);
            matched.sort(bySoonest);
            fallback.sort(bySoonest);

            List<MtrLiveTracker.NextArrival> source = !matched.isEmpty() ? matched : fallback;
            List<MtrLiveTracker.NextArrival> out = new ArrayList<>(Math.min(maxCount, source.size()));
            if (preferRouteId == 0L && normPrefer.isEmpty() && maxCount > 1 && source.size() > 1) {
                Set<String> seenLineDest = new HashSet<>();
                List<MtrLiveTracker.NextArrival> overflow = new ArrayList<>();
                for (int i = 0; i < source.size(); i++) {
                    MtrLiveTracker.NextArrival na = source.get(i);
                    String sig = NavText.lineName(na.routeName) + "|" + na.destination;
                    if (seenLineDest.add(sig)) {
                        out.add(na);
                        if (out.size() >= maxCount) break;
                    } else {
                        overflow.add(na);
                    }
                }
                for (int i = 0; i < overflow.size() && out.size() < maxCount; i++) {
                    out.add(overflow.get(i));
                }
                out.sort(bySoonest);
            } else {
                for (int i = 0; i < source.size() && out.size() < maxCount; i++) {
                    out.add(source.get(i));
                }
            }
            if (out.size() < maxCount && index != null) {
                List<MtrLiveTracker.NextArrival> est = MtrLiveTracker.estimateArrivalsFromLiveTrains(
                        index, stationId, getLiveTrains(index), preferRouteId, preferLineName, maxCount);
                if (!est.isEmpty()) {
                    Set<String> have = new HashSet<>();
                    for (MtrLiveTracker.NextArrival na : out) {
                        have.add(NavText.lineName(na.routeName) + "|" + na.destination);
                    }
                    for (MtrLiveTracker.NextArrival na : est) {
                        if (out.size() >= maxCount) break;
                        String sig = NavText.lineName(na.routeName) + "|" + na.destination;
                        if (have.add(sig)) {
                            out.add(na);
                        }
                    }
                    out.sort(bySoonest);
                }
            }
            return out;
        } catch (Throwable ignored) {
            return index == null ? Collections.emptyList()
                    : MtrLiveTracker.estimateArrivalsFromLiveTrains(
                            index, stationId, getLiveTrains(index), preferRouteId, preferLineName, maxCount);
        }
    }

    private static LongArrayList resolveStationPlatformIds(RailwayIndex index, long stationId) {
        long[] snap = null;
        if (index != null && index.stationPlatformIds != null) {
            snap = index.stationPlatformIds.get(stationId);
        }
        if (snap == null) {
            Map<Long, long[]> cached = cachedStationPlatforms;
            if (cached != null) {
                snap = cached.get(stationId);
            }
        }
        if (snap != null && snap.length > 0) {
            LongArrayList pids = new LongArrayList(Math.min(32, snap.length));
            for (int i = 0; i < snap.length && i < 32; i++) {
                if (snap[i] != 0L) pids.add(snap[i]);
            }
            if (!pids.isEmpty()) return pids;
        }
        Station st = findClientStation(stationId);
        if (st == null || st.savedRails == null || st.savedRails.isEmpty()) {
            return null;
        }
        LongArrayList pids = new LongArrayList();
        for (Platform p : st.savedRails) {
            if (p != null) {
                pids.add(p.getId());
                if (pids.size() >= 32) break;
            }
        }
        return pids;
    }

    private static Station findClientStation(long stationId) {
        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            if (inst != null && inst.stations != null) {
                for (Station st : inst.stations) {
                    if (st != null && st.getId() == stationId && st.savedRails != null && !st.savedRails.isEmpty()) {
                        return st;
                    }
                }
            }
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            if (dash != null && dash.stations != null) {
                for (Station st : dash.stations) {
                    if (st != null && st.getId() == stationId && st.savedRails != null && !st.savedRails.isEmpty()) {
                        return st;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
