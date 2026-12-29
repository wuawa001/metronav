package com.metronav.nav;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

public final class WalkPlanner {
    private WalkPlanner() {}

    /** Surface height at (x, z): topmost non-air block + 1; water surface when water on top. */
    public static double surfaceY(ClientLevel level, double x, double z, double fallback) {
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        if (!level.getChunkSource().hasChunk(bx >> 4, bz >> 4)) {
            return fallback;
        }
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int y = maxY; y >= minY; y--) {
            pos.set(bx, y, bz);
            BlockState s = level.getBlockState(pos);
            if (s.isAir()) {
                continue;
            }
            if (s.is(Blocks.WATER)) {
                return y + 0.6;
            }
            return y + 1.0;
        }
        return fallback;
    }

    /** 上一次 {@link #path} 有没有用上自动路网（没用到就是直线兜底）。 */
    private static RoadGraph.Result lastRoad;
    /** 上一次 {@link #drivePath} 是否在道路尽头/无道路处断开（未拉斜线穿草地）。 */
    private static boolean lastDriveDisconnected;
    /** 上一次 {@link #drivePath} 道路终点距实际目标点的剩余水平距离（米）。 */
    private static double lastDriveGapMeters;

    /** Cap on straight-line fallback waypoints so ultra-far coordinates (up to 30M blocks) never freeze (R5). */
    public static final int MAX_STRAIGHT_WAYPOINTS = 512;
    private static final double MAX_ROAD_GRAPH_DIST = 8000.0;

    /**
     * 从 A 到 B 的步行路径：先用自动识别的路网找一条真的能走的路（绕开墙、绕开水），
     * 找不到就退回直线。两种情况下的点都是「每隔约 12 格 + 终点」（超远距离按上限等距抽稀）。
     */
    public static List<double[]> path(ClientLevel level, double ax, double ay, double az,
                                      double bx, double by, double bz) {
        if (Math.hypot(bx - ax, bz - az) > MAX_ROAD_GRAPH_DIST) {
            lastRoad = null;
            return straightPath(level, ax, ay, az, bx, by, bz);
        }
        lastRoad = RoadGraph.findPath(level, RoadGraph.Profile.WALK, ax, ay, az, bx, by, bz);
        if (lastRoad != null) {
            return lastRoad.points;
        }
        return straightPath(level, ax, ay, az, bx, by, bz);
    }

    /**
     * 驾车车道导航路径：优先按 3×3 宽幅铺装道路剖面（{@link RoadGraph.Profile#DRIVE}）寻路，
     * 窄路/小区出入口无法满足 3 格宽时自动回退到步行避障剖面，再不行才直线兜底。
     */
    public static List<double[]> drivePath(ClientLevel level, double ax, double ay, double az,
                                           double bx, double by, double bz) {
        return drivePath(level, ax, ay, az, bx, by, bz, Double.NaN, Double.NaN);
    }

    public static List<double[]> drivePath(ClientLevel level, double ax, double ay, double az,
                                           double bx, double by, double bz, double headingX, double headingZ) {
        lastDriveDisconnected = false;
        lastDriveGapMeters = 0.0;
        double straight = Math.hypot(bx - ax, bz - az);
        if (straight > MAX_ROAD_GRAPH_DIST) {
            lastRoad = null;
            lastDriveDisconnected = true;
            lastDriveGapMeters = straight;
            return new ArrayList<>();
        }
        lastRoad = RoadGraph.findPath(level, RoadGraph.Profile.DRIVE, ax, ay, az, bx, by, bz, headingX, headingZ);
        if (lastRoad != null && lastRoad.points != null && lastRoad.points.size() >= 2) {
            double[] tail = lastRoad.points.get(lastRoad.points.size() - 1);
            double gap = Math.hypot(bx - tail[0], bz - tail[2]);
            if (lastRoad.roadEndedEarly || gap > 6.0) {
                lastDriveDisconnected = true;
                lastDriveGapMeters = gap;
            }
            return lastRoad.points;
        }
        // 驾车模式下无连通道路时不再拉斜线穿草地/绿化带，而是明确断开并提示下车步行
        lastRoad = null;
        lastDriveDisconnected = true;
        lastDriveGapMeters = straight;
        return new ArrayList<>();
    }

    /** 上一次 drivePath() 是否因无连通道路或终点位于草地/非路面而在路边断开。 */
    public static boolean lastDriveDisconnected() {
        return lastDriveDisconnected;
    }

    /** 上一次 drivePath() 道路尽头距目标点的水平距离（米）。 */
    public static double lastDriveGapMeters() {
        return lastDriveGapMeters;
    }

    /** 上一次 path() 的路网结果；null = 走的直线兜底。 */
    public static RoadGraph.Result lastRoad() {
        return lastRoad;
    }

    /** 两点一线（路网算不出来时兜底），航点数量上限 MAX_STRAIGHT_WAYPOINTS (R5)。 */
    public static List<double[]> straightPath(ClientLevel level, double ax, double ay, double az,
                                              double bx, double by, double bz) {
        List<double[]> pts = new ArrayList<>();
        double dx = bx - ax;
        double dz = bz - az;
        double dist = Math.sqrt(dx * dx + dz * dz);
        if (!Double.isFinite(dist) || dist < 0.5) {
            pts.add(new double[]{bx, by, bz});
            return pts;
        }
        double step = Math.max(12.0, dist / MAX_STRAIGHT_WAYPOINTS);
        int n = Math.max(1, Math.min(MAX_STRAIGHT_WAYPOINTS, (int) Math.ceil(dist / step)));
        for (int i = 0; i <= n; i++) {
            double t = (double) i / n;
            double x = ax + dx * t;
            double z = az + dz * t;
            double interpY = ay + (by - ay) * t;
            // 直线兜底时不要从天顶扫 surfaceY，否则遇到建筑会把路点抬到几十格高的房顶上
            double y = level != null
                    ? RoadGraph.standY(level, (int) Math.floor(x), (int) Math.floor(z), interpY, 2)
                    : Double.NaN;
            if (Double.isNaN(y) || y - interpY > 3.0 || interpY - y > 4.0) {
                y = interpY;
            }
            if (pts.isEmpty()) {
                pts.add(new double[]{ax, ay, az});
            }
            double[] last = pts.get(pts.size() - 1);
            if (Math.hypot(x - last[0], z - last[2]) >= 3.0) {
                pts.add(new double[]{x, y, z});
            }
        }
        double[] lp = pts.get(pts.size() - 1);
        if (Math.hypot(bx - lp[0], bz - lp[2]) > 0.5) {
            pts.add(new double[]{bx, by, bz});
        }
        return pts;
    }

    public static double pathLength(List<double[]> pts) {
        double d = 0;
        for (int i = 0; i + 1 < pts.size(); i++) {
            double[] a = pts.get(i);
            double[] b = pts.get(i + 1);
            d += Math.sqrt((b[0] - a[0]) * (b[0] - a[0]) + (b[1] - a[1]) * (b[1] - a[1]) + (b[2] - a[2]) * (b[2] - a[2]));
        }
        return d;
    }
}
