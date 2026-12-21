package com.opcity.maplabels;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.bukkit.Bukkit;
import org.bukkit.World;

/**
 * 零编译依赖的 MTR 4 服务端真实轨道曲线提取器（纯反射，未装 MTR 时安全空返回）。
 *
 * <p>在 Mohist/Arclight 等混合服务端同 JVM 内安全通过 {@code Simulator.run(...)} 快照车厂路径与轨道，
 * 优先采集全部权威 {@code Depot.getPath()} 区间曲线，并对缺失区间在服务端完整轨网上执行有界角度感知 A* 补齐，
 * 最终以确定性排序 + DEFLATE 压缩为紧凑二进制包（全城通常仅 ~15-30 KB）通过 {@code metronav:map} 0x04 下发给客户端。
 */
final class MtrServerTrackExtractor {
    private MtrServerTrackExtractor() {}

    static final int BUNDLE_MAGIC = 0x4D4E5453; // "MNTS"
    static final int BUNDLE_VERSION = 1;
    private static final double CURVE_SAMPLE_STEP = 8.0;
    private static final double RAIL_SIMPLIFY_EPS = 0.25;
    private static final double CURVE_SIMPLIFY_EPS = 1.0;
    private static final int MAX_POINTS_PER_RAIL = 512;
    private static final int MAX_POINTS_PER_HOP = 2048;
    private static final int MAX_HOPS = 8000;
    private static final int MAX_ASTAR_EXPANSIONS_PER_HOP = 4000;
    private static final int MAX_TOTAL_ASTAR_EXPANSIONS = 40000;
    static final int LIVE_TRAINS_VERSION = 1;
    private static final int MAX_LIVE_TRAINS = 256;
    private static final int MAX_LIVE_PACKET_BYTES = 20000;

    static final class LiveTrainSample {
        final long id;
        final double x, z;
        final float speedMps;
        final float distToStop;
        final int color;
        final long routeId;
        final byte flags; // bit0=doorsOpen, bit1=manual, bit2=closeToDepot
        final int carCount;
        final int passengers;
        final int deviationMs;
        final String routeName;
        final String destination;
        final String currentStation;
        final String nextStation;

        LiveTrainSample(long id, double x, double z, float speedMps, float distToStop,
                        int color, long routeId, byte flags, int carCount, int passengers, int deviationMs,
                        String routeName, String destination, String currentStation, String nextStation) {
            this.id = id;
            this.x = x;
            this.z = z;
            this.speedMps = speedMps;
            this.distToStop = distToStop;
            this.color = color;
            this.routeId = routeId;
            this.flags = flags;
            this.carCount = carCount;
            this.passengers = passengers;
            this.deviationMs = deviationMs;
            this.routeName = routeName;
            this.destination = destination;
            this.currentStation = currentStation;
            this.nextStation = nextStation;
        }
    }

    // 一次性缓存 MTR Vehicle / Siding 反射句柄，保证 2.5Hz 全服采样 < 0.3ms
    private static volatile boolean liveReflectReady = false;
    private static Field fSimSidings;
    private static Field fSidingVehicles;
    private static Field fVehSpeed;
    private static Field fVehRailProg;
    private static Field fVehDeviation;
    private static Field fVehExtra;
    private static Method mVehIsValid;
    private static Method mVehIsOnRoute;
    private static Method mVehCloseToDepot;
    private static Method mVehGetHeadPos;
    private static Method mVehGetId;
    private static Method mExThisColor, mExPrevColor;
    private static Method mExThisRouteId, mExPrevRouteId;
    private static Method mExThisRouteName, mExPrevRouteName;
    private static Method mExThisDest, mExPrevDest;
    private static Method mExThisSt, mExPrevSt, mExNextSt;
    private static Method mExDoorMult, mExManual, mExStoppingPt, mExIterRiders;
    private static Field fExCars;

    private static void ensureLiveReflect(Object sim, Object siding, Object vehicle, Object extra) {
        if (liveReflectReady) return;
        if (fSimSidings == null && sim != null) fSimSidings = findField(sim.getClass(), "sidings");
        if (fSidingVehicles == null && siding != null) fSidingVehicles = findField(siding.getClass(), "vehicles");
        if (vehicle != null && fVehSpeed == null) {
            Class<?> vc = vehicle.getClass();
            fVehSpeed = findField(vc, "speed");
            fVehRailProg = findField(vc, "railProgress");
            fVehDeviation = findField(vc, "deviation");
            fVehExtra = findField(vc, "vehicleExtraData");
            mVehIsValid = findMethod(vc, "isValid");
            mVehIsOnRoute = findMethod(vc, "getIsOnRoute");
            mVehCloseToDepot = findMethod(vc, "closeToDepot");
            mVehGetHeadPos = findMethod(vc, "getHeadPosition");
            mVehGetId = findMethod(vc, "getId");
        }
        if (extra != null && mExThisRouteId == null) {
            Class<?> ec = extra.getClass();
            mExThisColor = findMethod(ec, "getThisRouteColor");
            mExPrevColor = findMethod(ec, "getPreviousRouteColor");
            mExThisRouteId = findMethod(ec, "getThisRouteId");
            mExPrevRouteId = findMethod(ec, "getPreviousRouteId");
            mExThisRouteName = findMethod(ec, "getThisRouteName");
            mExPrevRouteName = findMethod(ec, "getPreviousRouteName");
            mExThisDest = findMethod(ec, "getThisRouteDestination");
            mExPrevDest = findMethod(ec, "getPreviousRouteDestination");
            mExThisSt = findMethod(ec, "getThisStationName");
            mExPrevSt = findMethod(ec, "getPreviousStationName");
            mExNextSt = findMethod(ec, "getNextStationName");
            mExDoorMult = findMethod(ec, "getDoorMultiplier");
            mExManual = findMethod(ec, "getIsCurrentlyManual");
            mExStoppingPt = findMethod(ec, "getStoppingPoint");
            mExIterRiders = findMethod(ec, "iterateRidingEntities", Consumer.class);
            fExCars = findField(ec, "immutableVehicleCars");
        }
        if (fSimSidings != null && fSidingVehicles != null && fVehSpeed != null && mExThisRouteId != null) {
            liveReflectReady = true;
        }
    }

    private static volatile Field fInitMain = null;
    private static volatile Field fMainSimulators = null;
    private static volatile Field fSimDimension = null;
    private static volatile Method mSimRun = null;
    private static volatile Class<?> cachedVecClass = null;
    private static volatile Method mVecX = null, mVecY = null, mVecZ = null;
    private static volatile Field fVecX = null, fVecY = null, fVecZ = null;

