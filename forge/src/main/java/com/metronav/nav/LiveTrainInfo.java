package com.metronav.nav;

import com.metronav.I18n;

import java.util.List;

/**
 * Pure-Java (MTR-free) live train snapshot model and timetable interpolation helpers.
 * Safe to reference from GUI screens and unit tests even when MTR is not installed.
 */
public final class LiveTrainInfo {
    public enum Status {
        RUNNING,
        BOARDING,
        APPROACHING,
        STOPPED,
        MANUAL,
        DEPOT
    }

    public final long id;
    public final double x;
    public final double z;
    public final double vx;
    public final double vz;
    public final double headingX;
    public final double headingZ;
    public final long snapshotMs;
    public final int color;
    public final long routeId;
    public final String routeName;
    public final String destination;
    public final String currentStation;
    public final String nextStation;
    public final double speedMps;
    public final double speedKmh;
    public final Status status;
    public final boolean doorsOpen;
    public final boolean manual;
    public final boolean simulated;
    public final int carCount;
    public final int passengerCount;
    public final long deviationMs;
    public final double distToStop;

    public LiveTrainInfo(
            long id,
            double x,
            double z,
            double vx,
            double vz,
            double headingX,
            double headingZ,
            long snapshotMs,
            int color,
            long routeId,
            String routeName,
            String destination,
            String currentStation,
            String nextStation,
            double speedMps,
            double speedKmh,
            Status status,
            boolean doorsOpen,
            boolean manual,
            boolean simulated,
            int carCount,
            int passengerCount,
            long deviationMs
    ) {
        this(id, x, z, vx, vz, headingX, headingZ, snapshotMs, color, routeId, routeName, destination,
                currentStation, nextStation, speedMps, speedKmh, status, doorsOpen, manual, simulated,
                carCount, passengerCount, deviationMs, Double.NaN);
    }

    public LiveTrainInfo(
            long id,
            double x,
            double z,
            double vx,
            double vz,
            double headingX,
            double headingZ,
            long snapshotMs,
            int color,
            long routeId,
            String routeName,
            String destination,
            String currentStation,
            String nextStation,
            double speedMps,
            double speedKmh,
            Status status,
            boolean doorsOpen,
            boolean manual,
            boolean simulated,
            int carCount,
            int passengerCount,
            long deviationMs,
            double distToStop
    ) {
        this.id = id;
        this.x = Double.isFinite(x) ? x : 0.0;
        this.z = Double.isFinite(z) ? z : 0.0;
        double safeVx = Double.isFinite(vx) ? vx : 0.0;
        double safeVz = Double.isFinite(vz) ? vz : 0.0;
        double vMag = Math.hypot(safeVx, safeVz);
        if (vMag > 85.0) {
            double s = 85.0 / vMag;
            safeVx *= s;
            safeVz *= s;
        }
        this.status = status == null ? Status.RUNNING : status;
        boolean stationary = this.status == Status.BOARDING
                || this.status == Status.STOPPED
                || this.status == Status.DEPOT
                || !Double.isFinite(speedMps)
                || speedMps < 0.35;
        this.vx = stationary ? 0.0 : safeVx;
        this.vz = stationary ? 0.0 : safeVz;
        this.headingX = Double.isFinite(headingX) ? headingX : 0.0;
        this.headingZ = Double.isFinite(headingZ) ? headingZ : 0.0;
        this.snapshotMs = snapshotMs;
        this.color = color;
        this.routeId = routeId;
        this.routeName = routeName == null ? "" : routeName;
        this.destination = destination == null ? "" : destination;
        this.currentStation = currentStation == null ? "" : currentStation;
        this.nextStation = nextStation == null ? "" : nextStation;
        this.speedMps = Double.isFinite(speedMps) && speedMps >= 0.0 ? speedMps : 0.0;
        this.speedKmh = Double.isFinite(speedKmh) && speedKmh >= 0.0 ? speedKmh : 0.0;
        this.doorsOpen = doorsOpen;
        this.manual = manual;
        this.simulated = simulated;
        this.carCount = Math.max(0, carCount);
        this.passengerCount = Math.max(0, passengerCount);
        this.deviationMs = deviationMs;
        this.distToStop = (Double.isFinite(distToStop) && distToStop >= 0.0) ? distToStop : Double.NaN;
    }

    /** Smoothly extrapolates X position between throttled snapshots (T10: clamped by 0.25s and distToStop). */
    public double extrapolatedX(long nowMs) {
        if (this.vx == 0.0) return this.x;
        double dt = clampExtrapolationSec(nowMs - this.snapshotMs);
        return this.x + this.vx * dt;
    }

