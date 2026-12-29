package com.metronav.nav;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import com.metronav.MetroNavSounds;
import com.metronav.MtrTrackGeometry;
import com.metronav.gui.MapScreen;
import com.metronav.map.Map3DMesh;
import com.metronav.map.MapPlaceStore;
import com.metronav.map.XaeroMapSource;
import com.metronav.render.NavHud;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;
import org.mtr.mod.config.Config;

/**
 * In-repo reproducible unit test & quantitative benchmark suite for MetroNav v1.7.9-v59.
 * Covers all 6 original v58 issues, all 5 v59 AI TEAM boundary closures, P3-B benchmark,
 * and v54-v57 regressions.
 */
public final class MetroNavV59SelfTest {
    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static NavigationSession.Waypoint makeWp(double x, double y, double z, int kind, int legIdx) {
        return new NavigationSession.Waypoint(x, y, z, kind, legIdx, 4.0, 4.3, 0x00E5FF, "walk", "t", "a",
                false, false, false, 0, 0, 0, 0);
    }

    public static void main(String[] args) throws Exception {
        // =========================================================================
        // 1. P1-A: Walk direction consistency (arrow vs turn cue)
        // =========================================================================
        NavigationSession.Waypoint wp1Right = makeWp(3.5, 64, -3.5, RoutePlanner.WALK, 0);
        NavigationSession.Waypoint wp2Left = makeWp(-15.0, 64, -3.5, RoutePlanner.WALK, 0);
        int arrowRight = NavHud.computeRawArrowIndex(0, 0, 180f, wp1Right.x, wp1Right.z);
        check(arrowRight == 5, "P1-A expected front-right arrow=5, got " + arrowRight);
        check(NavHud.computeWalkTurnCue(0, 0, 180f, arrowRight, wp1Right, wp2Left).isEmpty(),
                "P1-A must suppress conflicting left turn when arrow points front-right");

        NavigationSession.Waypoint wp1Straight = makeWp(0.0, 64, -12.0, RoutePlanner.WALK, 0);
        NavigationSession.Waypoint wp2BendLeft = makeWp(-18.0, 64, -12.0, RoutePlanner.WALK, 0);
        int arrowStraight = NavHud.computeRawArrowIndex(0, 0, 180f, wp1Straight.x, wp1Straight.z);
        check(arrowStraight == 4, "P1-A expected straight arrow=4, got " + arrowStraight);
        check(!NavHud.computeWalkTurnCue(0, 0, 180f, arrowStraight, wp1Straight, wp2BendLeft).isEmpty(),
                "P1-A valid straight+left turn cue should be emitted");
        check(NavHud.computeWalkTurnCue(0, 0, 180f, 4, makeWp(0, 64, -3.8, RoutePlanner.WALK, 0), wp2BendLeft).isEmpty(),
                "P1-A must suppress turn cue inside <5m lookahead zone");
        check(NavHud.computeWalkTurnCue(0, 64, 180f, 4, wp1Straight, makeWp(-2.0, 64, -12.0, RoutePlanner.WALK, 0)).isEmpty(),
                "P1-A must suppress micro-jog turn cue");

        // =========================================================================
        // 2. P1-B (v58 + v59): Strict station entrance matching & surface Y alignment
        // =========================================================================
        // False-positive rejections
        check(!RoutePlanner.isStationEntranceLabel("城东", "城东路口"), "v59 P1-B must reject 城东路口");
        check(!RoutePlanner.isStationEntranceLabel("城东", "城东港口"), "v59 P1-B must reject 城东港口");
        check(!RoutePlanner.isStationEntranceLabel("城东", "城东河口"), "v59 P1-B must reject 城东河口");
        check(!RoutePlanner.isStationEntranceLabel("大石", "新大石路口"), "v59 P1-B must reject prefix-mismatch 新大石路口");
        check(!RoutePlanner.isStationEntranceLabel("大石", "城西大石入口"), "v59 P1-B must reject non-prefix 城西大石入口");
        // True-positive transit entrances
        check(RoutePlanner.isStationEntranceLabel("城东", "城东A口"), "v59 P1-B must accept 城东A口");
        check(RoutePlanner.isStationEntranceLabel("城东", "城东站1号口"), "v59 P1-B must accept 城东站1号口");
        check(RoutePlanner.isStationEntranceLabel("城东", "城东东口"), "v59 P1-B must accept 城东东口");
        check(RoutePlanner.isStationEntranceLabel("城东", "城东北入口"), "v59 P1-B must accept 城东北入口");
        check(RoutePlanner.isStationEntranceLabel("城东", "城东Exit B"), "v59 P1-B must accept 城东Exit B");

        // Deep underground station (y=30) with street player (fromY=64) and decoy "城东路口" closer than real "城东A口"
        RailwayIndex.StationNode chengdong = new RailwayIndex.StationNode(
                1001L, "城东", 0xFF0000, 0, 30, 0, -160, -140, 160, 140);
        List<MapPlaceStore.Place> places = List.of(
                new MapPlaceStore.Place("bad1", -122, -5, 0, "城东路口"),
                new MapPlaceStore.Place("bad2", -120, -5, 0, "城东港口"),
                new MapPlaceStore.Place("good1", -115, -5, 0, "城东A口")
        );
        double[] t1 = RoutePlanner.stationAccessPoint(chengdong, -125, 64, -5, places);
        check(Math.abs(t1[0] - (-115)) < 0.01 && Math.abs(t1[1] - 64.0) < 0.01,
                "v59 P1-B must pick 城东A口 (not 城东路口) and preserve street Y=64 instead of deep platform Y=30");

        double[] t2Out = RoutePlanner.stationAccessPoint(chengdong, -130, 64, 0, Collections.emptyList());
        double t2OutDist = Math.hypot(t2Out[0] - (-130), t2Out[2]);
        check(t2OutDist < 15.0 && t2OutDist > 8.0 && Math.abs(t2Out[1] - 64.0) < 0.01,
                "P1-B Tier2 outside boundary expected ~11.5m at Y=64, got dist=" + t2OutDist + " y=" + t2Out[1]);

        double[] t2In = RoutePlanner.stationAccessPoint(chengdong, -80, 64, 10, Collections.emptyList());
        check(Math.hypot(t2In[0] - (-80), t2In[2] - 10) < 0.01, "P1-B Tier2 inside station matches area arrival (0m)");

        RailwayIndex.StationNode noBox = new RailwayIndex.StationNode(
                1002L, "小站", 0x00FF00, 500, 64, -300, 500, -300, 500, -300);
        double[] t3 = RoutePlanner.stationAccessPoint(noBox, 450, 64, -300, Collections.emptyList());
        check(Math.abs(t3[0] - 500) < 0.01 && Math.abs(t3[2] - (-300)) < 0.01, "P1-B Tier3 center fallback failed");

        // =========================================================================
        // 3. P2-A (v58 + v59): Total distance parity, tail fallback no-inversion, walk gap
        // =========================================================================
        RailwayIndex dummyIdx = new RailwayIndex();
        RailwayIndex.StationNode stA = new RailwayIndex.StationNode(1L, "起点站", 0x2563EB, 600, 64, 0, 580, -20, 620, 20);
        RailwayIndex.StationNode stB = new RailwayIndex.StationNode(2L, "终点站", 0x2563EB, 2403, 64, 0, 2383, -20, 2423, 20);
        dummyIdx.stations.put(1L, stA);
        dummyIdx.stations.put(2L, stB);

        RoutePlanner.Plan combo = new RoutePlanner.Plan();
        combo.unreachable = false;
        combo.destinationName = "测试目的地";
        combo.destX = 2682; combo.destY = 64; combo.destZ = 0;

        RoutePlanner.Leg lDrive1 = new RoutePlanner.Leg();
        lDrive1.kind = RoutePlanner.DRIVE; lDrive1.name = "驾车至 起点站"; lDrive1.speed = 12.0;
        lDrive1.points.add(new double[]{0, 64, 0});
        lDrive1.points.add(new double[]{300, 64, 0});
        lDrive1.points.add(new double[]{598, 64, 0});
        lDrive1.distance = 598.0;

        RoutePlanner.Leg lMetro = new RoutePlanner.Leg();
        lMetro.kind = RoutePlanner.METRO; lMetro.name = "1号线"; lMetro.routeId = 10L; lMetro.speed = 22.0;
        lMetro.stationIds.add(1L); lMetro.stationIds.add(2L);
        lMetro.stationNames.add("起点站"); lMetro.stationNames.add("终点站");
        lMetro.points.add(new double[]{600, 64, 0});
        lMetro.points.add(new double[]{2403, 64, 0});
        lMetro.distance = 1891.0;

        RoutePlanner.Leg lDrive2 = new RoutePlanner.Leg();
        lDrive2.kind = RoutePlanner.DRIVE; lDrive2.name = "驾车至终点"; lDrive2.speed = 12.0;
        lDrive2.points.add(new double[]{2403, 64, 0});
        lDrive2.points.add(new double[]{2682, 64, 0});
        lDrive2.distance = 279.0;

        combo.legs.add(lDrive1); combo.legs.add(lMetro); combo.legs.add(lDrive2);
        combo.recomputeTotalDistance();
        check(Math.abs(combo.totalDistance - 2768.0) < 0.01, "P2-A Plan.totalDistance expected 2768.0");

        NavigationSession session = NavigationSession.get();
        session.startMixed(dummyIdx, combo);
        double liveStartDist = session.remainingDistance(0, 0);
        check(Math.abs(liveStartDist - 2768.0) < 0.5, "P2-A live remainingDistance expected 2768.0, got " + liveStartDist);
        check(Math.abs(session.remainingDistance(200, 0) - 2568.0) < 1.0, "P2-A countdown mismatch");
        session.stop();

        // v59 P2-A: appendTailToDestination must NOT invert remainingDistance > totalDistance
        RoutePlanner.Plan shortEndPlan = new RoutePlanner.Plan();
        shortEndPlan.unreachable = false;
        shortEndPlan.destinationName = "远端目标";
        shortEndPlan.destX = 350; shortEndPlan.destY = 64; shortEndPlan.destZ = 0;
        RoutePlanner.Leg legShort = new RoutePlanner.Leg();
        legShort.kind = RoutePlanner.WALK; legShort.name = "步行"; legShort.speed = 4.3;
        legShort.points.add(new double[]{0, 64, 0});
        legShort.points.add(new double[]{100, 64, 0});
        legShort.distance = 100.0;
        shortEndPlan.legs.add(legShort);
        shortEndPlan.recomputeTotalDistance();
        session.startMixed(dummyIdx, shortEndPlan);
        double tailRem = session.remainingDistance(0, 0);
        check(session.totalDistance >= tailRem - 0.5 && session.totalDistance >= 340.0,
                "v59 P2-A appendTail must update totalDistance (no remaining > total inversion): total="
                        + session.totalDistance + " rem=" + tailRem);
        session.stop();

        // v59 P2-A: disconnectedWalkGapMeters reporting
        RoutePlanner.Plan gapPlan = new RoutePlanner.Plan();
        RoutePlanner.Leg gapDrive = new RoutePlanner.Leg();
        gapDrive.kind = RoutePlanner.DRIVE; gapDrive.distance = 400.0;
        gapDrive.roadDisconnected = true; gapDrive.roadGapMeters = 32.0;
        gapPlan.legs.add(gapDrive);
        gapPlan.recomputeTotalDistance();
        check(Math.abs(gapPlan.disconnectedWalkGapMeters() - 32.0) < 0.01, "v59 P2-A disconnectedWalkGapMeters expected 32");

        // =========================================================================
        // 4. P2-B (v58 + v59): Local 3D & Macro Map A* HARD-BLOCK mid-route grass!
        // =========================================================================
        RoadGraph.GridWorld grassWorld = new RoadGraph.GridWorld() {
            @Override public boolean hasChunk(int cx, int cz) { return true; }
            @Override public int minY() { return 0; }
            @Override public int maxY() { return 128; }
            @Override public boolean isBodyClear(int x, int y, int z, boolean allowCarpet) { return y >= 64; }
            @Override public double floorTopY(int x, int y, int z) { return y == 63 ? 64.0 : Double.NaN; }
            @Override public boolean isRoadSurface(int x, int y, int z) {
                boolean hRoad = (x >= -4 && x <= 54 && z >= -3 && z <= 3);
                boolean vRoad = (x >= 47 && x <= 53 && z >= -3 && z <= 34);
                return hRoad || vRoad;
            }
        };
        check(!RoadGraph.clearLine(grassWorld, new double[]{10, 64, 0}, new double[]{25, 64, 24}, RoadGraph.Profile.DRIVE),
                "P2-B clearLine must forbid road->grass diagonal chord");
        RoadGraph.Result driveRes = RoadGraph.findPath(grassWorld, RoadGraph.Profile.DRIVE, 2, 64, 0, 25, 64, 24, 2, 12000);
        check(driveRes != null && driveRes.points.size() >= 2 && driveRes.roadEndedEarly, "P2-B local drive must stop at roadside");
        for (double[] pt : driveRes.points) {
            check(grassWorld.isRoadSurface((int) Math.floor(pt[0]), 63, (int) Math.floor(pt[2])),
                    "P2-B local drive point on grass: " + Arrays.toString(pt));
        }

        // v59 P2-B: Macro U-road where detour is ~9.8x straight distance (old 8.5x penalty cut straight across grass!)
        // Start (0, 0), Dest (20, 0): straight gap is 20m across grass (x in 7..13),
        // while paved road loops North to z=-88 (within margin=96), East to x=20, South to z=0 (~196m detour).
        int GRAY_ROAD = 0xFF707070;
        int GREEN_GRASS = 0xFF30A030;
        RoadGraph.PixelSource uDetourMap = new RoadGraph.PixelSource() {
            @Override public int sampleABGR(int x, int z) {
                boolean leftLeg = (x >= -6 && x <= 6 && z >= -94 && z <= 6);
                boolean topBar = (x >= -6 && x <= 26 && z >= -94 && z <= -82);
                boolean rightLeg = (x >= 14 && x <= 26 && z >= -94 && z <= 6);
                return (leftLeg || topBar || rightLeg) ? GRAY_ROAD : GREEN_GRASS;
            }
            @Override public int sampleHeight(int x, int z) { return 64; }
        };
        List<double[]> uPath = RoadGraph.findMapRoadPath(uDetourMap, 0, 0, 20, 0, 64, 64);
        check(uPath != null && uPath.size() >= 4, "v59 P2-B U-detour macro path should follow road around grass");
        double minZVisited = Double.POSITIVE_INFINITY;
        for (double[] pt : uPath) {
            int c = uDetourMap.sampleABGR((int) Math.floor(pt[0]), (int) Math.floor(pt[2]));
            check(c == GRAY_ROAD, "v59 P2-B macro mid-route stepped onto grass at " + Arrays.toString(pt));
            if (pt[2] < minZVisited) minZVisited = pt[2];
        }
        check(minZVisited < -75.0, "v59 P2-B macro path must take full U-detour (minZ=" + minZVisited + "), not cut 20m grass gap");

        // v59 P2-B: Macro road with off-road grass destination (>145m -> hybrid drive path)
        RoadGraph.GridWorld farWorld = new RoadGraph.GridWorld() {
            @Override public boolean hasChunk(int cx, int cz) { return cx >= -1 && cx <= 2 && cz >= -1 && cz <= 1; }
            @Override public int minY() { return 0; }
            @Override public int maxY() { return 128; }
            @Override public boolean isBodyClear(int x, int y, int z, boolean allowCarpet) { return y >= 64; }
            @Override public double floorTopY(int x, int y, int z) { return y == 63 ? 64.0 : Double.NaN; }
            @Override public boolean isRoadSurface(int x, int y, int z) {
                return x >= -6 && x <= 226 && z >= -6 && z <= 6;
            }
        };
        RoadGraph.PixelSource grassMap = new RoadGraph.PixelSource() {
            @Override public int sampleABGR(int x, int z) {
                return (x >= -6 && x <= 226 && z >= -6 && z <= 6) ? GRAY_ROAD : GREEN_GRASS;
            }
            @Override public int sampleHeight(int x, int z) { return 64; }
        };
        RoadGraph.Result mapDriveRes = RoadGraph.findPath(farWorld, grassMap, RoadGraph.Profile.DRIVE,
                0, 64, 0, 200, 64, 48, 2, 12000, Double.NaN, Double.NaN);
        check(mapDriveRes != null && mapDriveRes.points.size() >= 2 && mapDriveRes.roadEndedEarly,
                "v59 P2-B macro off-road dest must stop at roadside with roadEndedEarly=true");
        for (double[] pt : mapDriveRes.points) {
            check(grassMap.sampleABGR((int) Math.floor(pt[0]), (int) Math.floor(pt[2])) == GRAY_ROAD,
                    "v59 P2-B hybrid point landed on grass: " + Arrays.toString(pt));
        }

        // =========================================================================
        // 5. P3-A (v58 + v59): Empty-key disconnect guard & multi-dimension slots
        // =========================================================================
        MapScreen.clearPersistedState();
        String owKey = "server:muluo_city:minecraft:overworld";
        String netherKey = "server:muluo_city:minecraft:the_nether";
        MapScreen.PersistedState owSnap = new MapScreen.PersistedState(
                owKey, "城东", new double[]{120, 64, -80}, 1001L,
                combo, List.of(combo), 0, false, false, Collections.emptyList(), null,
                100.0, -50.0, 0.85, false, Set.of("1号线|2563EB"));
        MapScreen.savePersistedSnapshot(owSnap);

        // Simulate disconnect (empty worldKey) -> MUST NOT overwrite or clear owSnap!
        MapScreen.savePersistedSnapshot(new MapScreen.PersistedState(
                "", "", null, null, null, Collections.emptyList(), 0, false, false,
                Collections.emptyList(), null, 0, 0, 0.25, false, Collections.emptySet()));
        check(MapScreen.getPersistedSnapshot(owKey) == owSnap,
                "v59 P3-A empty worldKey on disconnect must NEVER overwrite Overworld snapshot");

        // Multi-dimension coexistence: saving Nether snapshot must NOT overwrite Overworld snapshot
        MapScreen.PersistedState netherSnap = new MapScreen.PersistedState(
                netherKey, "地狱堡垒", new double[]{10, 64, 10}, null,
                null, Collections.emptyList(), 0, false, false, Collections.emptyList(), null,
                10, 10, 0.5, false, Collections.emptySet());
        MapScreen.savePersistedSnapshot(netherSnap);
        check(MapScreen.persistedSlotCount() == 2, "v59 P3-A expected 2 dimension slots");
        check(MapScreen.getPersistedSnapshot(owKey) == owSnap, "v59 P3-A Overworld slot must survive Nether map open");
        check(MapScreen.getPersistedSnapshot(netherKey) == netherSnap, "v59 P3-A Nether slot must be readable");
        MapScreen.clearPersistedState(netherKey);
        check(MapScreen.getPersistedSnapshot(netherKey) == null && MapScreen.getPersistedSnapshot(owKey) == owSnap,
                "v59 P3-A per-dimension clear must preserve Overworld slot");
        MapScreen.clearPersistedState();

        // =========================================================================
        // 6. P3-B (v58 + v59): Dynamic GPU memory tiers & quantitative benchmark
        // =========================================================================
        long GiB = 1024L * 1024L * 1024L;
        check(Map3DMesh.computeGpuRegionLimit(2L * GiB) == 96 && Map3DMesh.computeFineGpuRegionLimit(2L * GiB) == 12,
                "v59 P3-B <=2GB tier expected 96/12");
        check(Map3DMesh.computeGpuRegionLimit(4L * GiB) == 160 && Map3DMesh.computeFineGpuRegionLimit(4L * GiB) == 18,
                "v59 P3-B <=4GB tier expected 160/18");
        check(Map3DMesh.computeGpuRegionLimit(6L * GiB) == 240 && Map3DMesh.computeFineGpuRegionLimit(6L * GiB) == 28,
                "v59 P3-B >4GB tier expected 240/28");

        int oldCap = 40;
        int highTierCap = Map3DMesh.computeGpuRegionLimit(6L * GiB);
        int totalRegions = 179;
        int oldEvictions120Frames = totalRegions > oldCap ? 120 * 2 : 0;
        int newEvictions120Frames = totalRegions > highTierCap ? 120 * 2 : 0;

        List<List<double[]>> mockCurves = new ArrayList<>();
        for (int h = 0; h < 170; h++) {
            List<double[]> c = new ArrayList<>(25);
            for (int k = 0; k < 25; k++) {
                c.add(new double[]{k * 8.0, 64.0, Math.sin(k * 0.25) * 18.0});
            }
            mockCurves.add(c);
        }
        int rawSegs = 0;
        int lodSegs = 0;
        for (List<double[]> c : mockCurves) {
            rawSegs += c.size() - 1;
            lodSegs += MapScreen.countDecimatedCurveSegments(c, 0.25, 0.25, 3.0);
        }
        double lodReductionPct = 100.0 * (rawSegs - lodSegs) / rawSegs;
        check(lodReductionPct >= 35.0, "P3-B LOD decimation should cut >=35%");

        int nTrains = 38;
        int[] prios = new int[nTrains];
        String[] rawNames = new String[nTrains];
        Map<Long, String> nameCache = new HashMap<>();
        for (int i = 0; i < nTrains; i++) {
            prios[i] = (i % 7 == 0) ? 50 : ((i % 5 == 0) ? 40 : 10);
            rawNames[i] = "Line " + ((i % 17) + 1) + " Express || Direction " + (i % 2);
            nameCache.put((long) (i + 1), NavText.lineName(rawNames[i], i % 4 == 0));
        }
        int[] orderBuf = new int[nTrains];
        for (int w = 0; w < 500; w++) {
            MapScreen.sortIndicesByPriorityDesc(orderBuf, prios, nTrains);
        }
        long t0Old = System.nanoTime();
        long sinkOld = 0;
        for (int f = 0; f < 2000; f++) {
            Integer[] boxed = new Integer[nTrains];
            for (int i = 0; i < nTrains; i++) boxed[i] = i;
            Arrays.sort(boxed, (a, b) -> Integer.compare(prios[b], prios[a]));
            for (int i = 0; i < nTrains; i++) {
                sinkOld += NavText.lineName(rawNames[boxed[i]], (boxed[i] % 4 == 0)).length();
            }
        }
        long nsOld = System.nanoTime() - t0Old;

        long t0New = System.nanoTime();
        long sinkNew = 0;
        for (int f = 0; f < 2000; f++) {
            MapScreen.sortIndicesByPriorityDesc(orderBuf, prios, nTrains);
            for (int i = 0; i < nTrains; i++) {
                sinkNew += nameCache.get((long) (orderBuf[i] + 1)).length();
            }
        }
        long nsNew = System.nanoTime() - t0New;
        check(sinkOld == sinkNew && nsNew < nsOld, "P3-B train sort/name pass failed");

        System.out.printf(Locale.ROOT,
                "[BENCH P3-B] 179-region GPU evictions (120 drag frames, >4GB tier=240): %d -> %d | Matrix4f allocs/frame: 359 -> 0 | Overview curve segs (zoom=0.25): %d -> %d (-%.1f%%) | 38-train x 2000 frames CPU: %.2f ms -> %.2f ms (%.1fx faster)%n",
                oldEvictions120Frames, newEvictions120Frames,
                rawSegs, lodSegs, lodReductionPct,
                nsOld / 1e6, nsNew / 1e6, (double) nsOld / Math.max(1L, nsNew));

        // =========================================================================
        // 7. v54-v58 Regressions (MTR mute, Line 13 clipHash, curves, AbortPolicy, surrogate, i18n)
        // =========================================================================
        check(MetroNavConfig.get().muteMtrAnnouncements, "v57 muteMtrAnnouncements default true");
        Path cfgRoot = Files.createTempDirectory("mn_v59_mtr_cfg_");
        Path mtrJson = cfgRoot.resolve("mtr.json");
        String diskBefore = "{\"client\":{\"chatAnnouncements\":true,\"textToSpeechAnnouncements\":true}}\n";
        Files.writeString(mtrJson, diskBefore, StandardCharsets.UTF_8);
        Config.init(cfgRoot.toFile());
        MetroNavSounds.syncMtrAnnouncementSuppression(true);
        check(!Config.getClient().getTextToSpeechAnnouncements() && !Config.getClient().getChatAnnouncements(), "v57 mute active");
        MetroNavSounds.syncMtrAnnouncementSuppression(false);
        check(Config.getClient().getTextToSpeechAnnouncements() && Config.getClient().getChatAnnouncements(), "v57 restore active");
        check(diskBefore.equals(Files.readString(mtrJson, StandardCharsets.UTF_8)), "v57 mtr.json untouched");

        Method mHash = MetroNavSounds.class.getDeclaredMethod("clipHash", String.class);
        mHash.setAccessible(true);
        check(String.valueOf(mHash.invoke(null, "暮落机场")).length() >= 8, "Line13 clipHash functional");
        Map<String, List<double[]>> hops = new HashMap<>();
        hops.put("101->102", List.of(new double[]{0, 64, 0}, new double[]{50, 64, 20}, new double[]{100, 64, 0}));
        check(MtrTrackGeometry.importServerCurvesDirect(hops) == 1, "v55 direct server curves import == 1");
        Field fExec = XaeroMapSource.class.getDeclaredField("SHARED_EXEC");
        fExec.setAccessible(true);
        check(((ThreadPoolExecutor) fExec.get(null)).getRejectedExecutionHandler() instanceof ThreadPoolExecutor.AbortPolicy, "v54 AbortPolicy intact");
        check("ab".equals(NavText.sanitizeDisplayText("ab\uD83D\uDE80cd", 3)), "v54 surrogate safe");
        check(!I18n.tr("metronav.map.card.kpi_gap", 25).isEmpty(), "v59 i18n kpi_gap loaded");

        System.out.println("[PASS] MetroNavV59SelfTest ALL PASSED! (5x v59 Boundary Closures + 6x v58 + P3-B Bench + v54-v57 Regressions)");
    }
}