    /** 通过 {@code sim.run(...)} 线程安全快照服务端全部真实物理列车状态（用于 0x05 实时遥测）。 */
    static List<LiveTrainSample> extractLiveTrainsViaSimRun(Object sim, long timeoutMs) {
        if (sim == null) return null;
        final List<LiveTrainSample>[] holder = new List[1];
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            Method runMethod = mSimRun;
            if (runMethod == null || !runMethod.getDeclaringClass().isInstance(sim)) {
                runMethod = findMethod(sim.getClass(), "run", Runnable.class);
                mSimRun = runMethod;
            }
            if (runMethod == null) {
                return extractLiveTrainsDirect(sim);
            }
            Runnable task = () -> {
                try {
                    holder[0] = captureLiveTrains(sim);
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            };
            runMethod.invoke(sim, task);
            if (!latch.await(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS)) {
                return null;
            }
            return holder[0];
        } catch (Throwable ignored) {
            return null;
        }
    }

    static List<LiveTrainSample> extractLiveTrainsDirect(Object sim) {
        if (sim == null) return null;
        try {
            return captureLiveTrains(sim);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<LiveTrainSample> captureLiveTrains(Object sim) throws Exception {
        ensureLiveReflect(sim, null, null, null);
        Object sidingsObj = fSimSidings != null ? fSimSidings.get(sim) : readField(sim, "sidings");
        if (!(sidingsObj instanceof Iterable<?>)) return Collections.emptyList();

        List<LiveTrainSample> out = new ArrayList<>(32);
        Set<Long> seenIds = new HashSet<>();
        for (Object siding : (Iterable<?>) sidingsObj) {
            if (siding == null) continue;
            ensureLiveReflect(sim, siding, null, null);
            Object vehsObj = fSidingVehicles != null ? fSidingVehicles.get(siding) : readField(siding, "vehicles");
            if (!(vehsObj instanceof Iterable<?>)) continue;
            for (Object v : (Iterable<?>) vehsObj) {
                if (v == null) continue;
                if (out.size() >= MAX_LIVE_TRAINS) return out;
                try {
                    LiveTrainSample sample = captureSingleVehicle(sim, siding, v);
                    if (sample != null && seenIds.add(sample.id)) {
                        out.add(sample);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static LiveTrainSample captureSingleVehicle(Object sim, Object siding, Object v) throws Exception {
        ensureLiveReflect(sim, siding, v, null);
        if (mVehIsValid != null && !Boolean.TRUE.equals(mVehIsValid.invoke(v))) return null;
        double rawSpeed = fVehSpeed != null ? fVehSpeed.getDouble(v) : 0.0;
        double speedMps = (Double.isFinite(rawSpeed) && rawSpeed != 0.0) ? Math.abs(rawSpeed) * 1000.0 : 0.0;
        boolean onRoute = mVehIsOnRoute != null && Boolean.TRUE.equals(mVehIsOnRoute.invoke(v));
        boolean closeToDepot = mVehCloseToDepot != null && Boolean.TRUE.equals(mVehCloseToDepot.invoke(v));
        if (!onRoute && (closeToDepot || speedMps < 0.15)) return null;

        Object headObj = mVehGetHeadPos != null ? mVehGetHeadPos.invoke(v) : null;
        double[] head = readVector(headObj);
        if (head == null) return null;

        long id = mVehGetId != null ? ((Number) mVehGetId.invoke(v)).longValue() : 0L;
        if (id == 0L) return null;

        long devRaw = fVehDeviation != null ? fVehDeviation.getLong(v) : 0L;
        int devMs = (int) Math.max(-86_400_000L, Math.min(86_400_000L, devRaw));
        double railProg = fVehRailProg != null ? fVehRailProg.getDouble(v) : Double.NaN;

        int col = 0;
        long rid = 0L;
        String rname = "", dest = "", thisSt = "", prevSt = "", nextSt = "";
        boolean doorsOpen = false, manual = false;
        float distToStop = -1.0f;
        int carCount = 0;
        final int[] riders = new int[]{0};

        Object extra = fVehExtra != null ? fVehExtra.get(v) : null;
        if (extra != null) {
            ensureLiveReflect(sim, siding, v, extra);
            col = invokeIntSafe(mExThisColor, extra, 0);
            if (col == 0) col = invokeIntSafe(mExPrevColor, extra, 0);
            rid = invokeLongSafe(mExThisRouteId, extra, 0L);
            if (rid == 0L) rid = invokeLongSafe(mExPrevRouteId, extra, 0L);
            rname = invokeStrSafe(mExThisRouteName, extra);
            if (rname.isEmpty()) rname = invokeStrSafe(mExPrevRouteName, extra);
            dest = invokeStrSafe(mExThisDest, extra);
            if (dest.isEmpty()) dest = invokeStrSafe(mExPrevDest, extra);
            thisSt = invokeStrSafe(mExThisSt, extra);
            prevSt = invokeStrSafe(mExPrevSt, extra);
            nextSt = invokeStrSafe(mExNextSt, extra);
            doorsOpen = invokeIntSafe(mExDoorMult, extra, 0) > 0;
            manual = mExManual != null && Boolean.TRUE.equals(mExManual.invoke(extra));
            double stopPt = invokeDoubleSafe(mExStoppingPt, extra, Double.NaN);
            if (Double.isFinite(railProg) && Double.isFinite(stopPt) && stopPt > railProg) {
                distToStop = (float) Math.min(1_000_000.0, stopPt - railProg);
            }
            if (fExCars != null) {
                Object carsObj = fExCars.get(extra);
                if (carsObj instanceof Collection<?>) carCount = ((Collection<?>) carsObj).size();
            }
            if (mExIterRiders != null) {
                try {
                    mExIterRiders.invoke(extra, (Consumer<Object>) e -> riders[0]++);
                } catch (Throwable ignored) {}
            }
        }
        String curSt = !thisSt.isEmpty() ? thisSt : prevSt;
        byte flags = (byte) ((doorsOpen ? 1 : 0) | (manual ? 2 : 0) | (closeToDepot ? 4 : 0));
        return new LiveTrainSample(
                id, head[0], head[2], (float) Math.min(200.0, speedMps), distToStop,
                col, rid, flags, Math.min(255, carCount), Math.min(32767, riders[0]), devMs,
                trimUtf(rname, 48), trimUtf(dest, 48), trimUtf(curSt, 48), trimUtf(nextSt, 48));
    }

    static byte[] encodeLiveTrainsPacket(List<LiveTrainSample> trains) throws IOException {
        int count = trains == null ? 0 : Math.min(trains.size(), MAX_LIVE_TRAINS);
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream(16 + count * 80);
        DataOutputStream dos = new DataOutputStream(rawOut);
        dos.writeShort(LIVE_TRAINS_VERSION);
        dos.writeShort(count);
        for (int i = 0; i < count; i++) {
            LiveTrainSample t = trains.get(i);
            dos.writeLong(t.id);
            dos.writeDouble(t.x);
            dos.writeDouble(t.z);
            dos.writeFloat(t.speedMps);
            dos.writeFloat(t.distToStop);
            dos.writeInt(t.color);
            dos.writeLong(t.routeId);
            dos.writeByte(t.flags);
            dos.writeShort(t.carCount);
            dos.writeShort(t.passengers);
            dos.writeInt(t.deviationMs);
            dos.writeUTF(t.routeName);
            dos.writeUTF(t.destination);
            dos.writeUTF(t.currentStation);
            dos.writeUTF(t.nextStation);
        }
        dos.flush();
        byte[] raw = rawOut.toByteArray();

        Deflater def = new Deflater(5);
        byte[] compressed;
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream comp = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
            byte[] buf = new byte[1024];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n <= 0) break;
                comp.write(buf, 0, n);
            }
            compressed = comp.toByteArray();
        } finally {
            def.end();
        }
        byte[] body = compressed.length < raw.length ? compressed : raw;
        byte flag = compressed.length < raw.length ? (byte) 1 : (byte) 0;
        if (body.length + 2 > MAX_LIVE_PACKET_BYTES) {
            return null;
        }
        byte[] pkt = new byte[body.length + 2];
        pkt[0] = OpCityMapLabelsPlugin.PKT_LIVE_TRAINS;
        pkt[1] = flag;
        System.arraycopy(body, 0, pkt, 2, body.length);
        return pkt;
    }

    private static int invokeIntSafe(Method m, Object o, int def) {
        if (m == null) return def;
        try {
            Object v = m.invoke(o);
            return v instanceof Number ? ((Number) v).intValue() : def;
        } catch (Throwable ignored) { return def; }
    }

    private static long invokeLongSafe(Method m, Object o, long def) {
        if (m == null) return def;
        try {
            Object v = m.invoke(o);
            return v instanceof Number ? ((Number) v).longValue() : def;
        } catch (Throwable ignored) { return def; }
    }

    private static double invokeDoubleSafe(Method m, Object o, double def) {
        if (m == null) return def;
        try {
            Object v = m.invoke(o);
            return v instanceof Number ? ((Number) v).doubleValue() : def;
        } catch (Throwable ignored) { return def; }
    }

    private static String invokeStrSafe(Method m, Object o) {
        if (m == null) return "";
        try {
            Object v = m.invoke(o);
            return v instanceof String ? (String) v : "";
        } catch (Throwable ignored) { return ""; }
    }

    private static String trimUtf(String s, int maxLen) {
        if (s == null || s.isEmpty()) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    static final class TrackBundle {
        final String dimension;
        final long simFingerprint;
        final int hopCount;
        final byte[] compressed;
        final int crc32;

        TrackBundle(String dimension, long simFingerprint, int hopCount, byte[] compressed, int crc32) {
            this.dimension = dimension;
            this.simFingerprint = simFingerprint;
            this.hopCount = hopCount;
            this.compressed = compressed;
            this.crc32 = crc32;
        }
    }

    private static final class PosKey {
        final long x, y, z;

        PosKey(long x, long y, long z) {
            this.x = x;
            this.y = y;
            this.z = z;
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

    private static final class PlatSnap {
        final long id;
        final PosKey p1, p2;
        final double midX, midY, midZ;

        PlatSnap(long id, PosKey p1, PosKey p2, double midX, double midY, double midZ) {
            this.id = id;
            this.p1 = p1;
            this.p2 = p2;
            this.midX = midX;
            this.midY = midY;
            this.midZ = midZ;
        }
    }

    private static final class RailSnap {
        final PosKey p1, p2;
        final int a1, a2;
        final boolean allow12, allow21, canTurnBack, isSiding;
        final double length, sp1Mps, sp2Mps;
        final double[][] samples;

        RailSnap(PosKey p1, PosKey p2, int a1, int a2,
                 boolean allow12, boolean allow21, boolean canTurnBack, boolean isSiding,
                 double length, double sp1Mps, double sp2Mps, double[][] samples) {
            this.p1 = p1;
            this.p2 = p2;
            this.a1 = a1;
            this.a2 = a2;
            this.allow12 = allow12;
            this.allow21 = allow21;
            this.canTurnBack = canTurnBack;
            this.isSiding = isSiding;
            this.length = length;
            this.sp1Mps = sp1Mps;
            this.sp2Mps = sp2Mps;
            this.samples = samples;
        }
    }

    private static final class DepotSnap {
        final long firstPlatformId;
        final List<Object> path;

        DepotSnap(long firstPlatformId, List<Object> path) {
            this.firstPlatformId = firstPlatformId;
            this.path = path;
        }
    }

    private static final class SimSnap {
        final String dimension;
        final long fingerprint;
        final Map<Long, PlatSnap> platforms = new HashMap<>();
        final List<long[]> routeHopPairs = new ArrayList<>();
        final Set<String> knownHopKeys = new HashSet<>();
        final List<DepotSnap> depots = new ArrayList<>();
        final List<Object> rails = new ArrayList<>();

        SimSnap(String dimension, long fingerprint) {
            this.dimension = dimension;
            this.fingerprint = fingerprint;
        }
    }

    private static final class HopRecord {
        final long pA, pB;
        final List<double[]> points;

        HopRecord(long pA, long pB, List<double[]> points) {
            this.pA = pA;
            this.pB = pB;
            this.points = points;
        }
    }

    /** 定位当前 JVM 内全部 MTR 4 Simulator（dimension -> Simulator 对象）。未装 MTR 时返回空 Map。 */
    static Map<String, Object> findSimulators() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Field mainField = fInitMain;
            if (mainField == null) {
                Class<?> initCls = loadClassSafe("org.mtr.mod.Init");
                if (initCls == null) return out;
                mainField = findField(initCls, "main");
                if (mainField == null) return out;
                fInitMain = mainField;
            }
            Object mainObj = mainField.get(null);
            if (mainObj == null) return out;
            Field simsField = fMainSimulators;
            if (simsField == null || !simsField.getDeclaringClass().isInstance(mainObj)) {
                simsField = findField(mainObj.getClass(), "simulators");
                if (simsField == null) return out;
                fMainSimulators = simsField;
            }
            Object simsObj = simsField.get(mainObj);
            if (!(simsObj instanceof Iterable<?>)) return out;
            for (Object sim : (Iterable<?>) simsObj) {
                if (sim == null) continue;
                Field dimField = fSimDimension;
                if (dimField == null || !dimField.getDeclaringClass().isInstance(sim)) {
                    dimField = findField(sim.getClass(), "dimension");
                    fSimDimension = dimField;
                }
                Object dimObj = dimField != null ? dimField.get(sim) : null;
                if (dimObj instanceof String && !((String) dimObj).isEmpty()) {
                    out.put((String) dimObj, sim);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static String resolveDimensionKey(World w, Set<String> availableDims) {
        if (w == null || availableDims == null || availableDims.isEmpty()) return null;
        try {
            String keyed = w.getKey().getNamespace() + "/" + w.getKey().getKey();
            if (availableDims.contains(keyed)) return keyed;
        } catch (Throwable ignored) {}
        String byEnv = switch (w.getEnvironment()) {
            case NORMAL -> "minecraft/overworld";
            case NETHER -> "minecraft/the_nether";
            case THE_END -> "minecraft/the_end";
            default -> "minecraft/" + w.getName();
        };
        if (availableDims.contains(byEnv)) return byEnv;
        if (w.getEnvironment() == World.Environment.NORMAL && availableDims.size() == 1) {
            return availableDims.iterator().next();
        }
        return null;
    }

    /** 快速 O(depots) 轻量指纹，用于定时检测铁路变更而无需每次重采样。 */
    static long quickFingerprint(Object sim) {
        if (sim == null) return 0L;
        try {
            long h = 1469598103934665603L;
            h = mix(h, collectionSize(readField(sim, "platforms")));
            h = mix(h, collectionSize(readField(sim, "routes")));
            h = mix(h, collectionSize(readField(sim, "rails")));
            Object deps = readField(sim, "depots");
            h = mix(h, collectionSize(deps));
            if (deps instanceof Iterable<?>) {
                Method mGen = null;
                int c = 0;
                for (Object d : (Iterable<?>) deps) {
                    if (d == null) continue;
                    if (mGen == null) mGen = findMethod(d.getClass(), "getLastGeneratedMillis");
                    if (mGen != null) {
                        Object v = mGen.invoke(d);
                        if (v instanceof Number) h = mix(h, ((Number) v).longValue());
                    }
                    if (++c >= 128) break;
                }
            }
            return h == 0L ? 1L : h;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** 通过 {@code sim.run(...)} 线程安全快照并提取完整真实轨道曲线包（适合在线服务端异步调用）。 */
    static TrackBundle extractViaSimRun(Object sim, long timeoutMs) {
        if (sim == null) return null;
        final SimSnap[] holder = new SimSnap[1];
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            Method runMethod = findMethod(sim.getClass(), "run", Runnable.class);
            if (runMethod == null) {
                return extractDirect(sim);
            }
            Runnable task = () -> {
                try {
                    holder[0] = captureSimSnapshot(sim);
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            };
            runMethod.invoke(sim, task);
            if (!latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS)) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
        return buildBundleFromSnap(holder[0]);
    }

    /** 直接快照并提取（用于非线程化测试环境）。 */
    static TrackBundle extractDirect(Object sim) {
        if (sim == null) return null;
        try {
            return buildBundleFromSnap(captureSimSnapshot(sim));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static SimSnap captureSimSnapshot(Object sim) throws Exception {
        String dim = String.valueOf(readField(sim, "dimension"));
        long fp = quickFingerprint(sim);
        SimSnap snap = new SimSnap(dim, fp);

        // 1. Platforms
        Object platsObj = readField(sim, "platforms");
        if (platsObj instanceof Iterable<?>) {
            for (Object p : (Iterable<?>) platsObj) {
                if (p == null) continue;
                long pid = invokeLong(p, "getId", 0L);
                if (pid == 0L) continue;
                PosKey pk1 = toPosKey(readField(p, "position1"));
                PosKey pk2 = toPosKey(readField(p, "position2"));
                Object midObj = invokeObj(p, "getMidPosition");
                PosKey mid = toPosKey(midObj);
                double mx = mid != null ? mid.x + 0.5 : (pk1 != null && pk2 != null ? (pk1.x + pk2.x) * 0.5 + 0.5 : 0.0);
                double my = mid != null ? mid.y : (pk1 != null && pk2 != null ? (pk1.y + pk2.y) * 0.5 : 64.0);
                double mz = mid != null ? mid.z + 0.5 : (pk1 != null && pk2 != null ? (pk1.z + pk2.z) * 0.5 + 0.5 : 0.0);
                snap.platforms.put(pid, new PlatSnap(pid, pk1, pk2, mx, my, mz));
            }
        }

        // 2. Routes -> collect all valid consecutive hop pairs + route first platform
        Map<Long, Long> routeFirstPlat = new HashMap<>();
        Object routesObj = readField(sim, "routes");
        if (routesObj instanceof Iterable<?>) {
            for (Object r : (Iterable<?>) routesObj) {
                if (r == null) continue;
                long rid = invokeLong(r, "getId", 0L);
                Object rpdsObj = invokeObj(r, "getRoutePlatforms");
                if (!(rpdsObj instanceof List<?>)) continue;
                List<?> rpds = (List<?>) rpdsObj;
                if (rpds.size() < 2) continue;
                List<Long> pids = new ArrayList<>(rpds.size());
                for (Object rpd : rpds) {
                    if (rpd == null) continue;
                    Object plat = invokeObj(rpd, "getPlatform");
                    long pid = plat != null ? invokeLong(plat, "getId", 0L) : readLongField(rpd, "platformId", 0L);
                    if (pid != 0L) pids.add(pid);
                }
                if (pids.size() < 2) continue;
                if (rid != 0L) routeFirstPlat.put(rid, pids.get(0));
                Object cs = invokeObj(r, "getCircularState");
                boolean circular = cs != null && !"NONE".equals(String.valueOf(cs));
                boolean closed = Objects.equals(pids.get(0), pids.get(pids.size() - 1));
                int hopCount = (circular && !closed) ? pids.size() : (pids.size() - 1);
                for (int i = 0; i < hopCount; i++) {
                    long a = pids.get(i);
                    long b = pids.get((i + 1) % pids.size());
                    if (a != 0L && b != 0L && a != b) {
                        String key = a + "->" + b;
                        if (snap.knownHopKeys.add(key)) {
                            snap.routeHopPairs.add(new long[]{a, b});
                        }
                    }
                }
            }
        }

        // 3. Depots -> deep copy PathData lists
        Object depotsObj = readField(sim, "depots");
        if (depotsObj instanceof Iterable<?>) {
            for (Object d : (Iterable<?>) depotsObj) {
                if (d == null) continue;
                Object pathObj = invokeObj(d, "getPath");
                if (!(pathObj instanceof Collection<?>)) continue;
                Collection<?> pc = (Collection<?>) pathObj;
                if (pc.isEmpty()) continue;
                long firstPid = findDepotFirstPlat(d, routeFirstPlat);
                snap.depots.add(new DepotSnap(firstPid, new ArrayList<>(pc)));
            }
        }

        // 4. Rails (copy refs for A* fallback if any route hop wasn't covered by depot paths)
        Object railsObj = readField(sim, "rails");
        if (railsObj instanceof Iterable<?>) {
            for (Object r : (Iterable<?>) railsObj) {
                if (r != null) snap.rails.add(r);
            }
        }
        return snap;
    }

    private static long findDepotFirstPlat(Object depot, Map<Long, Long> routeFirstPlat) {
        try {
            Object routesObj = readField(depot, "routes");
            if (routesObj instanceof Iterable<?>) {
                for (Object r : (Iterable<?>) routesObj) {
                    if (r == null) continue;
                    long rid = invokeLong(r, "getId", 0L);
                    Long fp = routeFirstPlat.get(rid);
                    if (fp != null && fp != 0L) return fp;
                }
            }
            Object idsObj = invokeObj(depot, "getRouteIds");
            if (idsObj instanceof Iterable<?>) {
                for (Object idObj : (Iterable<?>) idsObj) {
                    if (idObj instanceof Number) {
                        Long fp = routeFirstPlat.get(((Number) idObj).longValue());
                        if (fp != null && fp != 0L) return fp;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static TrackBundle buildBundleFromSnap(SimSnap snap) {
        if (snap == null || snap.platforms.isEmpty()) return null;
        Map<String, HopRecord> hops = new LinkedHashMap<>();

        // Pass 1: Authoritative Depot.getPath() extraction
        for (DepotSnap ds : snap.depots) {
            extractDepotPath(ds, snap.platforms, snap.knownHopKeys, hops);
        }

        // Pass 2: Bounded angle-aware A* over complete server rails for any missing hop
        List<long[]> missing = new ArrayList<>();
        for (long[] pair : snap.routeHopPairs) {
            String key = pair[0] + "->" + pair[1];
            if (!hops.containsKey(key)) {
                missing.add(pair);
            }
        }
        if (!missing.isEmpty() && !snap.rails.isEmpty()) {
            Map<PosKey, List<RailSnap>> adj = buildRailAdjacency(snap.rails);
            int[] globalBudget = new int[]{MAX_TOTAL_ASTAR_EXPANSIONS};
            for (long[] pair : missing) {
                if (globalBudget[0] <= 0 || hops.size() >= MAX_HOPS) break;
                PlatSnap pa = snap.platforms.get(pair[0]);
                PlatSnap pb = snap.platforms.get(pair[1]);
                if (pa == null || pb == null || pa.p1 == null || pa.p2 == null || pb.p1 == null || pb.p2 == null) {
                    continue;
                }
                List<double[]> pts = findRailGraphPath(pa.p1, pa.p2, pb.p1, pb.p2, adj, globalBudget);
                if (pts != null && pts.size() >= 2) {
                    hops.put(pair[0] + "->" + pair[1], new HopRecord(pair[0], pair[1], pts));
                }
            }
        }

        if (hops.isEmpty()) return null;
        try {
            byte[] compressed = encodeBundle(hops.values());
            CRC32 crc = new CRC32();
            crc.update(compressed);
            return new TrackBundle(snap.dimension, snap.fingerprint, hops.size(), compressed, (int) crc.getValue());
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void extractDepotPath(
            DepotSnap ds, Map<Long, PlatSnap> platforms, Set<String> knownHops, Map<String, HopRecord> out) {
        List<Object> path = ds.path;
        if (path == null || path.isEmpty()) return;
        List<Integer> stopIdxs = new ArrayList<>();
        List<Long> stopPids = new ArrayList<>();
        List<Integer> stopSeqs = new ArrayList<>();

        for (int i = 0; i < path.size(); i++) {
            Object pd = path.get(i);
            if (pd == null) continue;
            long sid = invokeLong(pd, "getSavedRailBaseId", 0L);
            if (sid == 0L) continue;
            Object rail = invokeObj(pd, "getRail");
            if (rail != null && invokeBool(rail, "isSiding", false)) continue;
            boolean valid = platforms.containsKey(sid) || (rail != null && invokeBool(rail, "isPlatform", false));
            if (valid) {
                stopIdxs.add(i);
                stopPids.add(sid);
                stopSeqs.add((int) invokeLong(pd, "getStopIndex", 0L));
            }
        }
        if (stopIdxs.isEmpty()) return;

        // Leading hop: firstPlatform -> stop[0]
        if (ds.firstPlatformId != 0L && out.size() < MAX_HOPS) {
            long targetPid = stopPids.get(0);
            if (targetPid != 0L && targetPid != ds.firstPlatformId) {
                String hk = ds.firstPlatformId + "->" + targetPid;
                if (!out.containsKey(hk) && (knownHops.isEmpty() || knownHops.contains(hk))) {
                    PlatSnap ps = platforms.get(ds.firstPlatformId);
                    double[] lead = ps != null ? new double[]{ps.midX, ps.midY, ps.midZ} : null;
                    List<double[]> curve = samplePathHop(path, 0, stopIdxs.get(0), lead, false);
                    if (curve != null && curve.size() >= 2) {
                        out.put(hk, new HopRecord(ds.firstPlatformId, targetPid, curve));
                    }
                }
            }
        }

        for (int k = 0; k + 1 < stopIdxs.size() && out.size() < MAX_HOPS; k++) {
            int siA = stopSeqs.get(k);
            int siB = stopSeqs.get(k + 1);
            if (siA > 0 && siB > 0 && siB != siA + 1) continue;
            long pA = stopPids.get(k);
            long pB = stopPids.get(k + 1);
            if (pA == 0L || pB == 0L || pA == pB) continue;
            String hk = pA + "->" + pB;
            if (out.containsKey(hk)) continue;
            if (!knownHops.isEmpty() && !knownHops.contains(hk)) continue;
            List<double[]> curve = samplePathHop(path, stopIdxs.get(k), stopIdxs.get(k + 1), null, true);
            if (curve != null && curve.size() >= 2) {
                out.put(hk, new HopRecord(pA, pB, curve));
            }
        }
    }

    private static List<double[]> samplePathHop(
            List<Object> path, int startIdx, int endIdx, double[] leadingStart, boolean trimStart) {
        List<double[]> raw = new ArrayList<>();
        if (leadingStart != null) {
            appendDedup(raw, leadingStart[0], leadingStart[1], leadingStart[2]);
        }
        Method mLen = null;
        Method mPos = null;
        Method mSid = null;
        for (int idx = startIdx; idx <= endIdx; idx++) {
            Object pd = path.get(idx);
            if (pd == null) continue;
            try {
                if (mLen == null) {
                    mLen = findMethod(pd.getClass(), "getRailLength");
                    mPos = findMethod(pd.getClass(), "getPosition", double.class);
                    mSid = findMethod(pd.getClass(), "getSavedRailBaseId");
                }
                if (mLen == null || mPos == null) continue;
                double len = ((Number) mLen.invoke(pd)).doubleValue();
                if (!Double.isFinite(len) || len <= 0.05 || len > 50000.0) continue;
                long sid = mSid != null ? ((Number) mSid.invoke(pd)).longValue() : 0L;
                double fromD = (idx == startIdx && trimStart && sid != 0L) ? len * 0.5 : 0.0;
                double toD = (idx == endIdx && sid != 0L) ? len * 0.5 : len;
                double span = toD - fromD;
                if (span <= 0.05) {
                    double[] v = readVector(mPos.invoke(pd, toD));
                    if (v != null) appendDedup(raw, v[0], v[1], v[2]);
                    continue;
                }
                int steps = Math.max(1, Math.min(256, (int) Math.ceil(span / CURVE_SAMPLE_STEP)));
                for (int s = 0; s <= steps; s++) {
                    double d = fromD + span * s / steps;
                    double[] v = readVector(mPos.invoke(pd, d));
                    if (v != null) appendDedup(raw, v[0], v[1], v[2]);
                }
            } catch (Throwable ignored) {
            }
        }
        if (raw.size() < 2) return null;
        return clampPolyline(simplifyPolyline(raw, CURVE_SIMPLIFY_EPS), MAX_POINTS_PER_HOP);
    }

    private static Map<PosKey, List<RailSnap>> buildRailAdjacency(List<Object> rails) {
        Map<PosKey, List<RailSnap>> adj = new HashMap<>();
        for (Object r : rails) {
            RailSnap rs = sampleRail(r);
            if (rs == null) continue;
            adj.computeIfAbsent(rs.p1, k -> new ArrayList<>(2)).add(rs);
            adj.computeIfAbsent(rs.p2, k -> new ArrayList<>(2)).add(rs);
        }
        return adj;
    }

    private static RailSnap sampleRail(Object rail) {
        if (rail == null) return null;
        try {
            Object math = readField(rail, "railMath");
            if (math == null) return null;
            double len = invokeDouble(math, "getLength", 0.0);
            if (!Double.isFinite(len) || len <= 0.05 || len > 50000.0) return null;
            Object pos1Obj = readField(rail, "position1");
            Object pos2Obj = readField(rail, "position2");
            PosKey p1 = toPosKey(pos1Obj);
            PosKey p2 = toPosKey(pos2Obj);
            if (p1 == null || p2 == null) return null;

            Class<?> posCls = pos1Obj.getClass();
            Method mAng = findMethod(rail.getClass(), "getStartAngle", posCls);
            Method mSpd = findMethod(rail.getClass(), "getSpeedLimitMetersPerMillisecond", posCls);
            Object a1Obj = mAng != null ? mAng.invoke(rail, pos1Obj) : null;
            Object a2Obj = mAng != null ? mAng.invoke(rail, pos2Obj) : null;
            int a1 = a1Obj instanceof Enum<?> ? ((Enum<?>) a1Obj).ordinal() : -1;
            int a2 = a2Obj instanceof Enum<?> ? ((Enum<?>) a2Obj).ordinal() : -1;
            double sp1Raw = mSpd != null ? ((Number) mSpd.invoke(rail, pos1Obj)).doubleValue() : 0.02;
            double sp2Raw = mSpd != null ? ((Number) mSpd.invoke(rail, pos2Obj)).doubleValue() : 0.02;
            boolean allow12 = Double.isFinite(sp1Raw) && sp1Raw > 0.0;
            boolean allow21 = Double.isFinite(sp2Raw) && sp2Raw > 0.0;
            double sp1Mps = allow12 ? Math.min(100.0, sp1Raw * 1000.0) : 0.0;
            double sp2Mps = allow21 ? Math.min(100.0, sp2Raw * 1000.0) : 0.0;
            boolean turnBack = invokeBool(rail, "canTurnBack", false);
            boolean isSiding = invokeBool(rail, "isSiding", false);

            Method mGetPos = findMethod(math.getClass(), "getPosition", double.class, boolean.class);
            if (mGetPos == null) return null;
            double[] v0 = readVector(mGetPos.invoke(math, 0.0, false));
            double d1 = v0 != null ? Math.hypot(v0[0] - (p1.x + 0.5), v0[2] - (p1.z + 0.5)) : 0.0;
            double d2 = v0 != null ? Math.hypot(v0[0] - (p2.x + 0.5), v0[2] - (p2.z + 0.5)) : 1.0;
            boolean reversed = d2 < d1;

            double step = len <= 40.0 ? 4.0 : CURVE_SAMPLE_STEP;
            int steps = Math.max(2, Math.min(512, (int) Math.ceil(len / step)));
            List<double[]> raw = new ArrayList<>(steps + 1);
            for (int s = 0; s <= steps; s++) {
                double[] v = readVector(mGetPos.invoke(math, len * s / steps, reversed));
                if (v != null) appendDedup(raw, v[0], v[1], v[2]);
            }
            if (raw.size() < 2) return null;
            List<double[]> simp = clampPolyline(simplifyPolyline(raw, RAIL_SIMPLIFY_EPS), MAX_POINTS_PER_RAIL);
            double[][] arr = simp.toArray(new double[0][]);
            return new RailSnap(p1, p2, a1, a2, allow12, allow21, turnBack, isSiding, len, sp1Mps, sp2Mps, arr);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class SearchKey {
        final PosKey pos;
        final int angle;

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
        final double g, f;
        final SearchNode prev;
        final RailSnap rail;
        final boolean forward;

        SearchNode(SearchKey key, double g, double f, SearchNode prev, RailSnap rail, boolean forward) {
            this.key = key;
            this.g = g;
            this.f = f;
            this.prev = prev;
            this.rail = rail;
            this.forward = forward;
        }
    }

    private static List<double[]> findRailGraphPath(
            PosKey a1, PosKey a2, PosKey b1, PosKey b2,
            Map<PosKey, List<RailSnap>> adj, int[] remainingGlobalBudget) {
        int budget = Math.min(MAX_ASTAR_EXPANSIONS_PER_HOP, remainingGlobalBudget[0]);
        if (budget <= 0) return null;
        double gx = (b1.x + b2.x) * 0.5 + 0.5;
        double gy = (b1.y + b2.y) * 0.5;
        double gz = (b1.z + b2.z) * 0.5 + 0.5;
        double sx = (a1.x + a2.x) * 0.5 + 0.5;
        double sy = (a1.y + a2.y) * 0.5;
        double sz = (a1.z + a2.z) * 0.5 + 0.5;
        final double maxSpeed = 85.0;

        PriorityQueue<SearchNode> pq = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        Map<SearchKey, Double> bestG = new HashMap<>();
        for (PosKey sp : new PosKey[]{a1, a2}) {
            SearchKey sk = new SearchKey(sp, -1);
            double h = Math.hypot(sp.x + 0.5 - gx, sp.z + 0.5 - gz) / maxSpeed;
            bestG.put(sk, 0.0);
            pq.add(new SearchNode(sk, 0.0, h, null, null, true));
        }

        SearchNode goal = null;
        int expanded = 0;
        while (!pq.isEmpty() && expanded < budget) {
            SearchNode cur = pq.poll();
            if (cur.g > bestG.getOrDefault(cur.key, Double.POSITIVE_INFINITY) + 1e-6) continue;
            if ((cur.key.pos.equals(b1) || cur.key.pos.equals(b2)) && cur.prev != null) {
                goal = cur;
                break;
            }
            expanded++;
            List<RailSnap> edges = adj.get(cur.key.pos);
            if (edges == null) continue;
            for (RailSnap r : edges) {
                if (r.isSiding) continue;
                boolean fwd;
                PosKey nextPos;
                int startAng, endAng;
                boolean allowed;
                double railSpeed;
                if (cur.key.pos.equals(r.p1)) {
                    fwd = true;
                    nextPos = r.p2;
                    startAng = r.a1;
                    endAng = r.a2;
                    allowed = r.allow12;
                    railSpeed = r.sp1Mps;
                } else if (cur.key.pos.equals(r.p2)) {
                    fwd = false;
                    nextPos = r.p1;
                    startAng = r.a2;
                    endAng = r.a1;
                    allowed = r.allow21;
                    railSpeed = r.sp2Mps;
                } else {
                    continue;
                }
                if (!allowed) continue;
                if (cur.prev == null && (nextPos.equals(a1) || nextPos.equals(a2))) continue;
                double turnPenalty = 0.0;
                if (cur.prev != null) {
                    if (cur.key.angle < 0 || startAng < 0) continue;
                    if (cur.key.angle != startAng) {
                        if (!r.canTurnBack) continue;
                        turnPenalty = 15.0;
                    }
                }
                int nextAng = endAng >= 0 ? ((endAng + 8) & 15) : -1;
                double effSpd = (Double.isFinite(railSpeed) && railSpeed > 1.0) ? Math.min(maxSpeed, railSpeed) : 20.0;
                double ng = cur.g + Math.max(0.5, r.length) / effSpd + turnPenalty;
                SearchKey nk = new SearchKey(nextPos, nextAng);
                if (ng < bestG.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                    bestG.put(nk, ng);
                    double h = Math.hypot(nextPos.x + 0.5 - gx, nextPos.z + 0.5 - gz) / maxSpeed;
                    pq.add(new SearchNode(nk, ng, ng + h, cur, r, fwd));
                }
            }
        }
        remainingGlobalBudget[0] = Math.max(0, remainingGlobalBudget[0] - expanded);
        if (goal == null) return null;

        List<SearchNode> chain = new ArrayList<>();
        for (SearchNode n = goal; n != null && n.rail != null; n = n.prev) chain.add(n);
        Collections.reverse(chain);
        if (chain.isEmpty()) return null;

        List<double[]> raw = new ArrayList<>();
        appendDedup(raw, sx, sy, sz);
        for (SearchNode step : chain) {
            double[][] pts = step.rail.samples;
            if (pts == null || pts.length == 0) continue;
            if (step.forward) {
                for (double[] p : pts) appendDedup(raw, p[0], p[1], p[2]);
            } else {
                for (int k = pts.length - 1; k >= 0; k--) appendDedup(raw, pts[k][0], pts[k][1], pts[k][2]);
            }
        }
        appendDedup(raw, gx, gy, gz);
        if (raw.size() < 2) return null;
        return clampPolyline(simplifyPolyline(raw, CURVE_SIMPLIFY_EPS), MAX_POINTS_PER_HOP);
    }

    static byte[] encodeBundle(Collection<HopRecord> records) throws IOException {
        List<HopRecord> sorted = new ArrayList<>(records);
        sorted.sort(Comparator.comparingLong((HopRecord h) -> h.pA).thenComparingLong(h -> h.pB));
        int count = Math.min(sorted.size(), MAX_HOPS);

        ByteArrayOutputStream rawOut = new ByteArrayOutputStream(Math.max(256, count * 256));
        DataOutputStream dos = new DataOutputStream(rawOut);
        dos.writeInt(BUNDLE_MAGIC);
        dos.writeShort(BUNDLE_VERSION);
        dos.writeInt(count);
        for (int i = 0; i < count; i++) {
            HopRecord h = sorted.get(i);
            List<double[]> pts = clampPolyline(h.points, MAX_POINTS_PER_HOP);
            dos.writeLong(h.pA);
            dos.writeLong(h.pB);
            dos.writeShort(pts.size());
            for (double[] p : pts) {
                dos.writeDouble(p[0]);
                dos.writeDouble(p[1]);
                dos.writeDouble(p[2]);
            }
        }
        dos.flush();
        byte[] raw = rawOut.toByteArray();

        Deflater def = new Deflater(6);
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream comp = new ByteArrayOutputStream(Math.max(256, raw.length / 3));
            byte[] buf = new byte[2048];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n <= 0) break;
                comp.write(buf, 0, n);
            }
            return comp.toByteArray();
        } finally {
            def.end();
        }
    }

    static Map<String, List<double[]>> decodeBundle(byte[] compressed) throws Exception {
        Inflater inf = new Inflater();
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        try {
            inf.setInput(compressed);
            while (!inf.finished() && out.size() < 8 * 1024 * 1024) {
                int n = inf.inflate(buf);
                if (n <= 0) break;
                out.write(buf, 0, n);
            }
        } finally {
            inf.end();
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(out.toByteArray()));
        int magic = in.readInt();
        int ver = in.readUnsignedShort();
        int count = in.readInt();
        if (magic != BUNDLE_MAGIC || ver != BUNDLE_VERSION || count < 0 || count > MAX_HOPS) {
            throw new IOException("Invalid track bundle header");
        }
        Map<String, List<double[]>> map = new LinkedHashMap<>(count);
        for (int i = 0; i < count; i++) {
            long pA = in.readLong();
            long pB = in.readLong();
            int pc = in.readUnsignedShort();
            if (pc < 2 || pc > MAX_POINTS_PER_HOP) throw new IOException("Bad point count: " + pc);
            List<double[]> pts = new ArrayList<>(pc);
            for (int k = 0; k < pc; k++) {
                pts.add(new double[]{in.readDouble(), in.readDouble(), in.readDouble()});
            }
            map.put(pA + "->" + pB, pts);
        }
        return map;
    }

    private static void appendDedup(List<double[]> pts, double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(z)) return;
        double sy = Double.isFinite(y) ? y : 64.0;
        if (!pts.isEmpty()) {
            double[] last = pts.get(pts.size() - 1);
            double dx = x - last[0], dy = sy - last[1], dz = z - last[2];
            if (dx * dx + dy * dy + dz * dz < 0.35 * 0.35) return;
        }
        pts.add(new double[]{x, sy, z});
    }

    private static List<double[]> clampPolyline(List<double[]> pts, int maxPts) {
        if (pts == null || pts.size() <= maxPts || maxPts < 2) {
            return pts == null ? Collections.emptyList() : pts;
        }
        List<double[]> out = new ArrayList<>(maxPts);
        int n = pts.size();
        for (int i = 0; i < maxPts; i++) {
            int idx = (int) Math.round((double) i * (n - 1) / (maxPts - 1));
            out.add(pts.get(idx));
        }
        return out;
    }

    private static List<double[]> simplifyPolyline(List<double[]> pts, double eps) {
        if (pts == null || pts.size() <= 2) return pts == null ? Collections.emptyList() : new ArrayList<>(pts);
        int n = pts.size();
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        dpMark3D(pts, 0, n - 1, eps * eps, keep);
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) if (keep[i]) out.add(pts.get(i));
        return out;
    }

    private static void dpMark3D(List<double[]> pts, int first, int last, double eps2, boolean[] keep) {
        if (last - first <= 1) return;
        double[] a = pts.get(first), b = pts.get(last);
        double dx = b[0] - a[0], dy = b[1] - a[1], dz = b[2] - a[2];
        double len2 = dx * dx + dy * dy + dz * dz;
        double maxD2 = -1.0;
        int best = -1;
        for (int i = first + 1; i < last; i++) {
            double[] p = pts.get(i);
            double d2;
            if (len2 < 1e-8) {
                double ex = p[0] - a[0], ey = p[1] - a[1], ez = p[2] - a[2];
                d2 = ex * ex + ey * ey + ez * ez;
            } else {
                double t = ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy + (p[2] - a[2]) * dz) / len2;
                if (t < 0.0) t = 0.0; else if (t > 1.0) t = 1.0;
                double ex = p[0] - (a[0] + t * dx), ey = p[1] - (a[1] + t * dy), ez = p[2] - (a[2] + t * dz);
                d2 = ex * ex + ey * ey + ez * ez;
            }
            if (d2 > maxD2) { maxD2 = d2; best = i; }
        }
        if (best > first && maxD2 > eps2) {
            keep[best] = true;
            dpMark3D(pts, first, best, eps2, keep);
            dpMark3D(pts, best, last, eps2, keep);
        }
    }

    private static Class<?> loadClassSafe(String name) {
        try { return Class.forName(name); } catch (Throwable ignored) {}
        try {
            if (Bukkit.getServer() != null) {
                return Class.forName(name, false, Bukkit.getServer().getClass().getClassLoader());
            }
        } catch (Throwable ignored) {}
        try {
            ClassLoader ctx = Thread.currentThread().getContextClassLoader();
            if (ctx != null) return Class.forName(name, false, ctx);
        } catch (Throwable ignored) {}
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    private static Object readField(Object o, String name) {
        if (o == null) return null;
        try {
            Field f = findField(o.getClass(), name);
            return f != null ? f.get(o) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long readLongField(Object o, String name, long def) {
        Object v = readField(o, name);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static Object invokeObj(Object o, String name) {
        if (o == null) return null;
        try {
            Method m = findMethod(o.getClass(), name);
            return m != null ? m.invoke(o) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long invokeLong(Object o, String name, long def) {
        Object v = invokeObj(o, name);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static double invokeDouble(Object o, String name, double def) {
        Object v = invokeObj(o, name);
        return v instanceof Number ? ((Number) v).doubleValue() : def;
    }

    private static boolean invokeBool(Object o, String name, boolean def) {
        Object v = invokeObj(o, name);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    private static PosKey toPosKey(Object posObj) {
        if (posObj == null) return null;
        try {
            long x = invokeLong(posObj, "getX", Long.MIN_VALUE);
            long y = invokeLong(posObj, "getY", Long.MIN_VALUE);
            long z = invokeLong(posObj, "getZ", Long.MIN_VALUE);
            if (x == Long.MIN_VALUE || y == Long.MIN_VALUE || z == Long.MIN_VALUE) return null;
            return new PosKey(x, y, z);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static double[] readVector(Object vecObj) {
        if (vecObj == null) return null;
        try {
            Class<?> vc = vecObj.getClass();
            if (vc != cachedVecClass) {
                mVecX = findMethod(vc, "x");
                mVecY = findMethod(vc, "y");
                mVecZ = findMethod(vc, "z");
                fVecX = mVecX == null ? findField(vc, "x") : null;
                fVecY = mVecY == null ? findField(vc, "y") : null;
                fVecZ = mVecZ == null ? findField(vc, "z") : null;
                cachedVecClass = vc;
            }
            double x = Double.NaN, y = Double.NaN, z = Double.NaN;
            if (mVecX != null && mVecZ != null) {
                Object ox = mVecX.invoke(vecObj);
                Object oy = mVecY != null ? mVecY.invoke(vecObj) : null;
                Object oz = mVecZ.invoke(vecObj);
                if (ox instanceof Number) x = ((Number) ox).doubleValue();
                if (oy instanceof Number) y = ((Number) oy).doubleValue();
                if (oz instanceof Number) z = ((Number) oz).doubleValue();
            } else if (fVecX != null && fVecZ != null) {
                Object ox = fVecX.get(vecObj);
                Object oy = fVecY != null ? fVecY.get(vecObj) : null;
                Object oz = fVecZ.get(vecObj);
                if (ox instanceof Number) x = ((Number) ox).doubleValue();
                if (oy instanceof Number) y = ((Number) oy).doubleValue();
                if (oz instanceof Number) z = ((Number) oz).doubleValue();
            }
            if (!Double.isFinite(x) || !Double.isFinite(z)) return null;
            return new double[]{x, Double.isFinite(y) ? y : 64.0, z};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int collectionSize(Object o) {
        return o instanceof Collection<?> ? ((Collection<?>) o).size() : 0;
    }

    private static long mix(long h, long v) {
        return (h ^ v) * 1099511628211L;
    }
}
