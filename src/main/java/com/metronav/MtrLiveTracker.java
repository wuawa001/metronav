package com.metronav;

import com.metronav.nav.LiveTrainInfo;
import com.metronav.nav.NavText;
import com.metronav.nav.RailwayIndex;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java (zero {@code org.mtr.*} bytecode references) facade for MTR live train tracking
 * and station arrivals (T1).
 *
 * <p>All MTR-typed implementation lives inside package-private {@link MtrLiveTrackerImpl}, which
 * is only loaded inside circuit-breaker {@code try/catch (Throwable)} blocks. If MTR is absent
 * or an incompatible MTR version (e.g. MTR 3.x / 5.x) triggers {@link LinkageError} or
 * {@link NoClassDefFoundError}, this facade logs once, latches {@code trackerUnsupported = true},
 * and returns empty lists in O(1) on every subsequent frame without ever poisoning the class.
 */
public final class MtrLiveTracker {
    private MtrLiveTracker() {}

    // T8: Hard caps on server JSON responses and merged trains (shared with MtrLiveTrackerImpl)
    public static final int MAX_API_BODY_CHARS = 4 * 1024 * 1024;
    public static final int MAX_API_ROUTES = 2000;
    public static final int MAX_API_STATIONS_PER_ROUTE = 256;
    public static final int MAX_API_DEVIATION_GROUPS = 64;
    public static final int MAX_API_OFFSETS_PER_GROUP = 64;
    public static final int MAX_TOTAL_MP_TRAINS = 512;

    private static volatile boolean trackerUnsupported = false;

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

