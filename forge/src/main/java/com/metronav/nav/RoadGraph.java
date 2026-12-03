package com.metronav.nav;

import com.metronav.MetroNavConfig;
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
                    || id.contains("terracotta")
                    || id.contains("brick")
                    || id.contains("gravel")
                    || id.contains("quartz")
                    || id.contains("basalt")
                    || id.contains("wool");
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

        Result(List<double[]> points, double rawLength, int visited, int spacing, boolean vehicle) {
            this(points, rawLength, visited, spacing, vehicle, false);
        }

        Result(List<double[]> points, double rawLength, int visited, int spacing, boolean vehicle, boolean partial) {
            this.points = points;
            this.rawLength = rawLength;
            this.visited = visited;
            this.spacing = spacing;
            this.vehicle = vehicle;
            this.partial = partial;
        }
    }

    public static boolean TRACE = false;

    private static final double MAX_HORIZON = 216.0;
    private static final long MAX_SEARCH_NANOS = 60_000_000L; // 单次寻路硬上限 60ms，兼顾高架桥长距规划与零卡顿
    private static final double STEP_TOL = 0.16;
    private static final double WALL_PENALTY = 0.65;
    private static final double HEURISTIC_WEIGHT = 1.15;
    private static final int[] STAND_DY_ORDER = {0, -1, 1, -2, 2, -3, -4, 3, -5, -6};
    /** 驾车模式严格锁定当前高架/地面高程层，只允许 ±1 格连续坡道，绝不穿透桥面掉到下层道路。 */
    private static final int[] DRIVE_DY_ORDER = {0, -1, 1};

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
        return findPath(new ClientLevelWorld(level), profile, ax, ay, az, bx, by, bz,
                cfg.roadSpacing, cfg.roadMaxNodes, headingX, headingZ);
    }

    static Result findPath(GridWorld world, Profile profile, double ax, double ay, double az,
                           double bx, double by, double bz, int configSpacing, int configMaxNodes) {
        return findPath(world, profile, ax, ay, az, bx, by, bz, configSpacing, configMaxNodes, Double.NaN, Double.NaN);
    }

    static Result findPath(GridWorld world, Profile profile, double ax, double ay, double az,
                           double bx, double by, double bz, int configSpacing, int configMaxNodes,
                           double headingX, double headingZ) {
        if (world == null) {
            return null;
        }
        double straight = Math.hypot(bx - ax, bz - az);
        if (straight < 1.0) {
            return null;
        }
        if (!world.hasChunk((int) Math.floor(ax) >> 4, (int) Math.floor(az) >> 4)) {
            return null;
        }

        boolean goalLoaded = world.hasChunk((int) Math.floor(bx) >> 4, (int) Math.floor(bz) >> 4);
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
            double margin = Math.min(72.0, 28.0 + span * 0.25 + attempt * 18.0);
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
            List<double[]> simplified = simplify(world, outcome.path, profile);
            List<double[]> points = resample(world, simplified, profile.vehicle ? 10.0 : 8.0, profile.height, profile.vehicle);
            if (outcome.appendDest) {
                double[] tail = points.get(points.size() - 1);
                if (Math.hypot(bx - tail[0], bz - tail[2]) > 1.5) {
                    points.add(new double[]{bx, by, bz});
                }
            }
            if (points.size() < 2) {
                continue;
            }
            Result res = new Result(points, polyLength(outcome.path), w.visited, spacing, profile.vehicle, outcome.partial);
            if (!outcome.partial) {
                trace("ok full spacing=" + spacing + " pts=" + points.size() + " visited=" + w.visited);
                return res;
            }
            if (bestPartial == null) {
                bestPartial = res;
            }
        }
        return bestPartial;
    }

    /**
     * 快速实时撞墙检测：检查从玩家当前位置朝目标点前进最多 18 格的直线上是否存在墙体、围栏或水域。
     * 用于导航进行中发现路径被遮挡时及时重算。
     */
    public static boolean isPathBlocked(ClientLevel level, double ax, double ay, double az,
                                        double bx, double by, double bz) {
        if (level == null) {
            return false;
        }
        return isPathBlocked(new ClientLevelWorld(level), ax, ay, az, bx, by, bz, Profile.WALK);
    }

    static boolean isPathBlocked(GridWorld world, double ax, double ay, double az,
                                 double bx, double by, double bz, Profile profile) {
        double dx = bx - ax;
        double dz = bz - az;
        double dist = Math.hypot(dx, dz);
        if (dist < 2.2) {
            return false;
        }
        double checkDist = Math.min(dist, 18.0);
        int steps = Math.max(2, (int) Math.ceil(checkDist * 2.0));
        double y = ay;
        double stepUp = profile.stepUp + STEP_TOL;
        double stepDown = profile.stepDown + STEP_TOL;
        double half = 0.30;
        for (int s = 1; s <= steps; s++) {
            double d = checkDist * s / steps;
            double xf = ax + dx * (d / dist);
            double zf = az + dz * (d / dist);
            int cx = (int) Math.floor(xf);
            int cz = (int) Math.floor(zf);
            if (!world.hasChunk(cx >> 4, cz >> 4)) {
                return false; // 未加载区块不误判为撞墙
            }
            double ny = footprintY(world, xf, zf, y, half, profile.height);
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

        double y(int gx, int gz, double refY) {
            int refBucket = (int) Math.floor(refY);
            long key = packCellY(gx - gx0, gz - gz0, refBucket);
            Double c = yCache.get(key);
            if (c != null) {
                return c;
            }
            double v = nodeY(world, wx(gx), wx(gz), refY, profile);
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
            int blocked = 0;
            if (!isNeighborOpen(world, wx + 1, by, wz)) blocked++;
            if (!isNeighborOpen(world, wx - 1, by, wz)) blocked++;
            if (!isNeighborOpen(world, wx, by, wz + 1)) blocked++;
            if (!isNeighborOpen(world, wx, by, wz - 1)) blocked++;
            double pen = blocked * WALL_PENALTY;
            wallCache.put(key, pen);
            return pen;
        }

        long stateKey(int gx, int gz, double y) {
            return packCellY(gx - gx0, gz - gz0, (int) Math.round(y));
        }

        private static long packCellY(int lx, int lz, int y) {
            return (((long) (lx & 0xFFFFF)) << 40)
                    | (((long) (lz & 0xFFFFF)) << 20)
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
        if (profile.vehicle && half == 1) {
            // 十字 5 格校验：完整覆盖 3 格车宽同时比 9 格快近一倍，高架长距搜索更充裕
            int[][] cross = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] c : cross) {
                double y = standY(world, wx + c[0], wz + c[1], center, profile.height, true);
                if (Double.isNaN(y) || Math.abs(y - center) > 1.0 + STEP_TOL) {
                    return Double.NaN;
                }
            }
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
        int base = (int) Math.floor(refY);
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
            for (int r = 0; r <= maxRing; r++) {
                SnapResult best = null;
                double bestD2 = Double.MAX_VALUE;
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
                        if (d2 < bestD2) {
                            bestD2 = d2;
                            best = new SnapResult(gx, gz, y);
                        }
                    }
                }
                if (best != null) {
                    return best;
                }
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
                double my = nodeY(w.world, cx + dx * k, cz + dz * k, prevY, w.profile);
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
                double midY = nodeY(w.world, cx + dx, cz + dz, curY, w.profile);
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
        SnapResult startSnap = snapWalkable(w, ax, ay, az, w.spacing == 1 ? 5 : 3, Double.NaN);
        if (startSnap == null) {
            return null;
        }
        SnapResult goalSnap = goalLoaded
                ? snapWalkable(w, bx, by, bz, w.spacing == 1 ? 6 : 4, startSnap.y)
                : null;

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
        Entry bestProgress = startEntry;
        double bestGoalDist = startGoalDist;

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
            if (dGoal < bestGoalDist) {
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
                    // 驾车模式：不惩罚高架桥/立交高程，允许顺滑上下坡道；增加转向与逆行惩罚保持主路顺直
                    climbPen = dy > 0.25 ? (dy * 0.65) : (dy < -0.25 ? (-dy * 0.45) : 0.0);
                    if (!w.world.isRoadSurface(w.wx(nx), (int) Math.floor(ny) - 1, w.wx(nz))) {
                        offRoadPen = 1.6;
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
            int limit = Math.min(pts.size() - 1, i + 40);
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

    /** 检查采样点 (xf, zf) 周围 half 半径四个角全部可站立，防止任何斜线擦撞墙角。 */
    private static double footprintY(GridWorld world, double xf, double zf, double refY,
                                     double half, int height) {
        int x0 = (int) Math.floor(xf - half);
        int x1 = (int) Math.floor(xf + half);
        int z0 = (int) Math.floor(zf - half);
        int z1 = (int) Math.floor(zf + half);
        double centerY = standY(world, (int) Math.floor(xf), (int) Math.floor(zf), refY, height);
        if (Double.isNaN(centerY)) {
            return Double.NaN;
        }
        for (int bx = x0; bx <= x1; bx++) {
            for (int bz = z0; bz <= z1; bz++) {
                double cy = standY(world, bx, bz, centerY, height);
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

    /** 从 a 直线走到 b 是否全程安全（严格 AND 检查玩家安全宽度，绝不切墙角）。 */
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
        // 0.42 格半宽确保拉直后的路径与所有墙角至少保持安全余量
        double half = profile.width > 1 ? (profile.width * 0.5) : 0.42;
        for (int s = 1; s <= steps; s++) {
            double t = (double) s / steps;
            double xf = a[0] + dx * t;
            double zf = a[2] + dz * t;
            double ny = footprintY(world, xf, zf, y, half, profile.height);
            if (Double.isNaN(ny) || ny > maxAllowedY) {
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
        String distPrefix = turnDist > 2.0 && turnDist < 120.0 ? ("前方 " + Math.round(turnDist) + "m ") : "";
        String hint;
        if (upcomingTurn == LaneInfo.TURN_LEFT) {
            hint = ok ? (distPrefix + "左转 · 保持左侧车道") : (distPrefix + "左转 · 请向左变道");
        } else if (upcomingTurn == LaneInfo.TURN_RIGHT) {
            hint = ok ? (distPrefix + "右转 · 保持右侧车道") : (distPrefix + "右转 · 请向右变道");
        } else if (upcomingTurn == LaneInfo.TURN_UTURN) {
            hint = ok ? (distPrefix + "掉头 · 保持最左车道") : (distPrefix + "掉头 · 请靠最左车道");
        } else if (upcomingTurn == LaneInfo.TURN_ARRIVE) {
            hint = ok ? (distPrefix + "到达 · 请靠右减速停车") : (distPrefix + "到达 · 请向右靠边");
        } else {
            hint = ok ? (laneCount + "车道 · 保持当前车道直行") : (laneCount + "车道 · 请并入中间直行车道");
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