    /** Smoothly extrapolates Z position between throttled snapshots (T10: clamped by 0.25s and distToStop). */
    public double extrapolatedZ(long nowMs) {
        if (this.vz == 0.0) return this.z;
        double dt = clampExtrapolationSec(nowMs - this.snapshotMs);
        return this.z + this.vz * dt;
    }

    private double clampExtrapolationSec(long deltaMs) {
        if (deltaMs <= 0L) return 0.0;
        double sec = deltaMs * 0.001;
        if (sec > 0.55) sec = 0.55;
        if (Double.isFinite(this.distToStop)) {
            double vMag = Math.hypot(this.vx, this.vz);
            if (vMag > 0.1) {
                double maxSec = Math.max(0.0, this.distToStop / vMag);
                if (sec > maxSec) sec = maxSec;
            }
        }
        return sec;
    }

    /**
     * Computes actual remaining ms until end-of-route for MTR `/mtr/api/map/departures` (S2):
     * MTR's `Siding.lambda$getDeparturesForMap` emits `scheduledDeparture - now` WITHOUT deviation,
     * so actual remaining time is `(offsetMs + deviationMs) - ageMs`.
     */
    public static long computeEffectiveTimeToEndMs(long offsetMs, long deviationMs, long ageMs) {
        return (offsetMs + deviationMs) - Math.max(0L, ageMs);
    }

    /** Converts MTR 4 internal speed (meters per millisecond) to meters per second (S6: abs for reverse). */
    public static double rawSpeedToMps(double rawMetersPerMs) {
        if (!Double.isFinite(rawMetersPerMs) || rawMetersPerMs == 0.0) {
            return 0.0;
        }
        return Math.abs(rawMetersPerMs) * 1000.0;
    }

    /** Converts MTR 4 internal speed (meters per millisecond) to kilometers per hour (S6: abs for reverse). */
    public static double rawSpeedToKmh(double rawMetersPerMs) {
        if (!Double.isFinite(rawMetersPerMs) || rawMetersPerMs == 0.0) {
            return 0.0;
        }
        return Math.abs(rawMetersPerMs) * 3600.0;
    }

    /**
     * Classifies human-readable train operating status from MTR vehicle telemetry (T11):
     * - doorsOpen takes precedence over closeToDepot (terminal platforms near depot still show BOARDING);
     * - stopped with doors closed and >12m from stopping point -> STOPPED (signal hold, not BOARDING).
     */
    public static Status classifyStatus(
            double speedMps,
            boolean doorsOpen,
            boolean manual,
            boolean closeToDepot,
            double distToStop
    ) {
        if (doorsOpen) {
            return Status.BOARDING;
        }
        if (closeToDepot) {
            return Status.DEPOT;
        }
        if (manual) {
            return Status.MANUAL;
        }
        if (!Double.isFinite(speedMps) || speedMps < 0.35) {
            if (Double.isFinite(distToStop) && distToStop > 12.0) {
                return Status.STOPPED;
            }
            return Status.BOARDING;
        }
        if (Double.isFinite(distToStop) && distToStop > 0.0 && distToStop <= 65.0) {
            return Status.APPROACHING;
        }
        return Status.RUNNING;
    }

    /** Returns the i18n key for a train status enum. */
    public static String statusKey(Status status) {
        if (status == null) return "metronav.train.status.running";
        switch (status) {
            case BOARDING: return "metronav.train.status.boarding";
            case APPROACHING: return "metronav.train.status.approaching";
            case STOPPED: return "metronav.train.status.stopped";
            case MANUAL: return "metronav.train.status.manual";
            case DEPOT: return "metronav.train.status.depot";
            case RUNNING:
            default: return "metronav.train.status.running";
        }
    }

    /** Formats MTR schedule deviation in ms into on-time / delayed / early localized text (T11: Long.MIN_VALUE safe). */
    public static String formatDelay(long deviationMs) {
        long clamped = Math.max(-86_400_000L, Math.min(86_400_000L, deviationMs));
        long absMs = Math.abs(clamped);
        if (absMs < 3000L) {
            return I18n.tr("metronav.train.on_time");
        }
        long sec = Math.round(absMs / 1000.0);
        String dur = formatShortDurationSec(sec);
        return clamped > 0L
                ? I18n.tr("metronav.train.delayed", dur)
                : I18n.tr("metronav.train.early", dur);
    }