    /**
     * Generates a negative synthetic ID invariant to {@code deviationMs} jitter (T5),
     * with per-pass collision disambiguation for ultra-frequent departures in the same bucket.
     */
    public static long makeSyntheticTrainId(long routeId, long schedEndBucket, int slot) {
        long h = (routeId * 6364136223846793005L)
                ^ (schedEndBucket * 0x9E3779B97F4A7C15L)
                ^ ((long) slot * 0xBF58476D1CE4E5B9L);
        h ^= (h >>> 30);
        h *= 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 27);
        if (h == 0L || h == Long.MIN_VALUE) return -1L;
        return h > 0L ? -h : h;
    }

    private static final class DedupPair {
        final int liveIdx;
        final int simIdx;
        final double distSq;

        DedupPair(int liveIdx, int simIdx, double distSq) {
            this.liveIdx = liveIdx;
            this.simIdx = simIdx;
            this.distSq = distSq;
        }
    }

    /**
     * T6: Global 1-to-1 nearest assignment between nearby physics vehicles and simulated schedule trains,
     * with tightened radii, forward-heading alignment, and station-sequence compatibility constraints so
     * close-headway consecutive trains are never falsely merged.
     */
    public static List<LiveTrainInfo> deduplicateSimulatedTrains(
            List<LiveTrainInfo> liveNearby,
            List<LiveTrainInfo> simCandidates
    ) {
        if (simCandidates == null || simCandidates.isEmpty()) {
            return Collections.emptyList();
        }
        if (liveNearby == null || liveNearby.isEmpty()) {
            return simCandidates;
        }
        List<DedupPair> pairs = new ArrayList<>();
        for (int i = 0; i < liveNearby.size(); i++) {
            LiveTrainInfo lv = liveNearby.get(i);
            if (lv == null) continue;
            boolean lvHasHeading = (lv.headingX != 0.0 || lv.headingZ != 0.0);
            String lvNext = lv.nextStation != null ? lv.nextStation.trim() : "";
            String lvCur = lv.currentStation != null ? lv.currentStation.trim() : "";
            for (int j = 0; j < simCandidates.size(); j++) {
                LiveTrainInfo sim = simCandidates.get(j);
                if (sim == null || sim.routeId != lv.routeId) continue;

                // T6: Station-sequence compatibility check (prevents merging trains on disjoint hops)
                String simNext = sim.nextStation != null ? sim.nextStation.trim() : "";
                String simCur = sim.currentStation != null ? sim.currentStation.trim() : "";
                double maxDist;
                if (!lvNext.isEmpty() && !simNext.isEmpty()) {
                    if (lvNext.equals(simNext)) {
                        boolean sameCur = !lvCur.isEmpty() && lvCur.equals(simCur);
                        maxDist = sameCur ? 90.0 : 80.0;
                    } else if (lvNext.equals(simCur) || (!lvCur.isEmpty() && lvCur.equals(simNext))) {
                        // Brief station-boundary handoff window between adjacent hops
                        maxDist = 55.0;
                    } else {
                        continue;
                    }
                } else {
                    maxDist = 75.0;
                }

                // T6: Heading alignment check (tighten sharply when headings diverge or are unavailable)
                if (lvHasHeading && (sim.headingX != 0.0 || sim.headingZ != 0.0)) {
                    double dot = lv.headingX * sim.headingX + lv.headingZ * sim.headingZ;
                    if (dot < 0.35) {
                        maxDist = Math.min(maxDist, 35.0);
                    }
                } else {
                    maxDist = Math.min(maxDist, 65.0);
                }

                double dx = lv.x - sim.x;
                double dz = lv.z - sim.z;
                double d2 = dx * dx + dz * dz;
                if (d2 <= maxDist * maxDist) {
                    pairs.add(new DedupPair(i, j, d2));
                }
            }
        }
        pairs.sort((a, b) -> Double.compare(a.distSq, b.distSq));
        boolean[] claimedLive = new boolean[liveNearby.size()];
        boolean[] claimedSim = new boolean[simCandidates.size()];
        for (int k = 0; k < pairs.size(); k++) {
            DedupPair p = pairs.get(k);
            if (!claimedLive[p.liveIdx] && !claimedSim[p.simIdx]) {
                claimedLive[p.liveIdx] = true;
                claimedSim[p.simIdx] = true;
            }
        }
        List<LiveTrainInfo> out = new ArrayList<>(simCandidates.size());
        for (int j = 0; j < simCandidates.size(); j++) {
            if (!claimedSim[j]) {
                out.add(simCandidates.get(j));
            }
        }
        return out;
    }

    private static void latchUnsupported(Throwable t) {
        if (!trackerUnsupported) {
            trackerUnsupported = true;
            System.out.println("[MetroNav] Live train tracker disabled (MTR absent or incompatible): "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** Updates cached station->platform IDs snapshot safely from a freshly built RailwayIndex (S3). */
    public static void updateStationPlatforms(RailwayIndex index) {
        if (trackerUnsupported || index == null) return;
        try {
            MtrLiveTrackerImpl.updateStationPlatforms(index);
        } catch (LinkageError e) {
            latchUnsupported(e);
        } catch (Throwable ignored) {
        }
    }

    /** Resets all world-scoped live train state immediately on disconnect (T2). */
    public static void onWorldUnload() {
        if (trackerUnsupported) return;
        try {
            MtrLiveTrackerImpl.onWorldUnload();
        } catch (LinkageError e) {
            latchUnsupported(e);
        } catch (Throwable ignored) {
        }
    }

    /** Triggers a throttled refresh of live train schedules on manual refresh button click (T9). */
    public static void requestRefresh() {
        if (trackerUnsupported) return;
        try {
            MtrLiveTrackerImpl.requestRefresh();
        } catch (LinkageError e) {
            latchUnsupported(e);
        } catch (Throwable ignored) {
        }
    }

    /** Receives authoritative server-side MTR physics telemetry pushed via metronav:map 0x05. */
    public static void onServerLiveTrainsSnapshot(List<LiveTrainInfo> trains) {
        if (trackerUnsupported || trains == null) return;
        try {
            MtrLiveTrackerImpl.onServerLiveTrainsSnapshot(trains);
        } catch (LinkageError e) {
            latchUnsupported(e);
        } catch (Throwable ignored) {
        }
    }

    /** Compatibility 0-arg entry point. */
    public static List<LiveTrainInfo> getLiveTrains() {
        return getLiveTrains(null);
    }

    public static List<LiveTrainInfo> getLiveTrains(RailwayIndex index) {
        if (trackerUnsupported) {
            return Collections.emptyList();
        }
        try {
            return MtrLiveTrackerImpl.getLiveTrains(index);
        } catch (LinkageError e) {
            latchUnsupported(e);
            return Collections.emptyList();
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    /** Compatibility 4-arg entry point using cached station->platform snapshot. */
    public static List<NextArrival> queryStationArrivals(long stationId, long preferRouteId, String preferLineName, int maxCount) {
        return queryStationArrivals(null, stationId, preferRouteId, preferLineName, maxCount);
    }

    public static List<NextArrival> queryStationArrivals(RailwayIndex index, long stationId,
                                                         long preferRouteId, String preferLineName, int maxCount) {
        if (trackerUnsupported || stationId == 0L || maxCount <= 0) {
            return Collections.emptyList();
        }
        try {
            return MtrLiveTrackerImpl.queryStationArrivals(index, stationId, preferRouteId, preferLineName, maxCount);
        } catch (LinkageError e) {
            latchUnsupported(e);
            return Collections.emptyList();
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    /**
     * Pure-Java real-time station arrival ETA estimator built directly on live train telemetry (0x05)
     * and RailwayIndex route topology. Zero extra server traffic; fills multiplayer hover cards cleanly
     * whenever MTR's client ArrivalsCacheClient returns empty or partial routes.
     */
    public static List<NextArrival> estimateArrivalsFromLiveTrains(
            RailwayIndex index, long stationId, List<LiveTrainInfo> trains,
            long preferRouteId, String preferLineName, int maxCount) {
        if (index == null || stationId == 0L || trains == null || trains.isEmpty() || maxCount <= 0) {
            return Collections.emptyList();
        }
        RailwayIndex.StationNode targetSt = index.stations.get(stationId);
        if (targetSt == null) {
            return Collections.emptyList();
        }
        String normPrefer = (preferLineName != null && !preferLineName.isEmpty())
                ? NavText.lineName(preferLineName) : "";

        Map<String, NextArrival> bestByLineDest = new HashMap<>();
        for (int i = 0; i < trains.size(); i++) {
            LiveTrainInfo tr = trains.get(i);
            if (tr == null || tr.routeId == 0L || tr.status == LiveTrainInfo.Status.DEPOT) continue;
            RailwayIndex.RouteNode rn = index.routes.get(tr.routeId);
            if (rn == null || rn.stationIds == null || rn.stationIds.isEmpty()) continue;

            int targetIdx = -1;
            for (int k = 0; k < rn.stationIds.size(); k++) {
                if (rn.stationIds.get(k) == stationId) {
                    targetIdx = k;
                    break;
                }
            }
            if (targetIdx < 0) continue;

            String rName = (rn.name != null && !rn.name.isEmpty()) ? rn.name : tr.routeName;
            if (preferRouteId != 0L && tr.routeId != preferRouteId) {
                if (normPrefer.isEmpty() || !NavText.lineName(rName).equals(normPrefer)) {
                    continue;
                }
            } else if (!normPrefer.isEmpty() && !NavText.lineName(rName).equals(normPrefer)) {
                continue;
            }

            // Locate the train's next stop index along this route
            int nextIdx = -1;
            String nextClean = cleanStopName(tr.nextStation);
            if (!nextClean.isEmpty()) {
                for (int k = 0; k <= targetIdx; k++) {
                    RailwayIndex.StationNode sn = index.stations.get(rn.stationIds.get(k));
                    if (sn != null && cleanStopName(sn.name).equals(nextClean)) {
                        nextIdx = k;
                        break;
                    }
                }
            }
            if (nextIdx < 0) {
                // Fallback: locate closest preceding station along route
                double bestD2 = Double.MAX_VALUE;
                int nearK = -1;
                for (int k = 0; k <= targetIdx; k++) {
                    RailwayIndex.StationNode sn = index.stations.get(rn.stationIds.get(k));
                    if (sn == null) continue;
                    double d2 = (sn.x - tr.x) * (sn.x - tr.x) + (sn.z - tr.z) * (sn.z - tr.z);
                    if (d2 < bestD2) {
                        bestD2 = d2;
                        nearK = k;
                    }
                }
                if (nearK < 0 || nearK > targetIdx) continue;
                nextIdx = nearK;
            }
            if (nextIdx > targetIdx) continue;

            // Compute remaining distance along stations (with gentle 1.12x curve factor + dwell per intermediate stop)
            RailwayIndex.StationNode nextSt = index.stations.get(rn.stationIds.get(nextIdx));
            if (nextSt == null) continue;
            double segDist = (Double.isFinite(tr.distToStop) && tr.distToStop >= 0.0 && tr.distToStop < 10000.0)
                    ? tr.distToStop
                    : Math.hypot(nextSt.x - tr.x, nextSt.z - tr.z) * 1.12;
            double totalDist = segDist;
            for (int k = nextIdx; k < targetIdx; k++) {
                RailwayIndex.StationNode a = index.stations.get(rn.stationIds.get(k));
                RailwayIndex.StationNode b = index.stations.get(rn.stationIds.get(k + 1));
                if (a != null && b != null) {
                    totalDist += Math.hypot(b.x - a.x, b.z - a.z) * 1.12;
                }
            }
            int stopsBetween = targetIdx - nextIdx;
            double effSpeed = tr.speedMps >= 4.0
                    ? Math.max(12.0, Math.min(48.0, tr.speedMps * 0.85))
                    : 20.0;
            double dwellSec = stopsBetween * 18.0 + (tr.doorsOpen && stopsBetween > 0 ? 8.0 : 0.0);
            long etaSec = Math.max(0L, Math.round(totalDist / effSpeed + dwellSec));
            if (etaSec > 3600L) continue;
            boolean arrivingNow = (stopsBetween == 0) && (tr.doorsOpen || totalDist <= 65.0 || etaSec <= 4L);
            String dest = (tr.destination != null && !tr.destination.isEmpty()) ? tr.destination : "";
            if (dest.isEmpty()) {
                RailwayIndex.StationNode term = index.stations.get(rn.stationIds.get(rn.stationIds.size() - 1));
                if (term != null) dest = term.name;
            }
            int color = rn.color != 0 ? rn.color : tr.color;
            NextArrival cand = new NextArrival(tr.routeId, rName, dest, "", color, etaSec, arrivingNow, true);
            String sig = NavText.lineName(rName) + "|" + dest;
            NextArrival existing = bestByLineDest.get(sig);
            if (existing == null || cand.etaSeconds < existing.etaSeconds) {
                bestByLineDest.put(sig, cand);
            }
        }
        if (bestByLineDest.isEmpty()) {
            return Collections.emptyList();
        }
        List<NextArrival> out = new ArrayList<>(bestByLineDest.values());
        out.sort(Comparator.comparingLong(a -> a.etaSeconds));
        if (out.size() > maxCount) {
            return out.subList(0, maxCount);
        }
        return out;
    }

    private static String cleanStopName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int dbl = s.indexOf("||");
        if (dbl > 0) s = s.substring(0, dbl).trim();
        int bar = s.indexOf('|');
        if (bar >= 0) {
            String left = s.substring(0, bar).trim();
            s = !left.isEmpty() ? left : s.substring(bar + 1).replace("|", " ").trim();
        }
        return s;
    }
}
