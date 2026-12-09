package com.metronav;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import org.mtr.core.generated.data.VehicleSchema;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lazy-loaded MTR 4.0.5 full-world live train telemetry & arrivals tracker.
 * Only ever referenced after {@link MtrBridge#available()} returns true, so MetroNav
 * continues working with zero ClassNotFoundException when MTR is not installed.
 *
 * <p>Performance architecture:
 * <ul>
 *   <li>All reflection Field/Method handles are resolved ONCE in a static initializer (zero per-frame reflection).</li>
 *   <li>Singleplayer: non-blocking async double-buffered Simulator snapshots (150ms interval, zero render-thread wait)
 *       covering 100% of active trains across the entire dimension with velocity extrapolation at 60-144 FPS.</li>
 *   <li>Multiplayer: throttled 100ms nearby {@code VehicleExtension} read merged with background
 *       {@code PacketForwardClientRequest} queries to MTR's built-in {@code /mtr/api/map/departures}
 *       (polled every 6s ONLY while the map is open with live trains enabled) interpolated along real curved tracks.</li>
 * </ul>
 */
public final class MtrLiveTracker {
    private MtrLiveTracker() {}

    // Pre-cached reflection handles (resolved once; zero per-frame reflection cost)
    private static final Field FIELD_SIDING_VEHICLES;
    private static final Field FIELD_VEHICLE_SPEED;
    private static final Field FIELD_VEHICLE_RAIL_PROGRESS;
    private static final Field FIELD_VEHICLE_DEVIATION;
    private static final Object REGISTRY_CLIENT_OBJ;
    private static final Method METHOD_SEND_PACKET;

    static {
        FIELD_SIDING_VEHICLES = findField(Siding.class, "vehicles");
        FIELD_VEHICLE_SPEED = findField(VehicleSchema.class, "speed");
        FIELD_VEHICLE_RAIL_PROGRESS = findField(VehicleSchema.class, "railProgress");
        FIELD_VEHICLE_DEVIATION = findField(Vehicle.class, "deviation");
        Object reg = null;
        Method send = null;
        try {
            Class<?> initClientClass = Class.forName("org.mtr.mod.InitClient");
            Field f = initClientClass.getDeclaredField("REGISTRY_CLIENT");
            f.setAccessible(true);
            reg = f.get(null);
            if (reg != null) {
                send = reg.getClass().getMethod("sendPacketToServer",
                        Class.forName("org.mtr.mapping.registry.PacketHandler"));
            }
        } catch (Throwable ignored) {
        }
        REGISTRY_CLIENT_OBJ = reg;
        METHOD_SEND_PACKET = send;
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

    private static final long SIM_SNAPSHOT_INTERVAL_MS = 150L;
    private static final long MP_MERGE_INTERVAL_MS = 100L;
    private static final long MP_DEPARTURES_INTERVAL_MS = 6000L;
    private static final long MP_ROUTES_RETRY_MS = 20000L;
    private static final long MP_INFLIGHT_TIMEOUT_MS = 12000L;
    private static final double MP_DEDUP_DIST_SQ = 75.0 * 75.0;

    // World scope reset key
    private static volatile String activeWorldKey = "";

    // Singleplayer non-blocking async double-buffer state
    private static volatile List<LiveTrainInfo> cachedSimTrains = Collections.emptyList();
    private static volatile long lastSimTriggerMs = 0L;
    private static final AtomicBoolean simInFlight = new AtomicBoolean(false);
    private static volatile String lastLiveLogSig = "";
    // Accessed strictly inside Simulator thread (single-threaded actor)
    private static final Map<Long, double[]> simPrevPosHeading = new HashMap<>();

    // Multiplayer throttled snapshot + background map-API timetable cache
    private static volatile List<LiveTrainInfo> cachedMpTrains = Collections.emptyList();
    private static long lastMpMergeMs = 0L;
    private static final Map<Long, double[]> mpPrevPosHeading = new HashMap<>();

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
    private static int mpDimensionIndex = -1;
    private static boolean mpSchedulesLoaded = false;
    private static long mpLastRoutesReqMs = 0L;
    private static long mpLastDepsReqMs = 0L;
    private static boolean mpRoutesInFlight = false;
    private static boolean mpDepsInFlight = false;
    private static Map<Long, RouteSchedule> mpRouteSchedules = Collections.emptyMap();
    private static List<RouteDepartureEntry> mpDepartures = Collections.emptyList();
    private static long mpDeparturesReceivedLocalMs = 0L;

    public static final class NextArrival {
        public final long routeId;
        public final String routeName;
        public final String destination;
        public final String platformName;
        public final int routeColor;
        public final long etaSeconds;
        public final boolean arrivingNow;
        public final boolean realtime;

        public NextArrival(long routeId, String routeName, String destination, String platformName,
                           int routeColor, long etaSeconds, boolean arrivingNow, boolean realtime) {
            this.routeId = routeId;
            this.routeName = routeName == null ? "" : routeName;
            this.destination = destination == null ? "" : destination;
            this.platformName = platformName == null ? "" : platformName;
            this.routeColor = routeColor;
            this.etaSeconds = etaSeconds;
            this.arrivingNow = arrivingNow;
            this.realtime = realtime;
        }
    }

    /** Pure ETA calculation helper (seconds until arrival relative to synchronized server clock). */
    public static long computeEtaSeconds(long arrivalMs, long nowServerMs) {
        long diffMs = arrivalMs - nowServerMs;
        if (diffMs <= 0L) {
            return 0L;
        }
        return Math.round(diffMs / 1000.0);
    }

    /** Formats a live train countdown cleanly for HUD / station hover cards. */
    public static String formatCountdown(long etaSeconds, boolean arrivingNow) {
        if (arrivingNow || etaSeconds <= 3L) {
            return I18n.tr("metronav.live.arriving_now");
        }
        if (etaSeconds < 60L) {
            return I18n.tr("metronav.live.eta_sec", etaSeconds);
        }
        long m = etaSeconds / 60L;
        long s = etaSeconds % 60L;
        if (s == 0L || m >= 10L) {
            return I18n.tr("metronav.live.eta_min", m);
        }
        return I18n.tr("metronav.live.eta_min_sec", m, s);
    }

    /** Triggers an immediate refresh of live train schedules on manual refresh button click. */
    public static void requestRefresh() {
        lastSimTriggerMs = 0L;
        lastMpMergeMs = 0L;
        synchronized (MP_API_LOCK) {
            mpSchedulesLoaded = false;
            mpLastRoutesReqMs = 0L;
            mpLastDepsReqMs = 0L;
            mpRoutesInFlight = false;
            mpDepsInFlight = false;
        }
    }

    /** Compatibility 0-arg entry point. */
    public static List<LiveTrainInfo> getLiveTrains() {
        return getLiveTrains(null);
    }

    /**
     * Returns full-world active trains with zero render-thread blocking:
     * - Singleplayer: reads ALL vehicles across the entire dimension directly from integrated MTR Simulator
     *   via non-blocking 150ms async double-buffered snapshots.
     * - Multiplayer: merges nearby client {@code VehicleExtension} physics trains with distant trains
     *   interpolated along curved tracks from MTR's built-in {@code /mtr/api/map/departures}.
     */
    public static List<LiveTrainInfo> getLiveTrains(RailwayIndex index) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null) {
                return Collections.emptyList();
            }
            checkWorldChange(mc);
            long now = System.currentTimeMillis();

            Simulator sim = MtrTrackGeometry.findIntegratedSimulator(mc);
            if (sim != null) {
                if (simInFlight.get() && now - lastSimTriggerMs > 5000L) {
                    simInFlight.set(false);
                }
                if (now - lastSimTriggerMs >= SIM_SNAPSHOT_INTERVAL_MS && simInFlight.compareAndSet(false, true)) {
                    lastSimTriggerMs = now;
                    dispatchSimulatorSnapshot(sim);
                }
                return cachedSimTrains;
            }

            // Multiplayer path: throttle merge every 100ms, poll server map API only while MapScreen asks
            maybePollMultiplayerApi(mc, now);
            if (now - lastMpMergeMs >= MP_MERGE_INTERVAL_MS) {
                lastMpMergeMs = now;
                cachedMpTrains = buildMultiplayerTrainList(index, now);
            }
            return cachedMpTrains;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static void checkWorldChange(Minecraft mc) {
        String key = worldKey(mc);
        if (key.equals(activeWorldKey)) {
            return;
        }
        activeWorldKey = key;
        cachedSimTrains = Collections.emptyList();
        cachedMpTrains = Collections.emptyList();
        lastSimTriggerMs = 0L;
        lastMpMergeMs = 0L;
        mpPrevPosHeading.clear();
        synchronized (MP_API_LOCK) {
            mpDimensionIndex = -1;
            mpSchedulesLoaded = false;
            mpLastRoutesReqMs = 0L;
            mpLastDepsReqMs = 0L;
            mpRoutesInFlight = false;
            mpDepsInFlight = false;
            mpRouteSchedules = Collections.emptyMap();
            mpDepartures = Collections.emptyList();
            mpDeparturesReceivedLocalMs = 0L;
        }
    }

    private static String worldKey(Minecraft mc) {
        if (mc == null || mc.level == null) return "";
        String dim = mc.level.dimension() != null ? mc.level.dimension().location().toString() : "";
        String srv = (mc.getCurrentServer() != null && mc.getCurrentServer().ip != null)
                ? "mp_" + mc.getCurrentServer().ip
                : (mc.getSingleplayerServer() != null && mc.getSingleplayerServer().getWorldData() != null
                ? "sp_" + mc.getSingleplayerServer().getWorldData().getLevelName() : "local");
        return srv + "|" + dim;
    }

    private static String mtrDimensionName(Minecraft mc) {
        if (mc == null || mc.level == null || mc.level.dimension() == null) return "minecraft/overworld";
        ResourceLocation loc = mc.level.dimension().location();
        return loc.getNamespace() + "/" + loc.getPath();
    }

    // -------------------------------------------------------------------------
    // Singleplayer Non-Blocking Async Simulator Snapshot
    // -------------------------------------------------------------------------

    private static void dispatchSimulatorSnapshot(Simulator sim) {
        try {
            sim.run(() -> {
                try {
                    long snapMs = System.currentTimeMillis();
                    List<LiveTrainInfo> out = new ArrayList<>();
                    Set<Long> seenIds = new HashSet<>();
                    if (sim.sidings != null && FIELD_SIDING_VEHICLES != null) {
                        for (Siding siding : sim.sidings) {
                            if (siding == null) continue;
                            Object vehObj;
                            try {
                                vehObj = FIELD_SIDING_VEHICLES.get(siding);
                            } catch (Throwable ignored) {
                                continue;
                            }
                            if (!(vehObj instanceof Iterable)) continue;
                            for (Object vo : (Iterable<?>) vehObj) {
                                if (!(vo instanceof Vehicle)) continue;
                                try {
                                    Vehicle v = (Vehicle) vo;
                                    LiveTrainInfo info = extractVehicleInfo(v, snapMs, simPrevPosHeading);
                                    if (info != null) {
                                        out.add(info);
                                        seenIds.add(info.id);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                    // Prune despawned train IDs from heading tracker to keep map tiny
                    simPrevPosHeading.keySet().retainAll(seenIds);
                    cachedSimTrains = out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
                    String logSig = activeWorldKey + "|sim|" + (out.isEmpty() ? "0" : "ok");
                    if (!logSig.equals(lastLiveLogSig)) {
                        lastLiveLogSig = logSig;
                        NavigationSession.debugLog("LiveTrains snapshot: mode=sim count=" + out.size() + " sidings=" + (sim.sidings != null ? sim.sidings.size() : 0));
                    }
                } catch (Throwable ignored) {
                } finally {
                    simInFlight.set(false);
                }
            });
        } catch (Throwable t) {
            simInFlight.set(false);
        }
    }

    private static LiveTrainInfo extractVehicleInfo(Vehicle v, long snapMs, Map<Long, double[]> headingCache) {
        if (v == null || !v.isValid()) {
            return null;
        }
        double rawSpeed = readDoubleField(v, FIELD_VEHICLE_SPEED, 0.0);
        double speedMps = LiveTrainInfo.rawSpeedToMps(rawSpeed);
        double speedKmh = LiveTrainInfo.rawSpeedToKmh(rawSpeed);
        boolean onRoute = v.getIsOnRoute();
        boolean closeToDepot = v.closeToDepot();

        // Skip idle trains parked inside sidings/depots
        if (!onRoute && (closeToDepot || speedMps < 0.15)) {
            return null;
        }

        Vector head = v.getHeadPosition();
        if (head == null || !Double.isFinite(head.x) || !Double.isFinite(head.z)) {
            return null;
        }

        long id = v.getId();
        double hx = 0.0;
        double hz = 0.0;
        double[] prev = headingCache.get(id);
        if (prev != null) {
            double dx = head.x - prev[0];
            double dz = head.z - prev[1];
            double d = Math.hypot(dx, dz);
            if (d > 0.08) {
                hx = dx / d;
                hz = dz / d;
                prev[0] = head.x;
                prev[1] = head.z;
                prev[2] = hx;
                prev[3] = hz;
            } else {
                hx = prev[2];
                hz = prev[3];
            }
        } else {
            headingCache.put(id, new double[]{head.x, head.z, 0.0, 0.0});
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
            thisSt = LiveTrainInfo.cleanDisplayName(extra.getThisStationName());
            prevSt = LiveTrainInfo.cleanDisplayName(extra.getPreviousStationName());
            nextSt = LiveTrainInfo.cleanDisplayName(extra.getNextStationName());
            doorsOpen = extra.getDoorMultiplier() > 0;
            manual = extra.getIsCurrentlyManual();
            double railProg = readDoubleField(v, FIELD_VEHICLE_RAIL_PROGRESS, Double.NaN);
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

        long deviationMs = readLongField(v, FIELD_VEHICLE_DEVIATION, 0L);
        LiveTrainInfo.Status status = LiveTrainInfo.classifyStatus(speedMps, doorsOpen, manual, closeToDepot, distToStop);

        // In MTR 4 VehicleExtraData, stopIndex stays on the departed station until the train enters the next platform:
        // thisStationName = current / just-departed stop, nextStationName = upcoming stop (previousStationName is 1 stop earlier).
        String curStation = !thisSt.isEmpty() ? thisSt : prevSt;
        String nxtStation = nextSt;

        double vx = (status == LiveTrainInfo.Status.BOARDING || speedMps < 0.2) ? 0.0 : hx * speedMps;
        double vz = (status == LiveTrainInfo.Status.BOARDING || speedMps < 0.2) ? 0.0 : hz * speedMps;

        return new LiveTrainInfo(
                id, head.x, head.z, vx, vz, hx, hz, snapMs,
                col, rid, rname, LiveTrainInfo.cleanDisplayName(dest),
                curStation, nxtStation, speedMps, speedKmh,
                status, doorsOpen, manual, false,
                carCount, riders[0], deviationMs
        );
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

    private static List<LiveTrainInfo> buildMultiplayerTrainList(RailwayIndex index, long nowMs) {
        List<LiveTrainInfo> liveNearby = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();
        MinecraftClientData inst = MinecraftClientData.getInstance();
        if (inst != null && inst.vehicles != null && !inst.vehicles.isEmpty()) {
            for (VehicleExtension v : inst.vehicles) {
                LiveTrainInfo info = extractVehicleInfo(v, nowMs, mpPrevPosHeading);
                if (info != null) {
                    liveNearby.add(info);
                    seenIds.add(info.id);
                }
            }
        }
        mpPrevPosHeading.keySet().retainAll(seenIds);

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
        List<LiveTrainInfo> merged = new ArrayList<>(liveNearby.size() + 32);
        merged.addAll(liveNearby);

        for (RouteDepartureEntry entry : deps) {
            RailwayIndex.RouteNode route = index.routes.get(entry.routeId);
            if (route == null || route.stationPoints.size() < 2) continue;
            RouteSchedule sched = schedules.get(entry.routeId);
            long[] durs = sched != null ? sched.durations : null;
            long[] dwells = sched != null ? sched.dwells : null;

            for (int k = 0; k < entry.offsetsMs.length; k++) {
                long timeToEndMs = entry.offsetsMs[k] - ageMs;
                long endBucket = (receivedMs + entry.offsetsMs[k] + 7500L) / 15000L;
                long synthId = makeSyntheticTrainId(entry.routeId, entry.deviationMs, endBucket);
                LiveTrainInfo simTrain = LiveTrainInfo.interpolateAlongRoute(
                        synthId, index, route, durs, dwells, timeToEndMs, entry.deviationMs, nowMs
                );
                if (simTrain == null) continue;
                if (isCoveredByNearbyLive(simTrain, liveNearby)) continue;
                merged.add(simTrain);
            }
        }
        return merged.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(merged);
    }

    private static long makeSyntheticTrainId(long routeId, long deviationMs, long endBucket) {
        long h = (routeId * 6364136223846793005L) ^ (deviationMs * 1442695040888963407L) ^ (endBucket * 0x9E3779B97F4A7C15L);
        // Always negative so synthetic IDs never collide with MTR positive/real vehicle IDs
        return (h == 0L) ? -1L : (h > 0L ? -h : h);
    }

    private static boolean isCoveredByNearbyLive(LiveTrainInfo simTrain, List<LiveTrainInfo> liveNearby) {
        for (int i = 0; i < liveNearby.size(); i++) {
            LiveTrainInfo lv = liveNearby.get(i);
            if (lv.routeId != simTrain.routeId) continue;
            double dx = lv.x - simTrain.x;
            double dz = lv.z - simTrain.z;
            if (dx * dx + dz * dz <= MP_DEDUP_DIST_SQ) {
                return true;
            }
        }
        return false;
    }

    private static void maybePollMultiplayerApi(Minecraft mc, long nowMs) {
        if (REGISTRY_CLIENT_OBJ == null || METHOD_SEND_PACKET == null) {
            return;
        }
        String targetDim = mtrDimensionName(mc);
        String reqWorldKey = activeWorldKey;
        int dimToReqRoutes = -1;
        int dimToReqDeps = -1;

        synchronized (MP_API_LOCK) {
            if (mpRoutesInFlight && nowMs - mpLastRoutesReqMs > MP_INFLIGHT_TIMEOUT_MS) {
                mpRoutesInFlight = false;
            }
            if (mpDepsInFlight && nowMs - mpLastDepsReqMs > MP_INFLIGHT_TIMEOUT_MS) {
                mpDepsInFlight = false;
            }
            if (!mpSchedulesLoaded && !mpRoutesInFlight && (nowMs - mpLastRoutesReqMs >= MP_ROUTES_RETRY_MS || mpLastRoutesReqMs == 0L)) {
                mpRoutesInFlight = true;
                mpLastRoutesReqMs = nowMs;
                dimToReqRoutes = mpDimensionIndex >= 0 ? mpDimensionIndex : 0;
            }
            if (!mpDepsInFlight && (nowMs - mpLastDepsReqMs >= MP_DEPARTURES_INTERVAL_MS || mpLastDepsReqMs == 0L)) {
                int dimIdx = mpDimensionIndex >= 0 ? mpDimensionIndex : 0;
                if (mpSchedulesLoaded || mpDimensionIndex >= 0 || nowMs - mpLastRoutesReqMs > 2000L) {
                    mpDepsInFlight = true;
                    mpLastDepsReqMs = nowMs;
                    dimToReqDeps = dimIdx;
                }
            }
        }

        if (dimToReqRoutes >= 0) {
            final int queriedDim = dimToReqRoutes;
            sendForwardRequest("/mtr/api/map/stations-and-routes?dimension=" + queriedDim,
                    (body, path) -> handleStationsAndRoutesResponse(reqWorldKey, targetDim, queriedDim, body));
        }
        if (dimToReqDeps >= 0) {
            sendForwardRequest("/mtr/api/map/departures?dimension=" + dimToReqDeps,
                    (body, path) -> handleDeparturesResponse(reqWorldKey, body));
        }
    }

    private static void sendForwardRequest(String endpoint, java.util.function.BiConsumer<String, String> cb) {
        try {
            PacketForwardClientRequest pkt = new PacketForwardClientRequest(endpoint, "", cb);
            METHOD_SEND_PACKET.invoke(REGISTRY_CLIENT_OBJ, pkt);
        } catch (Throwable ignored) {
            synchronized (MP_API_LOCK) {
                mpRoutesInFlight = false;
                mpDepsInFlight = false;
            }
        }
    }

    private static void handleStationsAndRoutesResponse(String reqWorldKey, String targetDim, int queriedDim, String body) {
        int requeryDim = -1;
        try {
            if (!reqWorldKey.equals(activeWorldKey) || body == null || body.isEmpty()) {
                return;
            }
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonObject data = root.has("data") && root.get("data").isJsonObject()
                    ? root.getAsJsonObject("data") : root;

            int resolvedDim = queriedDim;
            if (data.has("dimensions") && data.get("dimensions").isJsonArray()) {
                JsonArray dims = data.getAsJsonArray("dimensions");
                for (int i = 0; i < dims.size(); i++) {
                    String d = dims.get(i).getAsString();
                    if (targetDim.equalsIgnoreCase(d)) {
                        resolvedDim = i;
                        break;
                    }
                }
            }
            if (resolvedDim != queriedDim) {
                synchronized (MP_API_LOCK) {
                    mpDimensionIndex = resolvedDim;
                    mpRoutesInFlight = true;
                    mpLastRoutesReqMs = System.currentTimeMillis();
                    requeryDim = resolvedDim;
                }
            } else {
                Map<Long, RouteSchedule> parsed = new HashMap<>();
                if (data.has("routes") && data.get("routes").isJsonArray()) {
                    JsonArray routesArr = data.getAsJsonArray("routes");
                    for (JsonElement el : routesArr) {
                        if (!el.isJsonObject()) continue;
                        JsonObject ro = el.getAsJsonObject();
                        if (!ro.has("id")) continue;
                        long rid = parseUnsignedHex(ro.get("id").getAsString());
                        if (rid == 0L) continue;
                        long[] durs = readLongArray(ro.getAsJsonArray("durations"));
                        long[] dwells = null;
                        if (ro.has("stations") && ro.get("stations").isJsonArray()) {
                            JsonArray stArr = ro.getAsJsonArray("stations");
                            dwells = new long[stArr.size()];
                            for (int i = 0; i < stArr.size(); i++) {
                                JsonElement se = stArr.get(i);
                                if (se.isJsonObject() && se.getAsJsonObject().has("dwellTime")) {
                                    dwells[i] = se.getAsJsonObject().get("dwellTime").getAsLong();
                                } else {
                                    dwells[i] = 5000L;
                                }
                            }
                        }
                        parsed.put(rid, new RouteSchedule(durs, dwells));
                    }
                }
                synchronized (MP_API_LOCK) {
                    if (reqWorldKey.equals(activeWorldKey)) {
                        mpDimensionIndex = resolvedDim;
                        mpRouteSchedules = parsed;
                        mpSchedulesLoaded = true;
                        mpLastDepsReqMs = 0L; // Trigger first departures fetch immediately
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
            sendForwardRequest("/mtr/api/map/stations-and-routes?dimension=" + rd,
                    (b2, p2) -> handleStationsAndRoutesResponse(reqWorldKey, targetDim, rd, b2));
        }
    }

    private static void handleDeparturesResponse(String reqWorldKey, String body) {
        try {
            if (!reqWorldKey.equals(activeWorldKey) || body == null || body.isEmpty()) {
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
            for (JsonElement re : depRoutes) {
                if (!re.isJsonObject()) continue;
                JsonObject ro = re.getAsJsonObject();
                if (!ro.has("id") || !ro.has("departures") || !ro.get("departures").isJsonArray()) continue;
                long rid = parseUnsignedHex(ro.get("id").getAsString());
                if (rid == 0L) continue;
                JsonArray byDevArr = ro.getAsJsonArray("departures");
                for (JsonElement de : byDevArr) {
                    if (!de.isJsonObject()) continue;
                    JsonObject devObj = de.getAsJsonObject();
                    long dev = devObj.has("deviation") ? devObj.get("deviation").getAsLong() : 0L;
                    long[] offsets = readLongArray(devObj.getAsJsonArray("departures"));
                    if (offsets != null && offsets.length > 0) {
                        parsed.add(new RouteDepartureEntry(rid, dev, offsets));
                    }
                }
            }
            synchronized (MP_API_LOCK) {
                if (reqWorldKey.equals(activeWorldKey)) {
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

    private static long[] readLongArray(JsonArray arr) {
        if (arr == null || arr.isEmpty()) return null;
        long[] out = new long[arr.size()];
        for (int i = 0; i < arr.size(); i++) {
            try {
                out[i] = arr.get(i).getAsLong();
            } catch (Throwable t) {
                out[i] = 0L;
            }
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Station Next-Arrival Queries (unchanged fast ArrivalsCacheClient wrapper)
    // -------------------------------------------------------------------------

    /**
     * Queries MTR 4's built-in client arrivals cache for the given station.
     * ArrivalsCacheClient throttles server polling automatically (3s cache interval).
     */
    public static List<NextArrival> queryStationArrivals(long stationId, long preferRouteId, String preferLineName, int maxCount) {
        if (stationId == 0L || maxCount <= 0) {
            return Collections.emptyList();
        }
        try {
            Station targetStation = findStation(stationId);
            if (targetStation == null || targetStation.savedRails == null || targetStation.savedRails.isEmpty()) {
                return Collections.emptyList();
            }
            LongArrayList pids = new LongArrayList();
            for (Platform p : targetStation.savedRails) {
                if (p != null) {
                    pids.add(p.getId());
                    if (pids.size() >= 32) break;
                }
            }
            if (pids.isEmpty()) {
                return Collections.emptyList();
            }
            ObjectArrayList<ArrivalResponse> raw = ArrivalsCacheClient.INSTANCE.requestArrivals(pids);
            if (raw == null || raw.isEmpty()) {
                return Collections.emptyList();
            }
            long nowServerMs = System.currentTimeMillis() + ArrivalsCacheClient.INSTANCE.getMillisOffset();
            String normPrefer = (preferLineName != null && !preferLineName.isEmpty())
                    ? NavText.lineName(preferLineName) : "";

            List<NextArrival> matched = new ArrayList<>();
            List<NextArrival> fallback = new ArrayList<>();
            for (ArrivalResponse ar : raw) {
                if (ar == null) continue;
                long arrMs = ar.getArrival();
                long depMs = ar.getDeparture();
                if (depMs > 0L && depMs < nowServerMs - 2000L) {
                    continue;
                }
                long etaSec = computeEtaSeconds(arrMs, nowServerMs);
                if (etaSec > 3600L) {
                    continue;
                }
                boolean arrivingNow = arrMs <= nowServerMs + 3000L;
                String rName = ar.getRouteName() != null ? ar.getRouteName() : "";
                String dest = ar.getDestination() != null ? ar.getDestination() : "";
                String plat = ar.getPlatformName() != null ? ar.getPlatformName() : "";
                NextArrival item = new NextArrival(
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

            Comparator<NextArrival> bySoonest = Comparator.comparingLong(a -> a.etaSeconds);
            matched.sort(bySoonest);
            fallback.sort(bySoonest);

            List<NextArrival> source = !matched.isEmpty() ? matched : fallback;
            List<NextArrival> out = new ArrayList<>(Math.min(maxCount, source.size()));
            if (preferRouteId == 0L && normPrefer.isEmpty() && maxCount > 1 && source.size() > 1) {
                // On multi-line stations, prioritize 1 soonest train per distinct (line + destination)
                // so express trains are not crowded out by consecutive local trains.
                Set<String> seenLineDest = new HashSet<>();
                List<NextArrival> overflow = new ArrayList<>();
                for (int i = 0; i < source.size(); i++) {
                    NextArrival na = source.get(i);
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
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static Station findStation(long stationId) {
        try {
            Simulator sim = MtrTrackGeometry.findIntegratedSimulator(Minecraft.getInstance());
            if (sim != null && sim.stationIdMap != null) {
                Station simSt = sim.stationIdMap.get(stationId);
                if (simSt != null && simSt.savedRails != null && !simSt.savedRails.isEmpty()) {
                    return simSt;
                }
            }
        } catch (Throwable ignored) {
        }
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
        return null;
    }
}