    private static String formatShortDurationSec(long sec) {
        if (sec < 60L) {
            return I18n.tr("metronav.live.eta_sec", sec);
        }
        long m = sec / 60L;
        long s = sec % 60L;
        if (s == 0L || m >= 10L) {
            return I18n.tr("metronav.live.eta_min", m);
        }
        return I18n.tr("metronav.live.eta_min_sec", m, s);
    }

    /** Cleans MTR bilingual station/destination names ("中文|English") without inventing "?" on empty strings. */
    public static String cleanDisplayName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        int dbl = s.indexOf("||");
        if (dbl >= 0) {
            s = s.substring(0, dbl).trim();
        }
        int bar = s.indexOf('|');
        if (bar >= 0) {
            String left = s.substring(0, bar).trim();
            if (!left.isEmpty()) {
                return left;
            }
            String right = s.substring(bar + 1).trim();
            return right;
        }
        return s;
    }

    /**
     * Interpolates a distant multiplayer train's position, tangent heading, speed, and status along
     * a route's curved track polylines from MTR's `/mtr/api/map/departures` end-of-route countdown.
     *
     * @param timeToEndMs milliseconds remaining until departure from the route's final stop.
     * @return interpolated train snapshot, or {@code null} if the train is not currently on this route.
     */
    public static LiveTrainInfo interpolateAlongRoute(
            long syntheticId,
            RailwayIndex index,
            RailwayIndex.RouteNode route,
            long[] durations,
            long[] dwells,
            long timeToEndMs,
            long deviationMs,
            long nowMs
    ) {
        if (route == null || route.stationPoints == null || route.stationPoints.size() < 2) {
            return null;
        }
        int nStops = route.stationPoints.size();
        int hops = nStops - 1;
        long[] travelDurs = new long[hops];
        long[] stopDwells = new long[hops];
        long totalMs = 0L;
        for (int i = 0; i < hops; i++) {
            // MTR 4 Route.durations[i] is pure travel time (arrival[i+1] - departure[i]), excluding platform dwellTime
            long travel = (durations != null && i < durations.length) ? durations[i] : 0L;
            if (travel < 500L) {
                List<double[]> poly = (route.hopCurves != null && i < route.hopCurves.size()) ? route.hopCurves.get(i) : null;
                double len = polylineLength(poly, route.stationPoints.get(i), route.stationPoints.get(i + 1));
                travel = Math.max(5000L, Math.round(len / 16.0 * 1000.0));
            }
            long rawDwell = (dwells != null && (i + 1) < dwells.length && dwells[i + 1] >= 0L)
                    ? Math.min(dwells[i + 1], 60000L) : 5000L;
            travelDurs[i] = travel;
            stopDwells[i] = rawDwell;
            totalMs += travel + rawDwell;
        }
        if (totalMs <= 0L) {
            return null;
        }

        long firstDwell = (dwells != null && dwells.length > 0 && dwells[0] > 0L)
                ? Math.min(dwells[0], 60000L) : 5000L;
        long terminalGraceMs = 5000L; // S5: keep terminal alighting visible briefly instead of vanishing at 0ms
        if (timeToEndMs < -terminalGraceMs || timeToEndMs > totalMs + firstDwell) {
            return null;
        }

        long elapsedMs = Math.min(totalMs, totalMs - timeToEndMs);
        String dest = resolveStopName(index, route, hops);

        // Dwelling at origin station: stay on the curved track platform endpoint rather than snapping to station marker center
        if (elapsedMs <= 0L) {
            double[] p0 = route.stationPoints.get(0);
            double[] p1 = route.stationPoints.get(1);
            List<double[]> poly0 = (route.hopCurves != null && !route.hopCurves.isEmpty()) ? route.hopCurves.get(0) : null;
            double[] sample0 = samplePolyline(poly0, p0, p1, 0.0);
            return new LiveTrainInfo(
                    syntheticId, sample0[0], sample0[1], 0.0, 0.0, sample0[2], sample0[3], nowMs,
                    route.color, route.id, route.name, dest,
                    resolveStopName(index, route, 0), resolveStopName(index, route, 1),
                    0.0, 0.0, Status.BOARDING, true, false, true, 0, 0, deviationMs
            );
        }

        long acc = 0L;
        for (int i = 0; i < hops; i++) {
            long travelMs = travelDurs[i];
            long segDwell = stopDwells[i];
            long segTotal = travelMs + segDwell;
            if (elapsedMs <= acc + segTotal || i == hops - 1) {
                long segElapsed = Math.max(0L, Math.min(segTotal, elapsedMs - acc));

                double[] pA = route.stationPoints.get(i);
                double[] pB = route.stationPoints.get(i + 1);
                List<double[]> poly = (route.hopCurves != null && i < route.hopCurves.size()) ? route.hopCurves.get(i) : null;

                if (segElapsed < travelMs) {
                    double frac = (double) segElapsed / (double) travelMs;
                    double[] sample = samplePolyline(poly, pA, pB, frac);
                    double totalLen = sample[4];
                    double speedMps = Math.min(85.0, Math.max(1.0, totalLen / (travelMs * 0.001)));
                    double remDist = totalLen * (1.0 - frac);
                    Status st = remDist <= 65.0 ? Status.APPROACHING : Status.RUNNING;
                    double hx = sample[2];
                    double hz = sample[3];
                    return new LiveTrainInfo(
                            syntheticId, sample[0], sample[1], hx * speedMps, hz * speedMps, hx, hz, nowMs,
                            route.color, route.id, route.name, dest,
                            resolveStopName(index, route, i), resolveStopName(index, route, i + 1),
                            speedMps, speedMps * 3.6, st, false, false, true, 0, 0, deviationMs, remDist
                    );
                } else {
                    double[] sampleEnd = samplePolyline(poly, pA, pB, 1.0);
                    String nextSt = (i + 2 < nStops) ? resolveStopName(index, route, i + 2) : "";
                    return new LiveTrainInfo(
                            syntheticId, sampleEnd[0], sampleEnd[1], 0.0, 0.0, sampleEnd[2], sampleEnd[3], nowMs,
                            route.color, route.id, route.name, dest,
                            resolveStopName(index, route, i + 1), nextSt,
                            0.0, 0.0, Status.BOARDING, true, false, true, 0, 0, deviationMs
                    );
                }
            }
            acc += segTotal;
        }
        return null;
    }

    private static String resolveStopName(RailwayIndex index, RailwayIndex.RouteNode route, int stopIdx) {
        if (index == null || route == null || route.stationIds == null
                || stopIdx < 0 || stopIdx >= route.stationIds.size()) {
            return "";
        }
        RailwayIndex.StationNode st = index.stations.get(route.stationIds.get(stopIdx));
        return st != null && st.name != null ? st.name : "";
    }

    /** Computes XZ length of a hop polyline (or direct station-to-station fallback). */
    public static double polylineLength(List<double[]> poly, double[] a, double[] b) {
        if (poly != null && poly.size() >= 2) {
            double sum = 0.0;
            for (int i = 0; i + 1 < poly.size(); i++) {
                double[] p0 = poly.get(i);
                double[] p1 = poly.get(i + 1);
                sum += Math.hypot(p1[0] - p0[0], p1[2] - p0[2]);
            }
            if (sum > 0.1) return sum;
        }
        return Math.hypot(b[0] - a[0], b[2] - a[2]);
    }

    /** Samples position + unit tangent heading + total length along a polyline: [x, z, hx, hz, totalLen]. */
    public static double[] samplePolyline(
            List<double[]> poly,
            double[] a,
            double[] b,
            double fraction
    ) {
        double frac = Math.max(0.0, Math.min(1.0, fraction));
        if (poly != null && poly.size() >= 2) {
            double total = 0.0;
            int n = poly.size();
            for (int i = 0; i + 1 < n; i++) {
                double[] p0 = poly.get(i);
                double[] p1 = poly.get(i + 1);
                total += Math.hypot(p1[0] - p0[0], p1[2] - p0[2]);
            }
            if (total > 0.1) {
                double target = frac * total;
                double acc = 0.0;
                for (int i = 0; i + 1 < n; i++) {
                    double[] p0 = poly.get(i);
                    double[] p1 = poly.get(i + 1);
                    double dx = p1[0] - p0[0];
                    double dz = p1[2] - p0[2];
                    double seg = Math.hypot(dx, dz);
                    if (seg < 1e-6) continue;
                    if (acc + seg >= target || i == n - 2) {
                        double t = Math.max(0.0, Math.min(1.0, (target - acc) / seg));
                        return new double[]{
                                p0[0] + dx * t,
                                p0[2] + dz * t,
                                dx / seg,
                                dz / seg,
                                total
                        };
                    }
                    acc += seg;
                }
            }
        }
        double dx = b[0] - a[0];
        double dz = b[2] - a[2];
        double len = Math.hypot(dx, dz);
        double hx = len > 1e-6 ? dx / len : 0.0;
        double hz = len > 1e-6 ? dz / len : 0.0;
        return new double[]{a[0] + dx * frac, a[2] + dz * frac, hx, hz, len};
    }
}
