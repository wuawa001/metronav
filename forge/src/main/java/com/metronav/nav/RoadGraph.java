package com.metronav.nav;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import com.metronav.map.MapCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * 基于真实方块碰撞箱的自动避障寻路引擎。
 *
 * <p>直接读取客户端已加载区块的方块碰撞箱与流体状态：
 * <ul>
 *   <li>支持短距离 1 格精确寻路、中远距离 2 格步长 + 全中间格防穿墙校验；</li>
 *   <li>识别真实碰撞箱：允许穿过草/花/地毯/铁轨/告示牌/火把，自动避开建筑墙体、围栏(1.5格高)、水/岩浆与危险方块；</li>
 *   <li>带贴墙代价惩罚，宽阔道路自动居中、远离墙角；</li>
 *   <li>节点键包含高度层，支持立交桥、隧道与多层车站；</li>
 *   <li>当终点超出已加载区块或位于封闭建筑内部时，返回已加载区域内最接近终点的无障碍路径（{@link Result#partial}），
 *       供导航会话在移动加载新区块后无缝续算。</li>
 * </ul>
 */
public final class RoadGraph {

    /** 抽象方块世界查询接口，便于无 MC 运行时直接做自动化避障单测。 */
    interface GridWorld {
        boolean hasChunk(int cx, int cz);
        int minY();
        int maxY();
        /** (x, y, z) 是否可作为人物身体/头部空间穿过（allowCarpet=true 允许脚下薄地毯/单层雪）。 */
        boolean isBodyClear(int x, int y, int z, boolean allowCarpet);
        /** (x, y, z) 作为脚下支撑面时的站立顶面 Y；不可站立（空气、流体、围栏、危险方块）返回 NaN。 */
        double floorTopY(int x, int y, int z);
        /** (x, y, z) 是否属于铺装路面（混凝土/沥青/石砖/碎石等），驾车模式优先走铺装道路。 */
        default boolean isRoadSurface(int x, int y, int z) {
            return true;
        }
        /** 已加载区块中 (x, z) 的地表高程提示（用于自然山地目标点吸附，未知返回 NaN）。 */
        default double surfaceHintY(int x, int z) {
            return Double.NaN;
        }
    }

    /** 抽象远景地图颜色+高度查询接口（对接 MapCache Xaero 缓存，用于超出已加载区块的跨城沿路寻路与避障）。 */
    interface PixelSource {
        int sampleABGR(int x, int z);

        default int sampleHeight(int x, int z) {
            return Integer.MIN_VALUE;
        }
    }

    private static final class ClientLevelWorld implements GridWorld {
        private final ClientLevel level;
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private final int minY;
        private final int maxY;
        private final Map<Long, Boolean> chunkCache = new HashMap<>();

        ClientLevelWorld(ClientLevel level) {
            this.level = level;
            this.minY = level.getMinBuildHeight();
            this.maxY = level.getMaxBuildHeight() - 1;
        }

        @Override
        public boolean hasChunk(int cx, int cz) {
            long k = ((long) cx << 32) ^ (cz & 0xffffffffL);
            Boolean cached = chunkCache.get(k);
            if (cached != null) {
                return cached;
            }
            boolean loaded = level.getChunkSource().hasChunk(cx, cz);
            chunkCache.put(k, loaded);
            return loaded;
        }

        @Override
        public int minY() {
            return minY;
        }

        @Override
        public int maxY() {
            return maxY;
        }

        @Override
        public boolean isBodyClear(int x, int y, int z, boolean allowCarpet) {
            if (y < minY || y > maxY) {
                return false;
            }
            pos.set(x, y, z);
            BlockState s = level.getBlockState(pos);
            if (s.isAir()) {
                return true;
            }
            if (!s.getFluidState().isEmpty() || isHazard(s)) {
                return false;
            }
            VoxelShape shape = s.getCollisionShape(level, pos);
            if (shape.isEmpty()) {
                return true;
            }
            return allowCarpet && shape.max(Direction.Axis.Y) <= 0.16;
        }

        @Override
        public double floorTopY(int x, int y, int z) {
            if (y < minY || y > maxY) {
                return Double.NaN;
            }
            pos.set(x, y, z);
            BlockState s = level.getBlockState(pos);
            if (s.isAir() || !s.getFluidState().isEmpty() || isHazard(s)) {
                return Double.NaN;
            }
            VoxelShape shape = s.getCollisionShape(level, pos);
            if (shape.isEmpty()) {
                return Double.NaN;
            }
            double top = shape.max(Direction.Axis.Y);
            // 排除薄地毯(<0.25)以及围栏/墙/栅栏门(1.5 > 1.05)
            if (top < 0.25 || top > 1.05) {
                return Double.NaN;
            }
            return y + top;
        }

        @Override
        public boolean isRoadSurface(int x, int y, int z) {
            if (y < minY || y > maxY) {
                return false;
            }
            pos.set(x, y, z);
            BlockState s = level.getBlockState(pos);
            if (s.isAir()) {
                return false;
            }
            String id = s.getBlock().getDescriptionId();
            return id.contains("concrete")
                    || id.contains("asphalt")
                    || id.contains("road")
                    || id.contains("pavement")
                    || id.contains("stone")
                    || id.contains("deepslate")
                    || id.contains("blackstone")
                    || id.contains("andesite")
                    || id.contains("diorite")
                    || id.contains("granite")
                    || id.contains("tuff")
                    || id.contains("calcite")
                    || id.contains("terracotta")
                    || id.contains("brick")
                    || id.contains("gravel")
                    || id.contains("quartz")
                    || id.contains("basalt")
                    || id.contains("wool")
                    || id.contains("path")
                    || id.contains("sandstone")
                    || id.contains("cobble")
                    || id.contains("slab")
                    || id.contains("smooth")
                    || id.contains("polished")
                    || id.contains("planks")
                    || id.contains("clay")
                    || id.contains("mud")
                    || id.contains("tile")
                    || id.contains("marble")
                    || id.contains("highway")
                    || id.contains("lane")
                    || id.contains("stripe")
                    || id.contains("crosswalk")
                    || id.contains("curb")
                    || id.contains("sidewalk")
                    || id.contains("obsidian")
                    || id.contains("coal_block");
        }

        @Override
        public double surfaceHintY(int x, int z) {
            if (!hasChunk(x >> 4, z >> 4)) {
                return Double.NaN;
            }
            return WalkPlanner.surfaceY(level, x + 0.5, z + 0.5, Double.NaN);
        }

        private static boolean isHazard(BlockState s) {
            return s.is(Blocks.LAVA)
                    || s.is(Blocks.WATER)
                    || s.is(Blocks.FIRE)
                    || s.is(Blocks.SOUL_FIRE)
                    || s.is(Blocks.CACTUS)
                    || s.is(Blocks.MAGMA_BLOCK)
                    || s.is(Blocks.CAMPFIRE)
                    || s.is(Blocks.SOUL_CAMPFIRE)
                    || s.is(Blocks.SWEET_BERRY_BUSH)
                    || s.is(Blocks.COBWEB)
                    || s.is(Blocks.POWDER_SNOW);
        }
    }

    /** 通行剖面。 */
    public static final class Profile {
        public final boolean vehicle;
        /** 需要的宽度（格）：1=人，3=车。 */
        public final int width;
        /** 需要的高度（格）：2=人，3=车。 */
        public final int height;
        /** 能上的台阶。 */
        public final double stepUp;
        /** 能下的落差，超过就算跳崖/翻车。 */
        public final double stepDown;

        private Profile(boolean vehicle, int width, int height, double stepUp, double stepDown) {
            this.vehicle = vehicle;
            this.width = width;
            this.height = height;
            this.stepUp = stepUp;
            this.stepDown = stepDown;
        }

        public static final Profile WALK = new Profile(false, 1, 2, 1.0, 4.0);
        public static final Profile DRIVE = new Profile(true, 3, 3, 1.0, 1.5);
    }

    /** 车道级实时导航分析结果。 */
    public static final class LaneInfo {
        public static final int TURN_STRAIGHT = 0;
        public static final int TURN_LEFT = 1;
        public static final int TURN_RIGHT = 2;
        public static final int TURN_UTURN = 3;
        public static final int TURN_ARRIVE = 4;

        public static final int ARROW_LEFT = 1;
        public static final int ARROW_STRAIGHT = 2;
        public static final int ARROW_RIGHT = 4;
        public static final int ARROW_UTURN = 8;

        /** 识别到的总车道数（1~4）。 */
        public final int laneCount;
        /** 当前所在车道下标（0=最左，laneCount-1=最右）。 */
        public final int currentLane;
        /** 每条车道的指示箭头位掩码（ARROW_* 组合）。 */
        public final int[] laneArrows;
        /** 推荐车道位掩码（bit i 为 1 表示第 i 车道推荐）。 */
        public final int recommendedMask;
        /** 实测可通行路面宽度（格）。 */
        public final int roadWidth;
        /** 前方转向类型（TURN_*）。 */
        public final int upcomingTurn;
        /** 距前方转向/目的地距离（米）。 */
        public final double turnDistance;
        /** 是否已在推荐车道内。 */
        public final boolean inRecommendedLane;
        /** 简明中文车道引导提示。 */
        public final String hint;

        LaneInfo(int laneCount, int currentLane, int[] laneArrows, int recommendedMask,
                 int roadWidth, int upcomingTurn, double turnDistance, String hint) {
            this.laneCount = laneCount;
            this.currentLane = currentLane;
            this.laneArrows = laneArrows;
            this.recommendedMask = recommendedMask;
            this.roadWidth = roadWidth;
            this.upcomingTurn = upcomingTurn;
            this.turnDistance = turnDistance;
            this.inRecommendedLane = (recommendedMask & (1 << currentLane)) != 0;
            this.hint = hint;
        }
    }

    /** 一次查询的结果。 */
    public static final class Result {
        /** 化简 + 重采样后的点（首点=起点，末点=终点，拐点一定保留）。 */
        public final List<double[]> points;
        /** A* 原始折线长度。 */
        public final double rawLength;
        public final int visited;
        public final int spacing;
        /** 用了哪个剖面。 */
        public final boolean vehicle;
        /** 是否因终点超出已加载区块或封闭在建筑内而仅完成前沿避障段（需后续续算）。 */
        public final boolean partial;
        /** 驾车模式下是否因终点位于草地/非道路区域而在路边提前断开（严禁拉斜线穿草地）。 */
        public final boolean roadEndedEarly;

        Result(List<double[]> points, double rawLength, int visited, int spacing, boolean vehicle) {
            this(points, rawLength, visited, spacing, vehicle, false, false);
        }

        Result(List<double[]> points, double rawLength, int visited, int spacing, boolean vehicle, boolean partial) {
            this(points, rawLength, visited, spacing, vehicle, partial, false);
        }

        Result(List<double[]> points, double rawLength, int visited, int spacing, boolean vehicle, boolean partial, boolean roadEndedEarly) {
            this.points = points;
            this.rawLength = rawLength;
            this.visited = visited;
            this.spacing = spacing;
            this.vehicle = vehicle;
            this.partial = partial;
            this.roadEndedEarly = roadEndedEarly;
        }
    }

    public static boolean TRACE = false;

    private static final double MAX_HORIZON = 240.0;
    private static final long MAX_SEARCH_NANOS = 140_000_000L; // 单次寻路硬上限 140ms，免疫 GC 抖动并兼顾长距道路/自然山地规划
    private static final double STEP_TOL = 0.16;
    private static final double WALL_PENALTY = 0.65;
    private static final double HEURISTIC_WEIGHT = 1.15;
    private static final int[] STAND_DY_ORDER = {0, -1, 1, -2, 2, -3, -4, 3, -5, -6};
    /** 驾车模式锁定所在高架/地面层，允许 spacing=2 在自然 45° 连续坡道上爬坡/下坡（单格校验仍严格由 canStep 把关）。 */
    private static final int[] DRIVE_DY_ORDER = {0, -1, 1, -2, 2};

    private static void trace(String msg) {
        if (TRACE) {
            System.out.println("[road] " + msg);
        }
    }

    private RoadGraph() {}

    private static final int[][] DIRS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    public static Result findPath(ClientLevel level, Profile profile, double ax, double ay, double az,
                                  double bx, double by, double bz) {
        return findPath(level, profile, ax, ay, az, bx, by, bz, Double.NaN, Double.NaN);
    }

    /** 带当前行驶朝向 (headingX, headingZ) 的寻路入口：复杂立交/高架路段优先顺行、不乱掉头。 */
    public static Result findPath(ClientLevel level, Profile profile, double ax, double ay, double az,
                                  double bx, double by, double bz, double headingX, double headingZ) {
        MetroNavConfig cfg = MetroNavConfig.get();
        if (level == null || !cfg.autoRoad) {
            return null;
        }
        PixelSource mapPixels = (profile != null && profile.vehicle && MapCache.get().hasRegionTiles())
                ? new PixelSource() {
                    @Override
                    public int sampleABGR(int x, int z) {
                        return MapCache.get().sampleMapABGR(x, z);
                    }

                    @Override
                    public int sampleHeight(int x, int z) {
                        return MapCache.get().sampleMapHeight(x, z);
                    }
                }
                : null;
        return findPath(new ClientLevelWorld(level), mapPixels, profile, ax, ay, az, bx, by, bz,
                cfg.roadSpacing, cfg.roadMaxNodes, headingX, headingZ);
    }

    static Result findPath(GridWorld world, Profile profile, double ax, double ay, double az,
                           double bx, double by, double bz, int configSpacing, int configMaxNodes) {
        return findPath(world, null, profile, ax, ay, az, bx, by, bz, configSpacing, configMaxNodes, Double.NaN, Double.NaN);
    }

    static Result findPath(GridWorld world, Profile profile, double ax, double ay, double az,
                           double bx, double by, double bz, int configSpacing, int configMaxNodes,
                           double headingX, double headingZ) {
        return findPath(world, null, profile, ax, ay, az, bx, by, bz, configSpacing, configMaxNodes, headingX, headingZ);
    }

    static Result findPath(GridWorld world, PixelSource mapPixels, Profile profile, double ax, double ay, double az,
                           double bx, double by, double bz, int configSpacing, int configMaxNodes,
                           double headingX, double headingZ) {
        if (world == null) {
            return null;
        }
        double straight = Math.hypot(bx - ax, bz - az);
        if (straight < 1.0) {
            return null;
        }
        boolean startLoaded = world.hasChunk((int) Math.floor(ax) >> 4, (int) Math.floor(az) >> 4);
        boolean goalLoaded = world.hasChunk((int) Math.floor(bx) >> 4, (int) Math.floor(bz) >> 4);

        // 驾车远距离/跨未加载区块（含分段导航第 2、3 段起点也在未加载区块）：
        // 先用 Xaero 高度图+全样式道路宏观 A* 绕开建筑并沿路规划，再对已加载近景用 3D 碰撞箱细化避障！
        if (profile.vehicle && mapPixels != null && (!startLoaded || !goalLoaded || straight > 145.0)) {
            Result hybrid = findHybridDrivePath(world, mapPixels, ax, ay, az, bx, by, bz,
                    configSpacing, configMaxNodes, headingX, headingZ);
            if (hybrid != null) {
                return hybrid;
            }
        }
        if (!startLoaded) {
            return null;
        }

        return findLocalPath(world, profile, ax, ay, az, bx, by, bz, goalLoaded,
                configSpacing, configMaxNodes, headingX, headingZ);
    }

    private static Result findLocalPath(GridWorld world, Profile profile, double ax, double ay, double az,
                                        double bx, double by, double bz, boolean goalLoaded,
                                        int configSpacing, int configMaxNodes,
                                        double headingX, double headingZ) {
        double straight = Math.hypot(bx - ax, bz - az);
        double aimX = bx;
        double aimZ = bz;
        if (straight > MAX_HORIZON) {
            double scale = MAX_HORIZON / straight;
            aimX = ax + (bx - ax) * scale;
            aimZ = az + (bz - az) * scale;
        }

        int maxNodes = Math.max(4000, Math.min(configMaxNodes, 24000));
        int baseSpacing = Math.max(1, Math.min(2, configSpacing));
        // 驾车剖面宽 3 格，直接用 2 格步长（含中间格校验）更快；步行近距离优先 1 格精确避障
        int[] spacingPlan = profile.vehicle
                ? new int[]{2}
                : ((straight <= 88.0 && baseSpacing <= 2) ? new int[]{1, 2} : new int[]{2});

        Result bestPartial = null;
        for (int attempt = 0; attempt < spacingPlan.length; attempt++) {
            int spacing = spacingPlan[attempt];
            double span = Math.hypot(aimX - ax, aimZ - az);
            double margin = Math.min(80.0, 28.0 + span * 0.25 + attempt * 18.0);
            Window w = new Window(world, ax, az, aimX, aimZ, margin, spacing, profile);
            if (w.nodeCount() > (long) maxNodes * 3L) {
                trace("attempt=" + attempt + " spacing=" + spacing + " window too big: " + w.nodeCount());
                continue;
            }
            SearchOutcome outcome = search(w, ax, ay, az, bx, by, bz, goalLoaded, maxNodes, headingX, headingZ);
            if (outcome == null || outcome.path == null || outcome.path.size() < 2) {
                trace("attempt=" + attempt + " spacing=" + spacing + " -> null visited=" + w.visited);
                continue;
            }
            List<double[]> pathToSimplify = outcome.path;
            boolean roadEndedEarly = false;
            if (profile.vehicle) {
                int lastRoadIdx = -1;
                for (int ri = pathToSimplify.size() - 1; ri >= 0; ri--) {
                    double[] rp = pathToSimplify.get(ri);
                    if (world.isRoadSurface((int) Math.floor(rp[0]), (int) Math.floor(rp[1] - 0.05), (int) Math.floor(rp[2]))) {
                        lastRoadIdx = ri;
                        break;
                    }
                }
                if (lastRoadIdx < 1) {
                    // 整条路径都不在铺装道路上（全草地/无道路），不拉绿线穿草地
                    trace("attempt=" + attempt + " drive path has <2 road nodes, rejecting off-road path");
                    continue;
                }
                if (lastRoadIdx < pathToSimplify.size() - 1) {
                    pathToSimplify = new ArrayList<>(pathToSimplify.subList(0, lastRoadIdx + 1));
                    roadEndedEarly = true;
                }
            }
            List<double[]> simplified = simplify(world, pathToSimplify, profile);
            List<double[]> points = resample(world, simplified, profile.vehicle ? 10.0 : 8.0, profile.height, profile.vehicle);
            if (outcome.appendDest) {
                double[] tail = points.get(points.size() - 1);
                if (Math.hypot(bx - tail[0], bz - tail[2]) > 1.5) {
                    if (!profile.vehicle) {
                        points.add(new double[]{bx, by, bz});
                    } else {
                        boolean destOnRoad = world.isRoadSurface((int) Math.floor(bx), (int) Math.floor(by - 0.05), (int) Math.floor(bz));
                        double[] destPt = new double[]{bx, by, bz};
                        if (destOnRoad && clearLine(world, tail, destPt, profile)) {
                            points.add(destPt);
                        } else {
                            roadEndedEarly = true;
                        }
                    }
                }
            }
            if (points.size() < 2) {
                continue;
            }
            double[] finalTail = points.get(points.size() - 1);
            if (profile.vehicle && Math.hypot(bx - finalTail[0], bz - finalTail[2]) > 6.0) {
                roadEndedEarly = true;
            }
            Result res = new Result(points, polyLength(pathToSimplify), w.visited, spacing, profile.vehicle, outcome.partial, roadEndedEarly);
            if (!outcome.partial) {
                trace("ok full spacing=" + spacing + " pts=" + points.size() + " visited=" + w.visited + " roadEndedEarly=" + roadEndedEarly);
                return res;
            }
            if (bestPartial == null) {
                bestPartial = res;
            }
        }
        return bestPartial;
    }

    /**
     * 宏观 Xaero 地图道路规划 + 微观 ClientLevel 3D 避障无缝拼接：
     * 彻底解决远距离驾车后半段超出已加载区块时拉直线穿楼/偏离道路的问题。
     */
    private static Result findHybridDrivePath(GridWorld world, PixelSource mapPixels,
                                              double ax, double ay, double az,
                                              double bx, double by, double bz,
                                              int configSpacing, int configMaxNodes,
                                              double headingX, double headingZ) {
        List<double[]> mapPts = findMapRoadPath(mapPixels, ax, az, bx, bz, ay, by);
        if (mapPts == null || mapPts.size() < 2) {
            return null;
        }

        // 在全局地图道路上找到玩家前方约 115 格内最后一个位于已加载区块的交接点 H
        int handoffIdx = -1;
        double accum = 0.0;
        for (int i = 1; i < mapPts.size(); i++) {
            double[] prev = mapPts.get(i - 1);
            double[] cur = mapPts.get(i);
            accum += Math.hypot(cur[0] - prev[0], cur[2] - prev[2]);
            if (accum > 118.0) {
                break;
            }
            if (world.hasChunk((int) Math.floor(cur[0]) >> 4, (int) Math.floor(cur[2]) >> 4)) {
                handoffIdx = i;
            } else {
                break;
            }
        }

        List<double[]> stitched = new ArrayList<>();
        int visited = 0;
        double roadY = ay;
        boolean usedNear = false;

        if (handoffIdx >= 1) {
            double[] h = mapPts.get(handoffIdx);
            // 传入交接点真实高度 h[1]（非 ay），避免自然地形上下坡时近景 3D 避障目标吸附失败
            double goalY = h[1];
            double surfH = world.surfaceHintY((int) Math.floor(h[0]), (int) Math.floor(h[2]));
            if (!Double.isNaN(surfH) && Math.abs(surfH - goalY) <= 6.0) {
                goalY = surfH;
            }
            Result near = findLocalPath(world, Profile.DRIVE, ax, ay, az, h[0], goalY, h[2], true,
                    configSpacing, Math.min(configMaxNodes, 12000), headingX, headingZ);
            if (near != null && near.points != null && near.points.size() >= 2) {
                stitched.addAll(near.points);
                visited = near.visited;
                roadY = near.points.get(near.points.size() - 1)[1];
                usedNear = true;
            }
        }

        if (!usedNear) {
            if (world.hasChunk((int) Math.floor(ax) >> 4, (int) Math.floor(az) >> 4)) {
                double sy = standY(world, (int) Math.floor(ax), (int) Math.floor(az), ay, Profile.DRIVE.height, true);
                if (!Double.isNaN(sy)) {
                    roadY = sy;
                }
            }
            stitched.add(new double[]{ax, roadY, az});
            handoffIdx = 0;
        }

        // 拼接远景道路点（优先保留 Xaero 精确高度 + 已加载路段真实贴地高度）
        for (int i = handoffIdx + 1; i < mapPts.size(); i++) {
            double[] mp = mapPts.get(i);
            double[] last = stitched.get(stitched.size() - 1);
            if (Math.hypot(mp[0] - last[0], mp[2] - last[2]) < 2.0) {
                continue;
            }
            double py = mp[1];
            int mx = (int) Math.floor(mp[0]);
            int mz = (int) Math.floor(mp[2]);
            if (world.hasChunk(mx >> 4, mz >> 4)) {
                double gy = standY(world, mx, mz, roadY, Profile.DRIVE.height, true);
                if (!Double.isNaN(gy)) {
                    py = gy;
                    roadY = gy;
                }
            } else {
                roadY = py;
            }
            stitched.add(new double[]{mp[0], py, mp[2]});
        }

        if (stitched.size() < 2) {
            return null;
        }
        boolean hasFarTail = handoffIdx < mapPts.size() - 1;
        double[] lastStitched = stitched.get(stitched.size() - 1);
        boolean endedEarly = Math.hypot(bx - lastStitched[0], bz - lastStitched[2]) > 6.0;
        return new Result(stitched, polyLength(stitched), visited, 4, true, hasFarTail, endedEarly);
    }

    private static boolean isMapGrass(int abgr) {
        int r = abgr & 0xFF;
        int g = (abgr >> 8) & 0xFF;
        int b = (abgr >> 16) & 0xFF;
        return g > r + 10 && g > b + 12;
    }

    private static boolean isMapWater(int abgr) {
        int a = (abgr >>> 24) & 0xFF;
        if (a < 128) {
            return false;
        }
        int r = abgr & 0xFF;
        int g = (abgr >> 8) & 0xFF;
        int b = (abgr >> 16) & 0xFF;
        return b > r + 24 && b > g + 16;
    }

    /** 通用全样式铺装路面识别（不限颜色深浅：黑沥青、深灰、中灰、浅灰石砖/平滑石/安山岩、白线均视为路面）。 */
    static boolean isMapPavedAnyStyle(int abgr) {
        int a = (abgr >>> 24) & 0xFF;
        if (a < 128 || isMapGrass(abgr) || isMapWater(abgr)) {
            return false;
        }
        int r = abgr & 0xFF;
        int g = (abgr >> 8) & 0xFF;
        int b = (abgr >> 16) & 0xFF;
        int mx = Math.max(r, Math.max(g, b));
        int mn = Math.min(r, Math.min(g, b));
        return (mx - mn) <= 38;
    }

    static boolean isMapAsphalt(int abgr) {
        return isMapPavedAnyStyle(abgr);
    }

    private static final class MapCellEval {
        int refH;
        double surfMult;
        double obsPen;
        boolean clean;
    }

    private static boolean evalMapCell(PixelSource px, int cx0, int cz0, int x, int z, int curY, int sp,
                                       boolean hasHeights, MapCellEval out) {
        int c = px.sampleABGR(x, z);
        if ((c >>> 24) < 128 || isMapWater(c)) {
            return false;
        }
        int h = hasHeights ? px.sampleHeight(x, z) : Integer.MIN_VALUE;
        if (h == Integer.MIN_VALUE) {
            h = curY;
        }

        double obsPen = 0.0;
        boolean clean = true;
        int refH = curY;
        boolean curPaved = isMapPavedAnyStyle(px.sampleABGR(cx0, cz0));
        boolean dstGrass = isMapGrass(c);

        if (hasHeights) {
            // 逐格步进校验自然坡度 vs 悬崖/树木/墙体：连续 ±1 格自然山坡可正常通行且跟随更新 refH，
            // 任意单格 >=2 格断崖/陡坎/森林树木/山坡建筑硬阻断，不再在自然地形上“失明穿山”
            int segSteps = Math.max(1, Math.max(Math.abs(x - cx0), Math.abs(z - cz0)));
            int prevH = curY;
            boolean stepRiseJump = false;
            boolean stepDropCliff = false;
            for (int s = 1; s <= segSteps; s++) {
                int sx = cx0 + (x - cx0) * s / segSteps;
                int sz = cz0 + (z - cz0) * s / segSteps;
                int sc = px.sampleABGR(sx, sz);
                if (s < segSteps && isMapWater(sc)) {
                    return false;
                }
                int sh = px.sampleHeight(sx, sz);
                if (sh == Integer.MIN_VALUE) {
                    continue;
                }
                int stepD = sh - prevH;
                if (stepD <= -2) {
                    stepDropCliff = true;
                    break;
                }
                if (stepD >= 2) {
                    stepRiseJump = true;
                    break;
                }
                prevH = sh;
            }
            if (stepDropCliff) {
                return false; // 悬崖/深沟/河岸硬阻断，绝不冲下悬崖
            }
            if (stepRiseJump) {
                // 草地/树冠/山地悬崖（dstGrass）直接硬阻断；非草地高差（可能是城市高架桥洞/铁路高架）给高额有界代价，
                // 窄 6-10 格高架桥洞可穿过，而 20+ 格建筑或山体代价极高必然绕行
                if (dstGrass) {
                    return false;
                }
                obsPen += 75.0;
                clean = false;
                refH = curY;
            } else {
                refH = h;
                int dh = Math.abs(h - curY);
                if (dh >= 1) {
                    // 自然地形连续平缓坡度给温和爬坡代价，平路优先但不拒绝真实山坡
                    obsPen += (curPaved && !dstGrass ? 4.5 : 2.0) * dh;
                }
            }
            // 3 格车宽高度校验（±1 格）：自然地形避开单棵树、巨石与陡坎，城区避开墙体/路灯/花坛
            int[][] cross1 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            int blockedSides = 0;
            for (int[] o : cross1) {
                int c2 = px.sampleABGR(x + o[0], z + o[1]);
                int h2 = px.sampleHeight(x + o[0], z + o[1]);
                if ((c2 >>> 24) < 128 || isMapWater(c2)) {
                    obsPen += 22.0;
                    blockedSides++;
                    clean = false;
                } else if (h2 != Integer.MIN_VALUE) {
                    int d2 = Math.abs(h2 - refH);
                    if (d2 >= 2) {
                        obsPen += 22.0;
                        blockedSides++;
                        clean = false;
                    } else if (d2 == 1) {
                        obsPen += 1.0;
                    }
                }
            }
            if (blockedSides >= 2 && (!isMapPavedAnyStyle(c) || dstGrass)) {
                return false; // 自然地形两侧受阻（树丛/窄石缝），车辆无法通过
            }
            // 外圈 ±3 格居中裕度：自动远离道路边缘建筑与森林边缘
            int[][] ring3 = {{3, 0}, {-3, 0}, {0, 3}, {0, -3}};
            for (int[] o : ring3) {
                int h3 = px.sampleHeight(x + o[0], z + o[1]);
                if (h3 != Integer.MIN_VALUE && Math.abs(h3 - refH) >= 2) {
                    obsPen += 0.75;
                }
            }
        } else {
            // 无高度图兜底（仅纯像素）：全样式铺装路面（黑/灰/浅灰/石砖/白线）均允许通行，避免草地与高饱和屋顶
            int cnt = 0;
            int[][] cross = {{0, 0}, {2, 0}, {-2, 0}, {0, 2}, {0, -2}};
            for (int[] o : cross) {
                if (isMapPavedAnyStyle(px.sampleABGR(x + o[0], z + o[1]))) {
                    cnt++;
                }
            }
            if (cnt < 3) {
                obsPen += 16.0;
                clean = false;
            }
        }

        double surfMult;
        if (dstGrass) {
            surfMult = 4.2;
            clean = false;
        } else if (isMapPavedAnyStyle(c)) {
            surfMult = 1.0;
        } else {
            surfMult = 1.5; // 红砖/砂岩/陶瓦/木桥/泥土小径等彩色特色道路同样可顺畅通行
        }
        out.refH = refH;
        out.surfMult = surfMult;
        out.obsPen = obsPen;
        out.clean = clean;
        return true;
    }

    /** 懒计算并缓存单个宏观地图格点的路面类型、精确高度与周边障碍代价（每格全搜索只算一次）。 */
    private static byte ensureMapCell(PixelSource px, int idx, int x, int z, boolean hasHeights,
                                      byte[] cellKind, short[] cellH, float[] cellPen) {
        byte k = cellKind[idx];
        if (k != 0) {
            return k;
        }
        int c = px.sampleABGR(x, z);
        if ((c >>> 24) < 128 || isMapWater(c)) {
            cellKind[idx] = 1;
            cellH[idx] = Short.MIN_VALUE;
            return 1;
        }
        int h = hasHeights ? px.sampleHeight(x, z) : Integer.MIN_VALUE;
        cellH[idx] = (h == Integer.MIN_VALUE) ? Short.MIN_VALUE : (short) h;
        boolean grass = isMapGrass(c);
        boolean paved = !grass && isMapPavedAnyStyle(c);
        float pen = 0f;
        boolean clean = paved;

        if (hasHeights && h != Integer.MIN_VALUE) {
            int blockedSides = 0;
            int[][] cross1 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] o : cross1) {
                int c2 = px.sampleABGR(x + o[0], z + o[1]);
                int h2 = px.sampleHeight(x + o[0], z + o[1]);
                if ((c2 >>> 24) < 128 || isMapWater(c2)) {
                    pen += 22.0f;
                    blockedSides++;
                    clean = false;
                } else if (h2 != Integer.MIN_VALUE) {
                    int d2 = Math.abs(h2 - h);
                    if (d2 >= 2) {
                        pen += 22.0f;
                        blockedSides++;
                        clean = false;
                    } else if (d2 == 1) {
                        pen += 1.0f;
                    }
                }
            }
            if (blockedSides >= 2 && (!paved || grass)) {
                cellKind[idx] = 1;
                return 1;
            }
            int[][] ring3 = {{3, 0}, {-3, 0}, {0, 3}, {0, -3}};
            for (int[] o : ring3) {
                int h3 = px.sampleHeight(x + o[0], z + o[1]);
                if (h3 != Integer.MIN_VALUE && Math.abs(h3 - h) >= 2) {
                    pen += 0.75f;
                }
            }
        } else if (!hasHeights) {
            int cnt = 0;
            int[][] cross = {{0, 0}, {2, 0}, {-2, 0}, {0, 2}, {0, -2}};
            for (int[] o : cross) {
                if (isMapPavedAnyStyle(px.sampleABGR(x + o[0], z + o[1]))) {
                    cnt++;
                }
            }
            if (cnt < 3) {
                pen += 16.0f;
                clean = false;
            }
        }
        cellPen[idx] = pen;
        byte out = grass ? (byte) 5 : (paved ? (clean ? (byte) 2 : (byte) 3) : (byte) 4);
        cellKind[idx] = out;
        return out;
    }

    /** 基于 Xaero 1:1 高度图 + 全样式路面的跨城宏观道路 A*（平铺原语数组零装箱，优先绕行环路避开草坪与建筑，120ms 硬上限）。 */
    static List<double[]> findMapRoadPath(PixelSource px, double ax, double az,
                                          double bx, double bz, double ay, double by) {
        double straight = Math.hypot(bx - ax, bz - az);
        if (straight < 4.0 || straight > 2600.0) {
            return null;
        }
        final int sp = straight <= 260.0 ? 4 : (straight <= 950.0 ? 6 : 8);
        // 关键：hw 接近 1.05，确保沿铺装公路绕行（1.0+1.05=2.05）始终优先于硬穿草坪（4.2-1.05=3.15），绝不因贪心拉直而误闯草地/建筑区
        final double hw = 1.05;
        int sgx = Math.floorDiv((int) Math.floor(ax), sp);
        int sgz = Math.floorDiv((int) Math.floor(az), sp);
        int egx = Math.floorDiv((int) Math.floor(bx), sp);
        int egz = Math.floorDiv((int) Math.floor(bz), sp);

        // 确认起终点附近确实有地图像素
        if ((px.sampleABGR(sgx * sp + sp / 2, sgz * sp + sp / 2) >>> 24) < 128
                || (px.sampleABGR(egx * sp + sp / 2, egz * sp + sp / 2) >>> 24) < 128) {
            return null;
        }

        int startH = px.sampleHeight((int) Math.floor(ax), (int) Math.floor(az));
        boolean hasHeights = startH != Integer.MIN_VALUE;
        if (!hasHeights) {
            startH = (int) Math.floor(ay) - 1;
        }

        // 足够大的搜索边距（短距离紧凑、中长距离覆盖外环路/体育馆环道/跨河大桥）
        double margin = straight <= 180.0
                ? Math.max(96.0, straight * 0.8)
                : Math.min(820.0, Math.max(360.0, straight * 0.85));
        int gx0 = Math.floorDiv((int) Math.floor(Math.min(ax, bx) - margin), sp);
        int gx1 = Math.floorDiv((int) Math.ceil(Math.max(ax, bx) + margin), sp);
        int gz0 = Math.floorDiv((int) Math.floor(Math.min(az, bz) - margin), sp);
        int gz1 = Math.floorDiv((int) Math.ceil(Math.max(az, bz) + margin), sp);
        int gw = gx1 - gx0 + 1;
        int gh = gz1 - gz0 + 1;
        int totalCells = gw * gh;
        if (totalCells <= 0 || totalCells > 650_000) {
            return null;
        }

        double[] gScore = new double[totalCells];
        java.util.Arrays.fill(gScore, Double.POSITIVE_INFINITY);
        int[] came = new int[totalCells];
        java.util.Arrays.fill(came, -1);
        short[] reachedH = new short[totalCells];
        byte[] lastDir = new byte[totalCells];

        // 格点懒缓存（每格最多采样一次周边高度与路面类型，将 sample 次数压缩 10~20 倍）
        // cellKind: 0=未采样, 1=水域/空/两侧受阻禁行, 2=铺装路面(净), 3=铺装路面(邻障), 4=特色路面, 5=自然草地
        byte[] cellKind = new byte[totalCells];
        short[] cellH = new short[totalCells];
        float[] cellPen = new float[totalCells];

        // 原语最小堆（零装箱，速度比 PriorityQueue<double[]> + HashMap<Long,Double> 快 10x）
        int heapCap = 4096;
        double[] heapF = new double[heapCap];
        double[] heapG = new double[heapCap];
        int[] heapIdx = new int[heapCap];
        int heapSize = 0;

        int startIdx = (sgz - gz0) * gw + (sgx - gx0);
        gScore[startIdx] = 0.0;
        reachedH[startIdx] = (short) startH;
        lastDir[startIdx] = -1;
        heapF[0] = octileDist(sgx * sp, sgz * sp, egx * sp, egz * sp) * hw;
        heapG[0] = 0.0;
        heapIdx[0] = startIdx;
        heapSize = 1;

        long deadline = System.nanoTime() + 240_000_000L;
        int expanded = 0;
        int foundIdx = -1;
        // 宏观驾车硬禁穿草地：仅允许起点本身在草坪边缘时于 12m 脱困半径内驶出上路，一旦上路严禁再进草地；
        // 终点位于草地时追踪距目标最近的合法路面节点 bestRoadIdx，于路边止步断开。
        byte startKind = ensureMapCell(px, startIdx, sgx * sp + sp / 2, sgz * sp + sp / 2, hasHeights, cellKind, cellH, cellPen);
        boolean startOnGrass = (startKind == 5);
        double grassEscapeRadius = Math.max(12.0, sp * 2.0);
        int bestRoadIdx = -1;
        double bestRoadDist = Double.POSITIVE_INFINITY;

        while (heapSize > 0 && expanded < 110000) {
            if ((expanded & 511) == 0 && expanded > 0 && System.nanoTime() > deadline) {
                break;
            }
            int curIdx = heapIdx[0];
            double curG = heapG[0];
            heapSize--;
            if (heapSize > 0) {
                double lf = heapF[heapSize];
                double lg = heapG[heapSize];
                int li = heapIdx[heapSize];
                int p = 0;
                int half = heapSize >>> 1;
                while (p < half) {
                    int ch = (p << 1) + 1;
                    int r = ch + 1;
                    if (r < heapSize && heapF[r] < heapF[ch]) {
                        ch = r;
                    }
                    if (lf <= heapF[ch]) {
                        break;
                    }
                    heapF[p] = heapF[ch];
                    heapG[p] = heapG[ch];
                    heapIdx[p] = heapIdx[ch];
                    p = ch;
                }
                heapF[p] = lf;
                heapG[p] = lg;
                heapIdx[p] = li;
            }
            if (curG > gScore[curIdx] + 1e-6) {
                continue;
            }
            expanded++;
            int gx = gx0 + (curIdx % gw);
            int gz = gz0 + (curIdx / gw);
            int cy = reachedH[curIdx];
            if (Math.abs(gx - egx) <= 2 && Math.abs(gz - egz) <= 2) {
                foundIdx = curIdx;
                break;
            }
            byte prevDir = lastDir[curIdx];
            int cx0 = gx * sp + sp / 2;
            int cz0 = gz * sp + sp / 2;
            byte curKind = ensureMapCell(px, curIdx, cx0, cz0, hasHeights, cellKind, cellH, cellPen);
            boolean curPaved = (curKind == 2 || curKind == 3);
            if (curKind != 1 && curKind != 5 && curIdx != startIdx) {
                double dEnd = Math.hypot(cx0 - bx, cz0 - bz);
                if (dEnd < bestRoadDist) {
                    bestRoadDist = dEnd;
                    bestRoadIdx = curIdx;
                }
            }
            for (int di = 0; di < DIRS.length; di++) {
                int[] d = DIRS[di];
                int nx = gx + d[0];
                int nz = gz + d[1];
                if (nx < gx0 || nx > gx1 || nz < gz0 || nz > gz1) {
                    continue;
                }
                int nIdx = (nz - gz0) * gw + (nx - gx0);
                int nx0 = nx * sp + sp / 2;
                int nz0 = nz * sp + sp / 2;
                byte nk = ensureMapCell(px, nIdx, nx0, nz0, hasHeights, cellKind, cellH, cellPen);
                if (nk == 1) {
                    continue;
                }
                boolean dstGrass = (nk == 5);
                if (dstGrass) {
                    // 严禁中段切草坪抄近路：仅在起点本身处于草地边缘且仍在脱困半径内时允许迈出
                    if (!(startOnGrass && curKind == 5 && Math.hypot(nx0 - ax, nz0 - az) <= grassEscapeRadius)) {
                        continue;
                    }
                }
                boolean dstPaved = (nk == 2 || nk == 3);
                boolean clean = (nk == 2);
                double obsPen = cellPen[nIdx];
                int refH = cy;

                if (hasHeights) {
                    int h = cellH[nIdx] == Short.MIN_VALUE ? cy : cellH[nIdx];
                    int mx0 = (cx0 + nx0) >> 1;
                    int mz0 = (cz0 + nz0) >> 1;
                    int mh = px.sampleHeight(mx0, mz0);
                    if (mh == Integer.MIN_VALUE) {
                        mh = h;
                    }
                    int halfSpan = Math.max(1, sp >> 1);
                    int d1 = mh - cy;
                    int d2 = h - mh;
                    // 单步最大允许高差为每格 1 格（半步 <= halfSpan，总差 <= sp），超过即判定为陡崖/树木/墙体
                    boolean dropCliff = (d1 < -halfSpan) || (d2 < -halfSpan) || (h - cy < -sp);
                    boolean riseJump = (d1 > halfSpan) || (d2 > halfSpan) || (h - cy > sp);
                    if (dropCliff) {
                        continue;
                    }
                    if (riseJump) {
                        if (dstGrass) {
                            continue; // 自然草地/树冠/山崖硬阻断
                        }
                        // 非草地高差（可能是城市铁路/公路高架桥洞）：高代价允许穿过窄桥洞，仍必然绕开 20+ 格建筑
                        obsPen += 75.0;
                        clean = false;
                        refH = cy;
                    } else {
                        // 验证陡坡确实是连续 ±1 格而非 2 格垂直台阶（仅在跨度大且高差 >= 2 时抽查）
                        if (Math.abs(h - cy) >= 2 && sp >= 4) {
                            int qx = cx0 + (nx0 - cx0) / 3;
                            int qz = cz0 + (nz0 - cz0) / 3;
                            int qh = px.sampleHeight(qx, qz);
                            if (qh != Integer.MIN_VALUE) {
                                int qd = qh - cy;
                                if (qd <= -2 || (qd >= 2 && dstGrass)) {
                                    continue;
                                }
                                if (qd >= 2) {
                                    obsPen += 75.0;
                                    clean = false;
                                    refH = cy;
                                }
                            }
                        }
                        if (clean || obsPen < 70.0) {
                            refH = h;
                            int dh = Math.abs(h - cy);
                            if (dh >= 1) {
                                obsPen += (curPaved && !dstGrass ? 4.5 : 2.0) * dh;
                            }
                        }
                    }
                }
                if (d[0] != 0 && d[1] != 0) {
                    int aIdx = (gz - gz0) * gw + (gx + d[0] - gx0);
                    int bIdx = (gz + d[1] - gz0) * gw + (gx - gx0);
                    byte ak = ensureMapCell(px, aIdx, (gx + d[0]) * sp + sp / 2, cz0, hasHeights, cellKind, cellH, cellPen);
                    byte bk = ensureMapCell(px, bIdx, cx0, (gz + d[1]) * sp + sp / 2, hasHeights, cellKind, cellH, cellPen);
                    if (ak == 1 || bk == 1 || (clean && (ak == 5 || bk == 5))) {
                        continue;
                    }
                    if (hasHeights) {
                        int ha = cellH[aIdx];
                        int hb = cellH[bIdx];
                        if ((ha != Short.MIN_VALUE && Math.abs(ha - refH) >= 2)
                                || (hb != Short.MIN_VALUE && Math.abs(hb - refH) >= 2)) {
                            continue;
                        }
                    }
                }
                double surfMult = dstGrass ? 8.5 : (dstPaved ? 1.0 : 1.5);
                double step = Math.hypot(d[0], d[1]) * sp * surfMult + obsPen;
                if (prevDir >= 0 && prevDir != di) {
                    step += 1.2;
                }
                double ng = curG + step;
                if (ng >= gScore[nIdx] - 1e-9) {
                    continue;
                }
                gScore[nIdx] = ng;
                came[nIdx] = curIdx;
                reachedH[nIdx] = (short) refH;
                lastDir[nIdx] = (byte) di;
                double nf = ng + octileDist(nx * sp, nz * sp, egx * sp, egz * sp) * hw;
                if (heapSize == heapCap) {
                    heapCap <<= 1;
                    heapF = java.util.Arrays.copyOf(heapF, heapCap);
                    heapG = java.util.Arrays.copyOf(heapG, heapCap);
                    heapIdx = java.util.Arrays.copyOf(heapIdx, heapCap);
                }
                int p = heapSize++;
                while (p > 0) {
                    int par = (p - 1) >>> 1;
                    if (nf >= heapF[par]) {
                        break;
                    }
                    heapF[p] = heapF[par];
                    heapG[p] = heapG[par];
                    heapIdx[p] = heapIdx[par];
                    p = par;
                }
                heapF[p] = nf;
                heapG[p] = ng;
                heapIdx[p] = nIdx;
            }
        }

        if (foundIdx < 0) {
            // 终点在草地/无路区域时，回退至已沿道路逼近终点的最近合法路面节点
            if (bestRoadIdx >= 0 && bestRoadDist < straight - 4.0) {
                foundIdx = bestRoadIdx;
            } else {
                return null;
            }
        }

        List<double[]> raw = new ArrayList<>();
        int traceIdx = foundIdx;
        while (traceIdx >= 0) {
            int cx = gx0 + (traceIdx % gw);
            int cz = gz0 + (traceIdx / gw);
            int ch = reachedH[traceIdx];
            double wx = cx * sp + sp * 0.5;
            double wz = cz * sp + sp * 0.5;
            raw.add(new double[]{wx, hasHeights ? (ch + 1.0) : ay, wz});
            traceIdx = came[traceIdx];
        }

        List<double[]> ordered = new ArrayList<>(raw.size() + 2);
        ordered.add(new double[]{ax, ay, az});
        for (int i = raw.size() - 1; i >= 0; i--) {
            double[] p = raw.get(i);
            double[] prev = ordered.get(ordered.size() - 1);
            if (Math.hypot(p[0] - prev[0], p[2] - prev[2]) > 1.0) {
                ordered.add(p);
            }
        }
        // 截断终点处的草坪/绿化带尾段，贴着最后一个道路/非草地节点止步，严禁拉斜线穿草地
        int lastNonGrass = -1;
        for (int i = ordered.size() - 1; i >= 0; i--) {
            double[] p = ordered.get(i);
            if (!isMapGrass(px.sampleABGR((int) Math.floor(p[0]), (int) Math.floor(p[2])))) {
                lastNonGrass = i;
                break;
            }
        }
        if (lastNonGrass < 1) {
            return null;
        }
        if (lastNonGrass < ordered.size() - 1) {
            ordered = new ArrayList<>(ordered.subList(0, lastNonGrass + 1));
        }
        double[] tail = ordered.get(ordered.size() - 1);
        boolean destGrass = isMapGrass(px.sampleABGR((int) Math.floor(bx), (int) Math.floor(bz)));
        if (!destGrass && Math.hypot(bx - tail[0], bz - tail[2]) > 1.0) {
            double[] destPt = new double[]{bx, hasHeights ? tail[1] : by, bz};
            if (mapClearLine(px, tail, destPt, true, hasHeights)) {
                ordered.add(destPt);
            }
        }

        // 沿高度连续且不跨草坪/建筑的道路化简并每 12 格重采样（起点在草地时禁止跨越化简，严禁拉直线穿草地）
        List<double[]> simp = new ArrayList<>();
        simp.add(ordered.get(0));
        int idx = 0;
        while (idx < ordered.size() - 1) {
            int best = idx + 1;
            int lim = Math.min(ordered.size() - 1, idx + 14);
            double[] aPt = ordered.get(idx);
            boolean aGrass = isMapGrass(px.sampleABGR((int) Math.floor(aPt[0]), (int) Math.floor(aPt[2])));
            if (!aGrass) {
                for (int j = lim; j > idx + 1; j--) {
                    double[] bPt = ordered.get(j);
                    boolean bGrass = isMapGrass(px.sampleABGR((int) Math.floor(bPt[0]), (int) Math.floor(bPt[2])));
                    if (bGrass) {
                        continue;
                    }
                    if (mapClearLine(px, aPt, bPt, true, hasHeights)) {
                        best = j;
                        break;
                    }
                }
            }
            simp.add(ordered.get(best));
            idx = best;
        }
        return resample(simp, 12.0);
    }

    private static boolean mapClearLine(PixelSource px, double[] a, double[] b,
                                        boolean avoidGrass, boolean hasHeights) {
        double dx = b[0] - a[0];
        double dz = b[2] - a[2];
        int steps = (int) Math.ceil(Math.hypot(dx, dz) * 0.5);
        int refH = (int) Math.round(a[1] - 1.0);
        for (int s = 1; s < steps; s++) {
            double t = (double) s / steps;
            int x = (int) Math.floor(a[0] + dx * t);
            int z = (int) Math.floor(a[2] + dz * t);
            int c = px.sampleABGR(x, z);
            if ((c >>> 24) < 128 || isMapWater(c)) {
                return false;
            }
            if (avoidGrass && isMapGrass(c)) {
                return false;
            }
            if (hasHeights) {
                int h = px.sampleHeight(x, z);
                if (h != Integer.MIN_VALUE) {
                    if (Math.abs(h - refH) > 1) {
                        return false;
                    }
                    refH = h;
                }
                // 同时检查 ±1 格确保化简不擦撞建筑/树干
                for (int ox = -1; ox <= 1; ox += 2) {
                    int h2 = px.sampleHeight(x + ox, z);
                    if (h2 != Integer.MIN_VALUE && Math.abs(h2 - refH) >= 2) {
                        return false;
                    }
                }
                for (int oz = -1; oz <= 1; oz += 2) {
                    int h2 = px.sampleHeight(x, z + oz);
                    if (h2 != Integer.MIN_VALUE && Math.abs(h2 - refH) >= 2) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * 快速实时撞墙检测：检查从玩家当前位置朝目标点前进最多 18 格的直线上是否存在墙体、围栏或水域。
     * 用于导航进行中发现路径被遮挡时及时重算。
     */
    public static boolean isPathBlocked(ClientLevel level, double ax, double ay, double az,
                                        double bx, double by, double bz) {
        return isPathBlocked(level, Profile.WALK, ax, ay, az, bx, by, bz);
    }

    /** 按指定通行剖面（步行或驾车 3 格宽）实时检测前方路径是否存在墙体、路灯、围栏或水域阻挡。 */
    public static boolean isPathBlocked(ClientLevel level, Profile profile, double ax, double ay, double az,
                                        double bx, double by, double bz) {
        if (level == null) {
            return false;
        }
        return isPathBlocked(new ClientLevelWorld(level), ax, ay, az, bx, by, bz, profile != null ? profile : Profile.WALK);
    }

    static boolean isPathBlocked(GridWorld world, double ax, double ay, double az,
                                 double bx, double by, double bz, Profile profile) {
        double dx = bx - ax;
        double dz = bz - az;
        double dist = Math.hypot(dx, dz);
        if (dist < 2.2) {
            return false;
        }
        double checkDist = Math.min(dist, profile.vehicle ? 26.0 : 18.0);
        int steps = Math.max(2, (int) Math.ceil(checkDist * 2.0));
        double y = ay;
        double stepUp = profile.stepUp + STEP_TOL;
        double stepDown = profile.stepDown + STEP_TOL;
        double half = profile.vehicle ? 0.85 : 0.35;
        for (int s = 1; s <= steps; s++) {
            double d = checkDist * s / steps;
            double xf = ax + dx * (d / dist);
            double zf = az + dz * (d / dist);
            int cx = (int) Math.floor(xf);
            int cz = (int) Math.floor(zf);
            if (!world.hasChunk(cx >> 4, cz >> 4)) {
                return false; // 未加载区块不误判为撞墙
            }
            double ny = footprintY(world, xf, zf, y, half, profile.height, profile.vehicle);
            if (Double.isNaN(ny)) {
                return true;
            }
            double dy = ny - y;
            if (dy > stepUp || dy < -stepDown) {
                return true;
            }
            y = ny;
        }
        return false;
    }

    private static final class SearchOutcome {
        final List<double[]> path;
        final boolean partial;
        final boolean appendDest;

        SearchOutcome(List<double[]> path, boolean partial, boolean appendDest) {
            this.path = path;
            this.partial = partial;
            this.appendDest = appendDest;
        }
    }

    private static final class Window {
        final GridWorld world;
        final int spacing;
        final Profile profile;
        final int gx0, gz0, gx1, gz1;
        final Map<Long, Double> yCache = new HashMap<>();
        final Map<Long, Double> standCache = new HashMap<>();
        final Map<Long, Double> wallCache = new HashMap<>();
        int visited = 0;

        Window(GridWorld world, double ax, double az, double bx, double bz, double margin,
               int spacing, Profile profile) {
            this.world = world;
            this.spacing = spacing;
            this.profile = profile;
            this.gx0 = (int) Math.floor((Math.min(ax, bx) - margin) / spacing);
            this.gx1 = (int) Math.ceil((Math.max(ax, bx) + margin) / spacing);
            this.gz0 = (int) Math.floor((Math.min(az, bz) - margin) / spacing);
            this.gz1 = (int) Math.ceil((Math.max(az, bz) + margin) / spacing);
        }

        long nodeCount() {
            return (long) (gx1 - gx0 + 1) * (long) (gz1 - gz0 + 1);
        }

        boolean inside(int gx, int gz) {
            return gx >= gx0 && gx <= gx1 && gz >= gz0 && gz <= gz1;
        }

        int wx(int g) {
            return g * spacing;
        }

        double standY(int x, int z, double refY) {
            int refBucket = (int) Math.floor(refY);
            long key = packCellY(x - gx0 * spacing, z - gz0 * spacing, refBucket);
            Double c = standCache.get(key);
            if (c != null) {
                return c;
            }
            double v = RoadGraph.standY(world, x, z, refY, profile.height, profile.vehicle);
            standCache.put(key, v);
            return v;
        }

        double nodeYAt(int wx, int wz, double refY) {
            double center = standY(wx, wz, refY);
            if (Double.isNaN(center)) {
                return Double.NaN;
            }
            int half = profile.width / 2;
            if (half <= 0) {
                return center;
            }
            for (int dx = -half; dx <= half; dx++) {
                for (int dz = -half; dz <= half; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    double y = standY(wx + dx, wz + dz, center);
                    if (Double.isNaN(y) || Math.abs(y - center) > 1.0 + STEP_TOL) {
                        return Double.NaN;
                    }
                }
            }
            return center;
        }

        double y(int gx, int gz, double refY) {
            int refBucket = (int) Math.floor(refY);
            long key = packCellY(gx - gx0, gz - gz0, refBucket);
            Double c = yCache.get(key);
            if (c != null) {
                return c;
            }
            double v = nodeYAt(wx(gx), wx(gz), refY);
            yCache.put(key, v);
            return v;
        }

        double wallCost(int wx, int wz, double y) {
            int by = (int) Math.floor(y + 0.05);
            long key = packCellY(wx - gx0 * spacing, wz - gz0 * spacing, by);
            Double c = wallCache.get(key);
            if (c != null) {
                return c;
            }
            double pen = 0.0;
            if (profile.vehicle) {
                // 驾车 3x3 自身已保证 ±1 可通，必须检查外圈 ±2 才能远离墙壁、路灯、花坛与桥缘
                int[][] ring2 = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 2}, {2, -2}, {-2, 2}, {-2, -2}};
                for (int i = 0; i < ring2.length; i++) {
                    int rx = wx + ring2[i][0];
                    int rz = wz + ring2[i][1];
                    if (!world.hasChunk(rx >> 4, rz >> 4)) {
                        continue;
                    }
                    double sy = standY(rx, rz, y);
                    if (Double.isNaN(sy) || Math.abs(sy - y) > 0.55) {
                        pen += (i < 4 ? 1.35 : 0.75);
                    }
                }
                // 铺装路面外缘微调：若 ±1 侧边落到草地/非铺装路肩，把车轻轻推回主路中央
                int floorY = (int) Math.floor(y - 0.05);
                if (world.isRoadSurface(wx, floorY, wz)) {
                    int[][] side1 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                    for (int[] s : side1) {
                        if (!world.isRoadSurface(wx + s[0], floorY, wz + s[1])) {
                            pen += 0.45;
                        }
                    }
                }
            } else {
                int blocked = 0;
                if (!isNeighborOpen(world, wx + 1, by, wz)) blocked++;
                if (!isNeighborOpen(world, wx - 1, by, wz)) blocked++;
                if (!isNeighborOpen(world, wx, by, wz + 1)) blocked++;
                if (!isNeighborOpen(world, wx, by, wz - 1)) blocked++;
                pen = blocked * WALL_PENALTY;
            }
            wallCache.put(key, pen);
            return pen;
        }

        long stateKey(int gx, int gz, double y) {
            return packCellY(gx - gx0, gz - gz0, (int) Math.round(y));
        }

        private static long packCellY(int lx, int lz, int y) {
            return (((long) ((lx + 4096) & 0xFFFFF)) << 40)
                    | (((long) ((lz + 4096) & 0xFFFFF)) << 20)
                    | ((long) ((y + 2048) & 0xFFFFF));
        }
    }

    private static boolean isNeighborOpen(GridWorld world, int x, int by, int z) {
        if (!world.hasChunk(x >> 4, z >> 4)) {
            return true;
        }
        return world.isBodyClear(x, by, z, true) && world.isBodyClear(x, by + 1, z, false);
    }

    static double nodeY(ClientLevel level, int wx, int wz, double refY, Profile profile) {
        return nodeY(new ClientLevelWorld(level), wx, wz, refY, profile);
    }

    static double nodeY(GridWorld world, int wx, int wz, double refY, Profile profile) {
        double center = standY(world, wx, wz, refY, profile.height, profile.vehicle);
        if (Double.isNaN(center)) {
            return Double.NaN;
        }
        int half = profile.width / 2;
        if (half <= 0) {
            return center;
        }
        for (int dx = -half; dx <= half; dx++) {
            for (int dz = -half; dz <= half; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                double y = standY(world, wx + dx, wz + dz, center, profile.height, profile.vehicle);
                if (Double.isNaN(y) || Math.abs(y - center) > 1.0 + STEP_TOL) {
                    return Double.NaN;
                }
            }
        }
        return center;
    }

    static double standY(ClientLevel level, int x, int z, double refY, int height) {
        return standY(new ClientLevelWorld(level), x, z, refY, height, false);
    }

    static double standY(GridWorld world, int x, int z, double refY, int height) {
        return standY(world, x, z, refY, height, false);
    }

    /** 从 refY 附近找一个「脚下可站立支撑面 + 身体 height 格全通」的站立高度；驾车模式只搜 ±1 格锁定所在高架层。 */
    static double standY(GridWorld world, int x, int z, double refY, int height, boolean vehicle) {
        if (!world.hasChunk(x >> 4, z >> 4)) {
            return Double.NaN;
        }
        int base = (int) Math.floor(refY + 0.5);
        int minY = world.minY();
        int maxY = world.maxY();
        int[] order = vehicle ? DRIVE_DY_ORDER : STAND_DY_ORDER;
        for (int dy : order) {
            int y = base + dy;
            if (y - 1 < minY || y + height - 1 > maxY) {
                continue;
            }
            double top = world.floorTopY(x, y - 1, z);
            if (Double.isNaN(top)) {
                continue;
            }
            boolean free = true;
            for (int h = 0; h < height; h++) {
                if (!world.isBodyClear(x, y + h, z, h == 0)) {
                    free = false;
                    break;
                }
            }
            if (free) {
                return top;
            }
        }
        return Double.NaN;
    }

    /** 查找 (wx, wz) 周围最近的可站立格点（防止起终点刚好压在墙内、建筑屋顶或水里导致寻路直接失败）。 */
    private static SnapResult snapWalkable(Window w, double wx, double wy, double wz,
                                           int maxRing, double altY) {
        int cgx = (int) Math.round((wx - 0.5) / w.spacing);
        int cgz = (int) Math.round((wz - 0.5) / w.spacing);
        double[] tryYs = Double.isNaN(altY) || Math.abs(altY - wy) < 2.0
                ? new double[]{wy}
                : new double[]{wy, altY};
        for (double refY : tryYs) {
            SnapResult bestAny = null;
            double bestAnyD2 = Double.MAX_VALUE;
            int firstAnyRing = Integer.MAX_VALUE;
            SnapResult bestRoad = null;
            double bestRoadD2 = Double.MAX_VALUE;
            for (int r = 0; r <= maxRing; r++) {
                if (w.profile.vehicle && bestRoad != null) {
                    return bestRoad;
                }
                if (w.profile.vehicle && bestAny != null && r > firstAnyRing + 2) {
                    return bestAny;
                }
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                            continue;
                        }
                        int gx = cgx + dx;
                        int gz = cgz + dz;
                        if (!w.inside(gx, gz)) {
                            continue;
                        }
                        double y = w.y(gx, gz, refY);
                        if (Double.isNaN(y)) {
                            continue;
                        }
                        double rx = w.wx(gx) + 0.5 - wx;
                        double rz = w.wx(gz) + 0.5 - wz;
                        double d2 = rx * rx + rz * rz;
                        if (d2 < bestAnyD2) {
                            bestAnyD2 = d2;
                            bestAny = new SnapResult(gx, gz, y);
                            if (firstAnyRing == Integer.MAX_VALUE) {
                                firstAnyRing = r;
                            }
                        }
                        if (w.profile.vehicle
                                && w.world.isRoadSurface(w.wx(gx), (int) Math.floor(y - 0.05), w.wx(gz))
                                && d2 < bestRoadD2) {
                            bestRoadD2 = d2;
                            bestRoad = new SnapResult(gx, gz, y);
                        }
                    }
                }
                if (!w.profile.vehicle && bestAny != null) {
                    return bestAny;
                }
            }
            if (bestRoad != null) {
                return bestRoad;
            }
            if (bestAny != null) {
                return bestAny;
            }
        }
        return null;
    }

    private static final class SnapResult {
        final int gx, gz;
        final double y;

        SnapResult(int gx, int gz, double y) {
            this.gx = gx;
            this.gz = gz;
            this.y = y;
        }
    }

    /** 检查一步移动（含全部中间格）是否合法，彻底杜绝 spacing>=2 时跳墙或斜切墙角。 */
    private static boolean canStep(Window w, int curGx, int curGz, double curY,
                                   int dx, int dz, int nx, int nz, double ny) {
        double stepUp = w.profile.stepUp + STEP_TOL;
        double stepDown = w.profile.stepDown + STEP_TOL;
        double totalDy = ny - curY;
        if (totalDy > stepUp * w.spacing || totalDy < -stepDown * w.spacing) {
            return false;
        }
        int cx = w.wx(curGx);
        int cz = w.wx(curGz);

        if (dx == 0 || dz == 0) {
            // 直线步进：逐格校验中间方块，绝不跨墙
            double prevY = curY;
            for (int k = 1; k < w.spacing; k++) {
                double my = w.nodeYAt(cx + dx * k, cz + dz * k, prevY);
                if (Double.isNaN(my)) {
                    return false;
                }
                double mdy = my - prevY;
                if (mdy > stepUp || mdy < -stepDown) {
                    return false;
                }
                prevY = my;
            }
            double lastDy = ny - prevY;
            return lastDy <= stepUp && lastDy >= -stepDown;
        } else {
            // 对角步进：两侧相邻正交格必须同时可通行，绝不斜切建筑墙角
            double sideAY = w.y(curGx + dx, curGz, curY);
            double sideBY = w.y(curGx, curGz + dz, curY);
            if (Double.isNaN(sideAY) || Double.isNaN(sideBY)) {
                return false;
            }
            if (!canStep(w, curGx, curGz, curY, dx, 0, curGx + dx, curGz, sideAY)) {
                return false;
            }
            if (!canStep(w, curGx, curGz, curY, 0, dz, curGx, curGz + dz, sideBY)) {
                return false;
            }
            if (!canStep(w, curGx + dx, curGz, sideAY, 0, dz, nx, nz, ny)) {
                return false;
            }
            if (!canStep(w, curGx, curGz + dz, sideBY, dx, 0, nx, nz, ny)) {
                return false;
            }
            if (w.spacing > 1) {
                double midY = w.nodeYAt(cx + dx, cz + dz, curY);
                if (Double.isNaN(midY)) {
                    return false;
                }
                double mdy1 = midY - curY;
                double mdy2 = ny - midY;
                if (mdy1 > stepUp || mdy1 < -stepDown || mdy2 > stepUp || mdy2 < -stepDown) {
                    return false;
                }
            }
            return true;
        }
    }

    private static SearchOutcome search(Window w, double ax, double ay, double az,
                                        double bx, double by, double bz,
                                        boolean goalLoaded, int maxNodes,
                                        double headingX, double headingZ) {
        int startRing = w.profile.vehicle ? 6 : (w.spacing == 1 ? 5 : 3);
        int goalRing = w.profile.vehicle ? 7 : (w.spacing == 1 ? 6 : 4);
        SnapResult startSnap = snapWalkable(w, ax, ay, az, startRing, Double.NaN);
        if (startSnap == null) {
            return null;
        }
        SnapResult goalSnap = goalLoaded
                ? snapWalkable(w, bx, by, bz, goalRing, startSnap.y)
                : null;
        if (goalLoaded && goalSnap == null) {
            double surfGoal = w.world.surfaceHintY((int) Math.floor(bx), (int) Math.floor(bz));
            if (!Double.isNaN(surfGoal)) {
                goalSnap = snapWalkable(w, bx, surfGoal, bz, goalRing, Double.NaN);
            }
        }

        double targetX = goalSnap != null ? (w.wx(goalSnap.gx) + 0.5) : bx;
        double targetZ = goalSnap != null ? (w.wx(goalSnap.gz) + 0.5) : bz;

        boolean hasHeading = !Double.isNaN(headingX) && !Double.isNaN(headingZ) && Math.hypot(headingX, headingZ) > 0.1;
        double hUx = hasHeading ? headingX / Math.hypot(headingX, headingZ) : 0.0;
        double hUz = hasHeading ? headingZ / Math.hypot(headingX, headingZ) : 0.0;

        long startKey = w.stateKey(startSnap.gx, startSnap.gz, startSnap.y);
        Map<Long, Double> gScore = new HashMap<>();
        Map<Long, Entry> came = new HashMap<>();
        PriorityQueue<Entry> open = new PriorityQueue<>((p, q) -> Double.compare(p.f, q.f));

        Entry startEntry = new Entry(startKey,
                octileDist(w.wx(startSnap.gx) + 0.5, w.wx(startSnap.gz) + 0.5, targetX, targetZ) * HEURISTIC_WEIGHT,
                startSnap.gx, startSnap.gz, startSnap.y, 0.0, 0, 0, 0);
        gScore.put(startKey, 0.0);
        open.add(startEntry);

        double startGoalDist = Math.hypot(w.wx(startSnap.gx) + 0.5 - bx, w.wx(startSnap.gz) + 0.5 - bz);
        boolean startOnRoad = !w.profile.vehicle
                || w.world.isRoadSurface(w.wx(startSnap.gx), (int) Math.floor(startSnap.y - 0.05), w.wx(startSnap.gz));
        boolean goalOnRoad = goalSnap != null && (!w.profile.vehicle
                || w.world.isRoadSurface(w.wx(goalSnap.gx), (int) Math.floor(goalSnap.y - 0.05), w.wx(goalSnap.gz)));
        // 起终点都在自然非铺装地形时大幅降低 offRoadPen，防止 A* 退化为全向 Dijkstra 耗尽节点预算而失败回退直线
        double vehicleOffRoadPen = (startOnRoad || goalOnRoad) ? 4.2 : 0.8;
        Entry bestProgress = startEntry;
        double bestGoalDist = startGoalDist;
        double bestProgressScore = startGoalDist + (startOnRoad ? 0.0 : 40.0);

        long deadline = System.nanoTime() + MAX_SEARCH_NANOS;
        int expanded = 0;

        while (!open.isEmpty() && expanded < maxNodes) {
            if ((expanded & 255) == 0 && expanded > 0 && System.nanoTime() > deadline) {
                break;
            }
            Entry cur = open.poll();
            Double known = gScore.get(cur.key);
            if (known != null && cur.g > known + 1e-6) {
                continue;
            }
            expanded++;
            w.visited = expanded;

            double curWx = w.wx(cur.gx) + 0.5;
            double curWz = w.wx(cur.gz) + 0.5;
            double dGoal = Math.hypot(curWx - bx, curWz - bz);
            if (w.profile.vehicle) {
                // 驾车前沿点必须优先留在铺装道路上，避免后半段为了贴近直线而拐进草坪/广场/死胡同
                boolean curOnRoad = w.world.isRoadSurface(w.wx(cur.gx), (int) Math.floor(cur.y - 0.05), w.wx(cur.gz));
                double progScore = dGoal + (curOnRoad ? 0.0 : 40.0);
                if (dGoal < startGoalDist - 4.0 && progScore < bestProgressScore) {
                    bestProgressScore = progScore;
                    bestGoalDist = dGoal;
                    bestProgress = cur;
                }
            } else if (dGoal < bestGoalDist) {
                bestGoalDist = dGoal;
                bestProgress = cur;
            }

            if (goalSnap != null && cur.gx == goalSnap.gx && cur.gz == goalSnap.gz
                    && Math.abs(cur.y - goalSnap.y) <= (w.profile.vehicle ? 2.5 : 4.5)) {
                List<double[]> full = rebuild(came, cur, ax, startSnap.y, az, bx, goalSnap.y, bz, w, true);
                return new SearchOutcome(full, false, false);
            }

            for (int[] d : DIRS) {
                int nx = cur.gx + d[0];
                int nz = cur.gz + d[1];
                if (!w.inside(nx, nz)) {
                    continue;
                }
                double ny = w.y(nx, nz, cur.y);
                if (Double.isNaN(ny)) {
                    continue;
                }
                if (!canStep(w, cur.gx, cur.gz, cur.y, d[0], d[1], nx, nz, ny)) {
                    continue;
                }
                double dy = ny - cur.y;
                double baseMove = Math.hypot(d[0], d[1]) * w.spacing;
                double wallPen = w.wallCost(w.wx(nx), w.wx(nz), ny) * (w.spacing == 1 ? 1.0 : 1.3);

                double climbPen;
                double elevPen = 0.0;
                double offRoadPen = 0.0;
                double turnPen = 0.0;

                if (w.profile.vehicle) {
                    // 驾车模式：城区优先留在铺装路面，自然地形保持高效 A* 避障且不惩罚合理坡度
                    climbPen = dy > 0.25 ? (dy * 0.65) : (dy < -0.25 ? (-dy * 0.45) : 0.0);
                    if (!w.world.isRoadSurface(w.wx(nx), (int) Math.floor(ny - 0.05), w.wx(nz))) {
                        offRoadPen = vehicleOffRoadPen;
                    }
                    if (cur.depth > 0 && (d[0] != cur.dirX || d[1] != cur.dirZ)) {
                        turnPen += 0.85;
                    }
                    if (hasHeading && cur.depth < 3) {
                        double sLen = Math.hypot(d[0], d[1]);
                        double dot = (d[0] / sLen) * hUx + (d[1] / sLen) * hUz;
                        if (dot < -0.25) {
                            turnPen += 6.0; // 起步禁止无故急掉头
                        }
                    }
                } else {
                    // 步行模式：平地优先绕开花坛/矮墙，但不惩罚高架/天桥铺装路面
                    climbPen = dy > 0.25 ? (dy * 2.4) : (dy < -0.25 ? (-dy * 0.7) : 0.0);
                    double refMaxY = goalSnap != null ? Math.max(startSnap.y, goalSnap.y) : Math.max(startSnap.y, by);
                    if (ny > refMaxY + 1.5 && !w.world.isRoadSurface(w.wx(nx), (int) Math.floor(ny) - 1, w.wx(nz))) {
                        elevPen = (ny - refMaxY - 1.5) * 1.2;
                    }
                }
                double step = baseMove + climbPen + elevPen + wallPen + offRoadPen + turnPen;

                long nk = w.stateKey(nx, nz, ny);
                double tentative = cur.g + step;
                Double old = gScore.get(nk);
                if (old != null && tentative >= old - 1e-9) {
                    continue;
                }
                gScore.put(nk, tentative);
                came.put(nk, cur);
                double hVal = octileDist(w.wx(nx) + 0.5, w.wx(nz) + 0.5, targetX, targetZ) * HEURISTIC_WEIGHT;
                open.add(new Entry(nk, tentative + hVal, nx, nz, ny, tentative, d[0], d[1], cur.depth + 1));
            }
        }

        // 未能直达目标（超出已加载区块，或终点封闭在墙内/屋顶）：只要取得了实质前进，就返回无障碍前沿路径
        if (bestProgress != startEntry && bestGoalDist < startGoalDist - 4.0) {
            boolean nearEnclosedGoal = goalLoaded && bestGoalDist <= 10.0;
            List<double[]> partialPath = rebuild(came, bestProgress, ax, startSnap.y, az,
                    w.wx(bestProgress.gx) + 0.5, bestProgress.y, w.wx(bestProgress.gz) + 0.5, w, false);
            return new SearchOutcome(partialPath, !nearEnclosedGoal, true);
        }
        return null;
    }

    private static double octileDist(double x0, double z0, double x1, double z1) {
        double dx = Math.abs(x0 - x1);
        double dz = Math.abs(z0 - z1);
        return Math.max(dx, dz) + 0.41421356 * Math.min(dx, dz);
    }

    private static List<double[]> rebuild(Map<Long, Entry> came, Entry end,
                                          double ax, double ay, double az,
                                          double bx, double by, double bz,
                                          Window w, boolean includeExactGoal) {
        List<double[]> rev = new ArrayList<>();
        Entry cur = end;
        while (cur != null) {
            rev.add(new double[]{w.wx(cur.gx) + 0.5, cur.y, w.wx(cur.gz) + 0.5});
            cur = came.get(cur.key);
        }
        List<double[]> out = new ArrayList<>(rev.size() + 2);
        out.add(new double[]{ax, ay, az});
        for (int i = rev.size() - 1; i >= 0; i--) {
            double[] p = rev.get(i);
            double[] prev = out.get(out.size() - 1);
            if (Math.hypot(p[0] - prev[0], p[2] - prev[2]) > 0.25) {
                out.add(p);
            }
        }
        if (includeExactGoal) {
            double[] last = out.get(out.size() - 1);
            if (Math.hypot(bx - last[0], bz - last[2]) > 0.25) {
                out.add(new double[]{bx, by, bz});
            }
        }
        return out;
    }

    /** 直线化简：只在确认整段「带人物安全宽度」完全无障碍时才拉直，保留所有绕墙拐角。 */
    private static List<double[]> simplify(GridWorld world, List<double[]> pts, Profile profile) {
        if (pts.size() <= 2) {
            return pts;
        }
        List<double[]> out = new ArrayList<>();
        out.add(pts.get(0));
        int i = 0;
        while (i < pts.size() - 1) {
            int best = i + 1;
            int limit = Math.min(pts.size() - 1, i + (profile.vehicle ? 20 : 40));
            for (int j = limit; j > i + 1; j--) {
                if (clearLine(world, pts.get(i), pts.get(j), profile)) {
                    best = j;
                    break;
                }
            }
            out.add(pts.get(best));
            i = best;
        }
        return out;
    }

    /** 检查采样点 (xf, zf) 周围 half 半径全部格点可站立，防止任何斜线擦撞墙角或跨高架层。 */
    private static double footprintY(GridWorld world, double xf, double zf, double refY,
                                     double half, int height, boolean vehicle) {
        int x0 = (int) Math.floor(xf - half);
        int x1 = (int) Math.floor(xf + half);
        int z0 = (int) Math.floor(zf - half);
        int z1 = (int) Math.floor(zf + half);
        double centerY = standY(world, (int) Math.floor(xf), (int) Math.floor(zf), refY, height, vehicle);
        if (Double.isNaN(centerY)) {
            return Double.NaN;
        }
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                double cy = standY(world, bx, bz, centerY, height, vehicle);
                if (Double.isNaN(cy) || Math.abs(cy - centerY) > 1.0 + STEP_TOL) {
                    return Double.NaN;
                }
            }
        }
        return centerY;
    }

    static boolean clearLine(ClientLevel level, double[] a, double[] b, Profile profile) {
        return clearLine(new ClientLevelWorld(level), a, b, profile);
    }

    /** 从 a 直线走到 b 是否全程安全（严格 AND 检查安全宽度；驾车模式禁止跨草坪/非道路抄近道）。 */
    static boolean clearLine(GridWorld world, double[] a, double[] b, Profile profile) {
        double dx = b[0] - a[0];
        double dz = b[2] - a[2];
        double dist = Math.hypot(dx, dz);
        int steps = (int) Math.ceil(dist * 2.2);
        if (steps <= 0) {
            return true;
        }
        double y = a[1];
        double stepUp = profile.stepUp + STEP_TOL;
        double stepDown = profile.stepDown + STEP_TOL;
        // 化简拉直时不得把平地绕行路线重新拉到障碍物/矮墙/车辆上方
        double maxAllowedY = Math.max(a[1], b[1]) + 0.35;
        // 驾车用 1.25 格半宽确保不擦碰路灯/护栏；步行用 0.42 格半宽确保不擦碰墙角
        double half = profile.vehicle ? 1.25 : 0.42;
        // 驾车模式起点在路面上时全程禁止拉斜线离开路面（绝不因终点在草地上而放行穿草坪）
        boolean stayOnRoad = profile.vehicle
                && world.isRoadSurface((int) Math.floor(a[0]), (int) Math.floor(a[1] - 0.05), (int) Math.floor(a[2]));
        for (int s = 1; s <= steps; s++) {
            double t = (double) s / steps;
            double xf = a[0] + dx * t;
            double zf = a[2] + dz * t;
            double ny = footprintY(world, xf, zf, y, half, profile.height, profile.vehicle);
            if (Double.isNaN(ny) || ny > maxAllowedY) {
                return false;
            }
            if (stayOnRoad && !world.isRoadSurface((int) Math.floor(xf), (int) Math.floor(ny - 0.05), (int) Math.floor(zf))) {
                return false;
            }
            double dy = ny - y;
            if (dy > stepUp || dy < -stepDown) {
                return false;
            }
            y = ny;
        }
        return Math.abs(y - b[1]) <= stepDown + 0.5;
    }

    /** 按固定间隔重采样，每个拐点必留，同时贴合实际所在高架/地面层高度。 */
    static List<double[]> resample(GridWorld world, List<double[]> pts, double every, int height) {
        return resample(world, pts, every, height, false);
    }

    static List<double[]> resample(GridWorld world, List<double[]> pts, double every, int height, boolean vehicle) {
        List<double[]> out = new ArrayList<>();
        if (pts.isEmpty()) {
            return out;
        }
        out.add(pts.get(0));
        for (int i = 0; i + 1 < pts.size(); i++) {
            double[] a = pts.get(i);
            double[] b = pts.get(i + 1);
            double seg = Math.hypot(b[0] - a[0], b[2] - a[2]);
            if (seg < 1e-6) {
                continue;
            }
            int n = (int) Math.floor(seg / every);
            for (int k = 1; k <= n; k++) {
                double t = (double) k * every / seg;
                double x = a[0] + (b[0] - a[0]) * t;
                double z = a[2] + (b[2] - a[2]) * t;
                double interpY = a[1] + (b[1] - a[1]) * t;
                double gy = world != null ? standY(world, (int) Math.floor(x), (int) Math.floor(z), interpY, height, vehicle) : Double.NaN;
                out.add(new double[]{x, Double.isNaN(gy) ? interpY : gy, z});
            }
            out.add(new double[]{b[0], b[1], b[2]});
        }
        return out;
    }

    static List<double[]> resample(List<double[]> pts, double every) {
        return resample(null, pts, every, 2);
    }

    /**
     * 实时车道分析：沿道路垂直横截面扫描左右路缘，识别 1~4 车道、玩家当前车道与推荐变道方向。
     */
    public static LaneInfo analyzeLanes(ClientLevel level, double px, double py, double pz,
                                        double headingX, double headingZ,
                                        int upcomingTurn, double turnDist) {
        if (level == null) {
            return null;
        }
        return analyzeLanes(new ClientLevelWorld(level), px, py, pz, headingX, headingZ, upcomingTurn, turnDist);
    }

    static LaneInfo analyzeLanes(GridWorld world, double px, double py, double pz,
                                 double headingX, double headingZ,
                                 int upcomingTurn, double turnDist) {
        double hLen = Math.hypot(headingX, headingZ);
        if (hLen < 1e-4) {
            headingX = 0.0;
            headingZ = 1.0;
        } else {
            headingX /= hLen;
            headingZ /= hLen;
        }
        // 右手法向量：面对 (hx, hz) 时，右侧为 (-hz, hx)
        double rx = -headingZ;
        double rz = headingX;

        int maxScan = 12;
        int leftClear = 0;
        double curY = py;
        for (int s = 1; s <= maxScan; s++) {
            int bx = (int) Math.floor(px - rx * s);
            int bz = (int) Math.floor(pz - rz * s);
            double ny = standY(world, bx, bz, curY, 3, true);
            if (Double.isNaN(ny) || Math.abs(ny - curY) > 0.6) {
                break;
            }
            // 若玩家当前在铺装路面上，遇到草坪/泥土即视为路肩边界
            if (s > 1 && world.isRoadSurface((int) Math.floor(px), (int) Math.floor(py) - 1, (int) Math.floor(pz))
                    && !world.isRoadSurface(bx, (int) Math.floor(ny) - 1, bz)) {
                break;
            }
            leftClear = s;
            curY = ny;
        }
        int rightClear = 0;
        curY = py;
        for (int s = 1; s <= maxScan; s++) {
            int bx = (int) Math.floor(px + rx * s);
            int bz = (int) Math.floor(pz + rz * s);
            double ny = standY(world, bx, bz, curY, 3, true);
            if (Double.isNaN(ny) || Math.abs(ny - curY) > 0.6) {
                break;
            }
            if (s > 1 && world.isRoadSurface((int) Math.floor(px), (int) Math.floor(py) - 1, (int) Math.floor(pz))
                    && !world.isRoadSurface(bx, (int) Math.floor(ny) - 1, bz)) {
                break;
            }
            rightClear = s;
            curY = ny;
        }

        int roadWidth = leftClear + rightClear + 1;
        int laneCount = roadWidth < 5 ? 1 : (roadWidth < 9 ? 2 : (roadWidth < 13 ? 3 : 4));
        // 玩家在横截面上的归一化位置 [0..1]（0=最左，1=最右）
        double frac = roadWidth <= 1 ? 0.5 : (double) leftClear / Math.max(1.0, (double) (roadWidth - 1));
        int currentLane = Math.max(0, Math.min(laneCount - 1, (int) Math.floor(frac * laneCount)));

        int[] arrows = new int[laneCount];
        int recMask = 0;
        if (laneCount == 1) {
            arrows[0] = upcomingTurn == LaneInfo.TURN_LEFT ? LaneInfo.ARROW_LEFT
                    : (upcomingTurn == LaneInfo.TURN_RIGHT ? LaneInfo.ARROW_RIGHT
                    : (upcomingTurn == LaneInfo.TURN_UTURN ? LaneInfo.ARROW_UTURN : LaneInfo.ARROW_STRAIGHT));
            recMask = 1;
        } else if (laneCount == 2) {
            arrows[0] = LaneInfo.ARROW_LEFT | LaneInfo.ARROW_STRAIGHT;
            arrows[1] = LaneInfo.ARROW_STRAIGHT | LaneInfo.ARROW_RIGHT;
            if (upcomingTurn == LaneInfo.TURN_LEFT || upcomingTurn == LaneInfo.TURN_UTURN) {
                arrows[0] = upcomingTurn == LaneInfo.TURN_UTURN ? LaneInfo.ARROW_UTURN : LaneInfo.ARROW_LEFT;
                recMask = 1;
            } else if (upcomingTurn == LaneInfo.TURN_RIGHT || upcomingTurn == LaneInfo.TURN_ARRIVE) {
                arrows[1] = LaneInfo.ARROW_RIGHT;
                recMask = 2;
            } else {
                recMask = 3; // 双车道均可直行
            }
        } else if (laneCount == 3) {
            arrows[0] = upcomingTurn == LaneInfo.TURN_UTURN ? LaneInfo.ARROW_UTURN : LaneInfo.ARROW_LEFT;
            arrows[1] = LaneInfo.ARROW_STRAIGHT;
            arrows[2] = LaneInfo.ARROW_STRAIGHT | LaneInfo.ARROW_RIGHT;
            if (upcomingTurn == LaneInfo.TURN_LEFT || upcomingTurn == LaneInfo.TURN_UTURN) {
                recMask = 1;
            } else if (upcomingTurn == LaneInfo.TURN_RIGHT || upcomingTurn == LaneInfo.TURN_ARRIVE) {
                arrows[2] = LaneInfo.ARROW_RIGHT;
                recMask = 4;
            } else {
                recMask = 2 | 4; // 中间与右侧车道直行
            }
        } else {
            arrows[0] = upcomingTurn == LaneInfo.TURN_UTURN ? LaneInfo.ARROW_UTURN : LaneInfo.ARROW_LEFT;
            arrows[1] = LaneInfo.ARROW_STRAIGHT;
            arrows[2] = LaneInfo.ARROW_STRAIGHT;
            arrows[3] = LaneInfo.ARROW_RIGHT;
            if (upcomingTurn == LaneInfo.TURN_LEFT || upcomingTurn == LaneInfo.TURN_UTURN) {
                recMask = 1;
            } else if (upcomingTurn == LaneInfo.TURN_RIGHT || upcomingTurn == LaneInfo.TURN_ARRIVE) {
                recMask = 8;
            } else {
                recMask = 2 | 4; // 中间双直行车道
            }
        }

        boolean ok = (recMask & (1 << currentLane)) != 0;
        String distPrefix = turnDist > 2.0 && turnDist < 120.0 ? I18n.tr("metronav.lane.ahead_prefix", Math.round(turnDist)) : "";
        String hint;
        if (upcomingTurn == LaneInfo.TURN_LEFT) {
            hint = I18n.tr(ok ? "metronav.lane.left_keep" : "metronav.lane.left_change", distPrefix);
        } else if (upcomingTurn == LaneInfo.TURN_RIGHT) {
            hint = I18n.tr(ok ? "metronav.lane.right_keep" : "metronav.lane.right_change", distPrefix);
        } else if (upcomingTurn == LaneInfo.TURN_UTURN) {
            hint = I18n.tr(ok ? "metronav.lane.uturn_keep" : "metronav.lane.uturn_change", distPrefix);
        } else if (upcomingTurn == LaneInfo.TURN_ARRIVE) {
            hint = I18n.tr(ok ? "metronav.lane.arrive_keep" : "metronav.lane.arrive_change", distPrefix);
        } else {
            hint = I18n.tr(ok ? "metronav.lane.straight_keep" : "metronav.lane.straight_change", laneCount);
        }
        return new LaneInfo(laneCount, currentLane, arrows, recMask, roadWidth, upcomingTurn, turnDist, hint);
    }

    private static double polyLength(List<double[]> pts) {
        double d = 0;
        for (int i = 0; i + 1 < pts.size(); i++) {
            double[] a = pts.get(i);
            double[] b = pts.get(i + 1);
            d += Math.hypot(b[0] - a[0], b[2] - a[2]);
        }
        return d;
    }

    private static final class Entry {
        final double f;
        final long key;
        final int gx, gz;
        final double y;
        final double g;
        final int dirX, dirZ;
        final int depth;

        Entry(long key, double f, int gx, int gz, double y, double g, int dirX, int dirZ, int depth) {
            this.key = key;
            this.f = f;
            this.gx = gx;
            this.gz = gz;
            this.y = y;
            this.g = g;
            this.dirX = dirX;
            this.dirZ = dirZ;
            this.depth = depth;
        }
    }
}
