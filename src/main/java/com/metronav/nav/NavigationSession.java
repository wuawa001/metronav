package com.metronav.nav;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import com.metronav.MetroNavSounds;
import com.metronav.MtrBridge;
import com.metronav.map.PersonalPlaceStore;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class NavigationSession {
    private static final NavigationSession INSTANCE = new NavigationSession();
    private static final long MAX_LOG_BYTES = 2L * 1024L * 1024L;
    private static final ExecutorService LOG_EXEC = new ThreadPoolExecutor(
            1, 1, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128),
            r -> {
                Thread t = new Thread(r, "metronav-debuglog");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardPolicy()
    );
    private int debugTick = 0;

    /** 仅写入日志文件 logs/metronav-debug.log，不再向玩家聊天框刷屏输出诊断数据。 */
    public static void toast(String msg) {
        debugLog(msg);
    }

    private static final boolean DEBUG_LOG = Boolean.getBoolean("metronav.debug");

    /** 仅在 -Dmetronav.debug=true 开启时异步写 logs/metronav-debug.log，平时零磁盘 I/O。 */
    public static void debugLog(String msg) {
        if (!DEBUG_LOG) {
            return;
        }
        final String line = System.currentTimeMillis() + " " + msg + System.lineSeparator();
        final Path logPath;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameDirectory == null) {
                return;
            }
            logPath = mc.gameDirectory.toPath().resolve("logs").resolve("metronav-debug.log");
        } catch (Throwable ignored) {
            return;
        }
        try {
            LOG_EXEC.execute(() -> {
                try {
                    Files.createDirectories(logPath.getParent());
                    if (Files.exists(logPath) && Files.size(logPath) > MAX_LOG_BYTES) {
                        Path rotated = logPath.resolveSibling("metronav-debug.log.1");
                        Files.move(logPath, rotated, StandardCopyOption.REPLACE_EXISTING);
                    }
                    Files.write(logPath, line.getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public static NavigationSession get() {
        return INSTANCE;
    }

    public static final class Waypoint {
        public final double x, y, z;
        public final int kind; // RoutePlanner.WALK / METRO
        public final int legIndex;
        public final double radius;
        public final double speed;
        public final int lineColor;
        public final String lineName;
        public final String title;
        public final String action;
        public final boolean area;
        public final boolean transfer;
        public final boolean disconnected;
        public final double areaMinX, areaMinZ, areaMaxX, areaMaxZ;

        Waypoint(double x, double y, double z, int kind, int legIndex, double radius, double speed,
                 int lineColor, String lineName, String title, String action,
                 boolean area, boolean transfer, double areaMinX, double areaMinZ, double areaMaxX, double areaMaxZ) {
            this(x, y, z, kind, legIndex, radius, speed, lineColor, lineName, title, action,
                    area, transfer, false, areaMinX, areaMinZ, areaMaxX, areaMaxZ);
        }

        Waypoint(double x, double y, double z, int kind, int legIndex, double radius, double speed,
                 int lineColor, String lineName, String title, String action,
                 boolean area, boolean transfer, boolean disconnected,
                 double areaMinX, double areaMinZ, double areaMaxX, double areaMaxZ) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.kind = kind;
            this.legIndex = legIndex;
            this.radius = radius;
            this.speed = speed;
            this.lineColor = lineColor;
            this.lineName = lineName;
            this.title = title;
            this.action = action;
            this.area = area;
            this.transfer = transfer;
            this.disconnected = disconnected;
            this.areaMinX = areaMinX;
            this.areaMinZ = areaMinZ;
            this.areaMaxX = areaMaxX;
            this.areaMaxZ = areaMaxZ;
        }

        public double distanceTo3D(Waypoint other) {
            double dx = x - other.x;
            double dy = y - other.y;
            double dz = z - other.z;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        public double distanceTo(double px, double pz) {
            double dx = x - px;
            double dz = z - pz;
            return Math.sqrt(dx * dx + dz * dz);
        }

        public double distanceTo(Waypoint other) {
            return distanceTo(other.x, other.z);
        }

        public boolean isMetro() {
            return kind == RoutePlanner.METRO;
        }

        public boolean isDrive() {
            return kind == RoutePlanner.DRIVE;
        }

    }

    public static final class LegView {
        public final int kind;
        public final String name;
        public final int color;
        public final long routeId;
        public final List<double[]> trackPoints;
        public final double plannedDistance;
        public final boolean roadDisconnected;
        public final double roadGapMeters;

        LegView(int kind, String name, int color) {
            this(kind, name, color, 0L, null, 0.0, false, 0.0);
        }

        LegView(int kind, String name, int color, long routeId) {
            this(kind, name, color, routeId, null, 0.0, false, 0.0);
        }

        LegView(int kind, String name, int color, long routeId, List<double[]> trackPoints) {
            this(kind, name, color, routeId, trackPoints, 0.0, false, 0.0);
        }

        LegView(int kind, String name, int color, long routeId, List<double[]> trackPoints,
                double plannedDistance, boolean roadDisconnected, double roadGapMeters) {
            this.kind = kind;
            this.name = name;
            this.color = color;
            this.routeId = routeId;
            this.trackPoints = (trackPoints == null || trackPoints.isEmpty())
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(trackPoints));
            this.plannedDistance = plannedDistance;
            this.roadDisconnected = roadDisconnected;
            this.roadGapMeters = roadGapMeters;
        }
    }

    public LegView legAt(int index) {
        return (index >= 0 && index < legs.size()) ? legs.get(index) : null;
    }

    /**
     * 乘车提示：把「现在是哪一站、还有几站、要不要下车换乘」一次算好，
     * HUD 只负责显示。借鉴 HowToGo 的 TransitStep：上车提示由步行段的 action 承担
     * （进站即完成步行段），所以这里只有「坐车中 / 快到站 / 到站」三态。
     */
    public static final class TransitCue {
        public enum Phase { RIDE, APPROACH, ALIGHT }

        public final Phase phase;
        public final String lineName;
        /** 下一站名字。 */
        public final String next;
        /** 本段终点站（往哪个方向）。 */
        public final String terminus;
        /** 还有几站到终点站（含下一站）。 */
        public final int stopsRemaining;
        public final String text;
        /** 下车后要换乘的线路（没有就是 null）。 */
        public final String hint;

        TransitCue(Phase phase, String lineName, String next, String terminus, int stopsRemaining,
                   String text, String hint) {
            this.phase = phase;
            this.lineName = lineName;
            this.next = next;
            this.terminus = terminus;
            this.stopsRemaining = stopsRemaining;
            this.text = text;
            this.hint = hint;
        }
    }

    private final List<Waypoint> waypoints = new ArrayList<>();
    private final List<LegView> legs = new ArrayList<>();
    /** 和 waypoints 一一对应：这个航点属于哪个车站（步行航点 = 0）。
     *  用它判断「计划的最后一点是不是目标站」——比拿坐标比靠谱，站点区中心会偏。 */
    private final List<Long> waypointStation = new ArrayList<>();
    private int nextIndex = 0;
    private boolean active = false;
    private boolean arrived = false;
    private String destinationName = "";
    private int generation = 0;
    /** 整条路线的水平链长（相邻航点 xz 距离之和），用来算进度。 */
    private double chain = 0;
    /** cum[i] = 从 0 号航点走到 i 号航点的累计链长；用来把「整段剩余」换算成「到第 k 个点还有多远」。 */
    private double[] cum = new double[0];
    private double[] segScale = new double[0];
    private double[] tailTravelSec = new double[0];
    private int[] tailBoardings = new int[0];
    private int[] tailTransfers = new int[0];
    private boolean offRoute = false;
    private int offRouteTicks = 0;
    private boolean roadDisconnectedEnd = false;
    private double roadGapMeters = 0.0;

    /** 站区包围盒最多认多远：MTR 的 station area 是玩家手画的，大站能画到 500x200 格。 */
    private static final double AREA_CLAMP = 120.0;
    /** 终点站到达半径上限：长站台离站中心远，但也不能远到吃掉隔壁站。 */
    private static final double FINAL_RADIUS_CAP = 80.0;
    /** 越走越远连续这么多 tick，就认定这个路点够不着，跳过它（1 秒）。 */
    private static final int STUCK_TICKS = 20;
    /** 距离再也不减少（撞墙、水边、悬崖）多久就跳过这个路点：近处 2 秒、远处 10 秒。 */
    private static final int NO_PROGRESS_NEAR_TICKS = 40;
    private static final double NO_PROGRESS_NEAR_BLOCKS = 32.0;
    private static final int NO_PROGRESS_FAR_TICKS = 200;
    private static final double NO_PROGRESS_FAR_BLOCKS = 200.0;
    /** 自动重规划的冷却（3 秒）与次数上限。 */
    private static final int REPLAN_COOLDOWN_TICKS = 60;
    private static final int MAX_REPLANS = 6;

    /** 当前航点的最近距离 + 越走越远的连续 tick（卡住判定用）。 */
    private double bestDist = Double.MAX_VALUE;
    private int awayTicks = 0;
    /** 距离上次变小以来过了多少 tick（撞墙判定用）。 */
    private int progressTicks = 0;
    /** 自动重规划需要的上下文：线网索引 + 终点坐标（从 Plan 里抄下来）。 */
    private RailwayIndex index;
    /** 规划目标站（0 = 目的地不是车站）。 */
    private long destStationId;
    private double destX, destY, destZ;
    private int tickCounter = 0;
    private int replans = 0;
    private int lastReplanTick = -100000;
    private double lastReplanX, lastReplanZ;
    /** 步行实时避障续算状态：不刷屏、不重置整条路线，只原地刷新当前步行段。 */
    private int lastWalkReplanTick = -100000;
    private double lastWalkReplanX = Double.NaN, lastWalkReplanZ = Double.NaN;
    // 地铁到站/换乘提前一站预警与屏幕横幅状态
    private int lastAlertState = -1;
    private String alertTitle = null;
    private String alertSub = null;
    private int alertColor = 0;
    private long alertUntilMs = 0L;
    private int blockedTicks = 0;
    private int elevMismatchTicks = 0;
    private int lastWalkLegChecked = -1;
    private static final int WALK_REPLAN_COOLDOWN_TICKS = 60;
    public double totalDistance;
    public double estSeconds;
    private int lastNextStationWpIdx = -1;

    private NavigationSession() {}

    public void startMixed(RailwayIndex index, RoutePlanner.Plan plan) {
        stop();
        if (plan == null || plan.legs.isEmpty()) {
            return;
        }
        boolean destNamed = plan.destinationName != null && !plan.destinationName.isEmpty();
        destinationName = destNamed ? plan.destinationName : I18n.tr("metronav.common.destination");
        this.index = index;
        this.destStationId = plan.destStationId;
        // 终点以「规划时点下去的那个点」为准：legs 的最后一点有可能早一个站
        // （站台数据缺失、站外换乘结尾、线路末段没解析出来），那会让导航在上一站就报到达。
        if (plan.destX != 0 || plan.destZ != 0) {
            destX = plan.destX;
            destY = plan.destY;
            destZ = plan.destZ;
        } else if (!plan.legs.isEmpty() && !plan.legs.get(plan.legs.size() - 1).points.isEmpty()) {
            RoutePlanner.Leg endLeg = plan.legs.get(plan.legs.size() - 1);
            double[] dp = endLeg.points.get(endLeg.points.size() - 1);
            destX = dp[0];
            destY = dp[1];
            destZ = dp[2];
        }
        boolean seenMetroLeg = false;
        roadDisconnectedEnd = false;
        roadGapMeters = 0.0;
        for (int li = 0; li < plan.legs.size(); li++) {
            RoutePlanner.Leg leg = plan.legs.get(li);
            RoutePlanner.Leg next = li + 1 < plan.legs.size() ? plan.legs.get(li + 1) : null;
            boolean isLastLeg = li == plan.legs.size() - 1;
            if (leg.isDrive() && leg.roadDisconnected && isLastLeg) {
                roadDisconnectedEnd = true;
                roadGapMeters = leg.roadGapMeters;
            }
            if (leg.isDrive() && leg.points.isEmpty() && leg.roadDisconnected) {
                String lineName = I18n.tr("metronav.common.drive");
                String title = destNamed ? destinationName : I18n.tr("metronav.nav.drive_title");
                String action = I18n.tr("metronav.nav.drive_no_road_hint");
                waypoints.add(new Waypoint(destX, destY, destZ, RoutePlanner.DRIVE, li,
                        MetroNavConfig.get().driveArrivalRadius, Math.max(4.0, leg.speed),
                        RoutePlanner.DRIVE_COLOR, lineName, title, action,
                        false, false, true, 0, 0, 0, 0));
                waypointStation.add(0L);
                legs.add(new LegView(leg.kind, leg.name, leg.color, leg.routeId, leg.trackPoints,
                        leg.distance, leg.roadDisconnected, leg.roadGapMeters));
                continue;
            }
            for (int i = 0; i < leg.points.size(); i++) {
                double[] p = leg.points.get(i);
                boolean isFirstOfPlan = waypoints.isEmpty();
                boolean isLastOfPlan = isLastLeg && i == leg.points.size() - 1;
                boolean isLastPointOfLeg = i == leg.points.size() - 1;
                String title;
                String action;
                String lineName;
                int lineColor;
                boolean area = false;
                boolean transfer = false;
                double radiusOverride = 0;
                double aminX = 0;
                double aminZ = 0;
                double amaxX = 0;
                double amaxZ = 0;

                if (leg.isMetro()) {
                    String station = i < leg.stationNames.size() ? leg.stationNames.get(i) : leg.name;
                    title = station;
                    lineName = NavText.lineName(leg.name, leg.express);
                    lineColor = leg.color;
                    if (i < leg.stationIds.size()) {
                        RailwayIndex.StationNode sn = index.stations.get(leg.stationIds.get(i));
                        if (sn != null) {
                            // 站区原样用会把邻站吞运来：人站在目的地前一站，已经在「市政府」的巨型站区里，于是提前一站报「已到达」。这里夹到站中心 ±AREA_CLAMP，且终点站干脆不认站区（必须真的到站）。
                            aminX = Math.max(sn.minX, sn.x - AREA_CLAMP);
                            aminZ = Math.max(sn.minZ, sn.z - AREA_CLAMP);
                            amaxX = Math.min(sn.maxX, sn.x + AREA_CLAMP);
                            amaxZ = Math.min(sn.maxZ, sn.z + AREA_CLAMP);
                            area = !isLastOfPlan;
                            if (isLastOfPlan) {
                                double halfDiag = Math.hypot((sn.maxX - sn.minX) / 2.0, (sn.maxZ - sn.minZ) / 2.0);
                                radiusOverride = Math.min(Math.max(radiusOverride, halfDiag), FINAL_RADIUS_CAP);
                            }
                        }
                    }
                    if (isLastOfPlan) {
                        action = I18n.tr("metronav.nav.arrive_dest", station);
                    } else if (i == 0) {
                        String withDir = NavText.lineName(leg.name, leg.express) + directionSuffix(index, leg);
                        if (!isFirstOfPlan && seenMetroLeg) {
                            transfer = true;
                            action = I18n.tr("metronav.nav.transfer_at", station, withDir);
                        } else {
                            action = I18n.tr("metronav.nav.board_at", station, withDir);
                        }
                    } else {
                        action = I18n.tr("metronav.nav.pass_station", station);
                    }
                } else if (leg.isDrive()) {
                    lineName = I18n.tr("metronav.common.drive");
                    lineColor = RoutePlanner.DRIVE_COLOR;
                    if (next != null && next.isMetro()) {
                        title = leg.name;
                        action = I18n.tr("metronav.nav.drive_transfer", leg.name,
                                NavText.lineName(next.name, next.express) + directionSuffix(index, next));
                        if (!next.stationIds.isEmpty()) {
                            RailwayIndex.StationNode sn = index.stations.get(next.stationIds.get(0));
                            if (sn != null) {
                                aminX = Math.max(sn.minX, sn.x - AREA_CLAMP);
                                aminZ = Math.max(sn.minZ, sn.z - AREA_CLAMP);
                                amaxX = Math.min(sn.maxX, sn.x + AREA_CLAMP);
                                amaxZ = Math.min(sn.maxZ, sn.z + AREA_CLAMP);
                                area = true;
                            }
                        }
                    } else {
                        title = destNamed ? destinationName : I18n.tr("metronav.nav.drive_title");
                        action = destNamed ? I18n.tr("metronav.nav.drive_to", destinationName) : I18n.tr("metronav.nav.drive_follow");
                    }
                } else {
                    title = leg.name;
                    lineName = I18n.tr("metronav.common.walk");
                    lineColor = RoutePlanner.WALK_COLOR;
                    // 最后一段步行：整段都要说「步行至目的地 X」。
                    // 以前只有最后一个路点带这句，其余路点显示光秃秃的「步行」，
                    // 玩家走进最后一段后 HUD 上半行就只剩两个字。
                    if (isLastLeg) {
                        action = destNamed ? I18n.tr("metronav.nav.walk_to_dest_named", destinationName) : I18n.tr("metronav.nav.walk_to_dest");
                    } else if (next != null && next.isMetro()) {
                        action = I18n.tr("metronav.nav.walk_board", leg.name,
                                NavText.lineName(next.name, next.express) + directionSuffix(index, next));
                        // As soon as the player enters the station's footprint, the walk leg
                        // is done and navigation advances (no need to reach the track).
                        if (!next.stationIds.isEmpty()) {
                            RailwayIndex.StationNode sn = index.stations.get(next.stationIds.get(0));
                            if (sn != null) {
                                aminX = Math.max(sn.minX, sn.x - AREA_CLAMP);
                                aminZ = Math.max(sn.minZ, sn.z - AREA_CLAMP);
                                amaxX = Math.min(sn.maxX, sn.x + AREA_CLAMP);
                                amaxZ = Math.min(sn.maxZ, sn.z + AREA_CLAMP);
                                area = true;
                            }
                        }
                    } else {
                        action = I18n.tr("metronav.common.walk");
                    }
                }

                double radius = radiusOverride > 0 ? radiusOverride : (leg.isMetro()
                        ? MetroNavConfig.get().arrivalRadius
                        : (leg.isDrive()
                            ? MetroNavConfig.get().driveArrivalRadius
                            : MetroNavConfig.get().walkArrivalRadius));
                waypoints.add(new Waypoint(p[0], p[1], p[2], leg.kind, li, radius, leg.speed,
                        lineColor, lineName, title, action, area, transfer, aminX, aminZ, amaxX, amaxZ));
                waypointStation.add(leg.isMetro() && i < leg.stationIds.size() ? leg.stationIds.get(i) : 0L);
            }
            legs.add(new LegView(leg.kind, leg.name, leg.color, leg.routeId, leg.trackPoints,
                    leg.distance, leg.roadDisconnected, leg.roadGapMeters));
            if (leg.isMetro()) {
                seenMetroLeg = true;
            }
        }
        appendTailToDestination();
        StringBuilder dump = new StringBuilder("startMixed dest=(")
                .append(Math.round(destX)).append(",").append(Math.round(destZ))
                .append(") name=").append(destinationName).append(" wps=").append(waypoints.size())
                .append(" autoRoad=").append(MetroNavConfig.get().autoRoad)
                .append(" viaRoads=").append(plan.viaRoads);
        for (int i = 0; i < waypoints.size() && i < 40; i++) {
            Waypoint w = waypoints.get(i);
            if (!w.isMetro()) {
                continue;
            }
            dump.append(" | ").append(i).append(":").append(w.title)
                .append("(").append(Math.round(w.x)).append(",").append(Math.round(w.z)).append(")")
                .append(" d=").append(Math.round(Math.hypot(w.x - destX, w.z - destZ)));
        }
        debugLog(dump.toString());
        StringBuilder brief = new StringBuilder("plan:");
        for (LegView lv : legs) {
            brief.append(" ").append(lv.name);
        }
        if (!waypoints.isEmpty()) {
            brief.append(" | ").append(I18n.tr("metronav.common.end")).append(" ").append(destinationName).append(" d=")
                 .append(Math.round(Math.hypot(waypoints.get(waypoints.size() - 1).x - destX,
                         waypoints.get(waypoints.size() - 1).z - destZ)));
        }
        toast(brief.toString());
        active = true;
        arrived = false;
        nextIndex = 0;
        generation++;
        offRoute = false;
        offRouteTicks = 0;
        blockedTicks = 0;
        elevMismatchTicks = 0;
        lastWalkLegChecked = -1;
        lastWalkReplanTick = -100000;
        lastWalkReplanX = Double.NaN;
        lastWalkReplanZ = Double.NaN;
        lastAlertState = -1;
        alertTitle = null;
        alertSub = null;
        alertUntilMs = 0L;
        lastNextStationWpIdx = -1;
        recomputeChain();
        // 错站兜底追加步行尾段时同步纳入总里程，彻底消除「剩余里程 > 总里程」倒挂
        totalDistance = Math.max(plan.totalDistance, chain);
        estSeconds = Math.max(plan.estSeconds, tailTravelSec.length > 0 ? tailTravelSec[0] : 0.0);
        try {
            Minecraft mc = Minecraft.getInstance();
            PersonalPlaceStore.get().recordRecent(mc, destinationName, destX, destY, destZ, destStationId);
            syncMtrMute(mc);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 兜底：如果最后一个航点离真正要去的地方还差得远（> max(8, 半径)），补一段步行过去。
     *
     * <p>没有这一步时，只要 legs 的最后一点停在上一站（站台数据缺失、换乘结尾、线路末段没解析出来），
     * HUD 就会在那一站报「已到达目的地」——人还在车上，离目的地还有几百米。
     * 到达判定必须以「点下去的那个点」为锚，而不是以「计划最后生成的航点」为锚。
     */
    private void appendTailToDestination() {
        if (waypoints.isEmpty() || roadDisconnectedEnd) {
            return;
        }
        int lastIdx = waypoints.size() - 1;
        Waypoint last = waypoints.get(lastIdx);
        boolean lastIsMetro = last.isMetro();
        long lastStation = lastIdx < waypointStation.size() ? waypointStation.get(lastIdx) : 0L;

        // 情况一：计划本该停在这个站，但最后一点是别的站 → 少了一站，补到目标站
        boolean endsAtWrongStation = lastIsMetro && destStationId != 0 && lastStation != destStationId;
        double gap = Math.hypot(last.x - destX, last.z - destZ);
        if (!endsAtWrongStation && gap <= Math.max(8.0, last.radius)) {
            return;
        }

        double tx = destX;
        double ty = destY;
        double tz = destZ;
        if (endsAtWrongStation && index != null) {
            RailwayIndex.StationNode sn = index.stations.get(destStationId);
            if (sn != null) {
                tx = sn.x;
                ty = sn.y;
                tz = sn.z;
            }
        }
        Minecraft mc = Minecraft.getInstance();
        List<double[]> pts = mc != null && mc.level != null
                ? WalkPlanner.path(mc.level, last.x, last.y, last.z, tx, ty, tz)
                : WalkPlanner.straightPath(null, last.x, last.y, last.z, tx, ty, tz);
        if (pts.size() < 2) {
            return;
        }
        double speed = MetroNavConfig.get().walkSpeedMps;
        for (int i = 1; i < pts.size(); i++) {
            double[] p = pts.get(i);
            waypoints.add(new Waypoint(p[0], p[1], p[2], RoutePlanner.WALK, legs.size(), 4.0, speed,
                    RoutePlanner.WALK_COLOR, I18n.tr("metronav.common.walk"), destinationName,
                    destinationName.isEmpty() ? I18n.tr("metronav.nav.walk_to_dest") : I18n.tr("metronav.nav.walk_to_dest_named", destinationName),
                    false, false, 0, 0, 0, 0));
            waypointStation.add(0L);
        }
        double tailLen = WalkPlanner.pathLength(pts);
        legs.add(new LegView(RoutePlanner.WALK, I18n.tr("metronav.common.walk"), RoutePlanner.WALK_COLOR,
                0L, null, tailLen, false, 0.0));
        debugLog("appendTail: endsAtWrongStation=" + endsAtWrongStation
                + " lastStation=" + lastStation + " want=" + destStationId
                + " gap=" + Math.round(gap) + " m, added " + (pts.size() - 1) + " walk points");
    }

    /**
     * Queries the route's destination terminal in the travel direction from MTR data,
     * returning a suffix like " 往 机场 方向" or " 环线" (or "" when unknown).
     */
    private String directionSuffix(RailwayIndex index, RoutePlanner.Leg leg) {
        RailwayIndex.RouteNode rn = index.routes.get(leg.routeId);
        if (rn == null || rn.stationIds.size() < 2 || leg.stationIds.size() < 2) {
            return "";
        }
        if (rn.circular) {
            return I18n.tr("metronav.nav.dir_loop");
        }
        long board = leg.stationIds.get(0);
        long next = leg.stationIds.get(1);
        int bi = rn.stationIds.indexOf(board);
        int ni = rn.stationIds.indexOf(next);
        if (bi < 0 || ni < 0) {
            return "";
        }
        long destId = ni > bi ? rn.stationIds.get(rn.stationIds.size() - 1) : rn.stationIds.get(0);
        RailwayIndex.StationNode dest = index.stations.get(destId);
        if (dest == null) {
            return "";
        }
        return I18n.tr("metronav.nav.dir_toward", dest.name);
    }

    public void stop() {
        active = false;
        arrived = false;
        waypoints.clear();
        waypointStation.clear();
        legs.clear();
        nextIndex = 0;
        chain = 0;
        offRoute = false;
        offRouteTicks = 0;
        roadDisconnectedEnd = false;
        roadGapMeters = 0.0;
        blockedTicks = 0;
        elevMismatchTicks = 0;
        lastWalkLegChecked = -1;
        lastWalkReplanTick = -100000;
        lastWalkReplanX = Double.NaN;
        lastWalkReplanZ = Double.NaN;
        lastAlertState = -1;
        alertTitle = null;
        alertSub = null;
        alertUntilMs = 0L;
        lastNextStationWpIdx = -1;
        MetroNavSounds.stopActive(Minecraft.getInstance());
        MetroNavSounds.syncMtrAnnouncementSuppression(false);
    }

    private void syncMtrMute(Minecraft client) {
        boolean shouldMute = active && !arrived
                && MetroNavConfig.get().muteMtrAnnouncements
                && client != null && client.player != null && client.level != null
                && !MetroNavSounds.isMtrConfigScreenOpen(client);
        MetroNavSounds.syncMtrAnnouncementSuppression(shouldMute);
    }

    public boolean hasActiveAlert() {
        return active && alertTitle != null && System.currentTimeMillis() < alertUntilMs;
    }

    public String alertTitle() {
        return alertTitle;
    }

    public String alertSub() {
        return alertSub;
    }

    public int alertColor() {
        return alertColor;
    }

    public long alertRemainingMs() {
        return Math.max(0L, alertUntilMs - System.currentTimeMillis());
    }

    private void recomputeChain() {
        chain = 0;
        int n = waypoints.size();
        cum = new double[n];
        segScale = new double[n];
        tailTravelSec = new double[n];
        tailBoardings = new int[n];
        tailTransfers = new int[n];
        // 对每个路段按 plannedDistance / 折线弦长求和做比例对齐，且不把跨段换乘跳变计入里程，
        // 确保总里程与各分段里程之和 100% 一致（消除联运少算 ~88m 的偏差）。
        int legCount = legs.size();
        double[] legChordSum = new double[legCount];
        for (int i = 0; i + 1 < n; i++) {
            Waypoint a = waypoints.get(i);
            Waypoint b = waypoints.get(i + 1);
            if (a.legIndex == b.legIndex && a.legIndex >= 0 && a.legIndex < legCount) {
                legChordSum[a.legIndex] += a.isMetro() ? a.distanceTo(b) : a.distanceTo3D(b);
            }
        }
        double[] legScale = new double[legCount];
        for (int li = 0; li < legCount; li++) {
            LegView lv = legs.get(li);
            if (lv != null && lv.plannedDistance > 0.0 && legChordSum[li] > 1e-6) {
                legScale[li] = lv.plannedDistance / legChordSum[li];
            } else {
                legScale[li] = 1.0;
            }
        }
        for (int i = 0; i + 1 < n; i++) {
            Waypoint a = waypoints.get(i);
            Waypoint b = waypoints.get(i + 1);
            double seg = 0.0;
            if (a.legIndex == b.legIndex) {
                double sc = (a.legIndex >= 0 && a.legIndex < legCount) ? legScale[a.legIndex] : 1.0;
                segScale[i] = sc;
                seg = (a.isMetro() ? a.distanceTo(b) : a.distanceTo3D(b)) * sc;
            } else {
                segScale[i] = 0.0;
            }
            chain += seg;
            cum[i + 1] = chain;
        }
        if (n == 1) {
            cum[0] = 0;
        }
        for (int i = n - 2; i >= 0; i--) {
            Waypoint a = waypoints.get(i);
            Waypoint b = waypoints.get(i + 1);
            double seg = Math.max(0.0, cum[i + 1] - cum[i]);
            tailTravelSec[i] = tailTravelSec[i + 1] + seg / speedOf(b);
        }
        int bAcc = 0;
        int tAcc = 0;
        for (int i = n - 1; i >= 0; i--) {
            Waypoint w = waypoints.get(i);
            if (w.isMetro()) {
                boolean legStart = i == 0 || waypoints.get(i - 1).legIndex != w.legIndex;
                if (legStart) {
                    if (w.transfer) {
                        tAcc++;
                    } else if (i == 0 || !waypoints.get(i - 1).isMetro()) {
                        bAcc++;
                    }
                }
            }
            tailBoardings[i] = bAcc;
            tailTransfers[i] = tAcc;
        }
    }

    /** 当前导航的末段驾车路径是否因目的地位于草地/非铺装路面而在路边断开。 */
    public boolean isRoadDisconnectedEnd() {
        return active && roadDisconnectedEnd;
    }

    /** 末段驾车路径断开点距实际目标点的剩余距离（米）。 */
    public double roadGapMeters() {
        return roadGapMeters;
    }

    /** 当前所在路段是否为无连通道路/路边断开的驾车段（提示下车步行，不画绿线）。 */
    public boolean isCurrentLegRoadDisconnected() {
        if (!active || nextIndex >= waypoints.size()) return false;
        Waypoint cur = waypoints.get(nextIndex);
        if (!cur.isDrive()) return false;
        if (cur.disconnected) return true;
        LegView lv = legAt(cur.legIndex);
        return lv != null && lv.roadDisconnected;
    }

    public double currentLegRoadGapMeters() {
        if (!active || nextIndex >= waypoints.size()) return 0.0;
        Waypoint cur = waypoints.get(nextIndex);
        LegView lv = legAt(cur.legIndex);
        return lv != null ? lv.roadGapMeters : roadGapMeters;
    }

    public boolean isActive() {
        return active;
    }

    /** 每次开始导航递增；HUD 用它重置箭头滤波，避免新导航从上一次的方向慢慢拧过来。 */
    public int generation() {
        return generation;
    }

    public boolean isArrived() {
        return active && arrived;
    }

    public String destinationName() {
        return destinationName;
    }

    public Waypoint currentTarget() {
        return active && nextIndex < waypoints.size() ? waypoints.get(nextIndex) : null;
    }

    /** Returns the line name of the next transfer station, including across out-of-station walk transfer legs. */
    public String upcomingTransfer() {
        if (!active || nextIndex >= waypoints.size()) {
            return null;
        }
        if (nextIndex + 1 < waypoints.size() && waypoints.get(nextIndex + 1).transfer) {
            return waypoints.get(nextIndex + 1).lineName;
        }
        Waypoint cur = waypoints.get(nextIndex);
        if (cur.isMetro()) {
            boolean lastOfLeg = (nextIndex + 1 >= waypoints.size())
                    || waypoints.get(nextIndex + 1).legIndex != cur.legIndex;
            if (lastOfLeg) {
                for (int i = nextIndex + 1; i < waypoints.size(); i++) {
                    Waypoint w = waypoints.get(i);
                    if (w.isMetro()) {
                        return w.transfer ? w.lineName : null;
                    }
                    if (w.isDrive()) {
                        break;
                    }
                }
            }
        }
        return null;
    }

    public List<Waypoint> remainingWaypoints() {
        List<Waypoint> out = new ArrayList<>();
        if (!active) {
            return out;
        }
        for (int i = nextIndex; i < waypoints.size(); i++) {
            out.add(waypoints.get(i));
        }
        return out;
    }

    /** 整条路线的水平链长。 */
    public double chainLength() {
        return chain;
    }

    /** 当前是否判定为偏离路线（HUD 会换成警告提示）。 */
    public boolean offRoute() {
        return active && offRoute;
    }

    public int currentIndex() {
        return nextIndex;
    }

    public Waypoint waypointAt(int index) {
        return index >= 0 && index < waypoints.size() ? waypoints.get(index) : null;
    }

    /** 从头到尾一共有多少个航点。 */
    public int waypointCount() {
        return waypoints.size();
    }

    /** Returns [stationId, routeId] for the next upcoming metro boarding station, or null if none. */
    public long[] upcomingMetroBoardInfo() {
        int upIdx = upcomingStationIndex();
        if (upIdx < 0 || upIdx >= waypoints.size() || upIdx >= waypointStation.size()) {
            return null;
        }
        long sid = waypointStation.get(upIdx);
        if (sid == 0L) {
            return null;
        }
        Waypoint wp = waypoints.get(upIdx);
        long rid = (wp.legIndex >= 0 && wp.legIndex < legs.size()) ? legs.get(wp.legIndex).routeId : 0L;
        return new long[]{sid, rid};
    }

    /** Returns the line name for the upcoming metro boarding waypoint, or empty string. */
    public String upcomingMetroLineName() {
        int upIdx = upcomingStationIndex();
        if (upIdx < 0 || upIdx >= waypoints.size()) {
            return "";
        }
        Waypoint wp = waypoints.get(upIdx);
        return wp.lineName != null ? wp.lineName : "";
    }

    /** Hotkey action: immediately plan and start navigation to saved Home. */
    public static void triggerQuickHome(Minecraft mc) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        PersonalPlaceStore.Entry home = PersonalPlaceStore.get().getHome(mc);
        if (home == null) {
            mc.player.displayClientMessage(Component.literal(I18n.tr("metronav.key.no_home")), true);
            return;
        }
        double dist = Math.hypot(home.x - mc.player.getX(), home.z - mc.player.getZ());
        if (dist < 4.0) {
            mc.player.displayClientMessage(Component.literal(I18n.tr("metronav.map.status.near_personal", home.name)), true);
            return;
        }
        RailwayIndex idx = MtrBridge.available() ? MtrBridge.buildRailwayIndex() : new RailwayIndex();
        double ty = (Double.isFinite(home.y) && home.y >= -128.0 && home.y <= 512.0)
                ? home.y
                : WalkPlanner.surfaceY(mc.level, home.x, home.z, mc.player.getY());
        RoutePlanner.Plan p = RoutePlanner.planMixed(
                idx, mc.level,
                mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                home.x, ty, home.z, MetroNavConfig.get()
        );
        if (p != null && !p.legs.isEmpty()) {
            p.destinationName = home.name;
            INSTANCE.startMixed(idx, p);
            mc.player.displayClientMessage(Component.literal(
                    I18n.tr("metronav.key.home_started", home.name, NavText.duration(p.estSeconds))), true);
        } else {
            mc.player.displayClientMessage(Component.literal(I18n.tr("metronav.map.status.plan_failed")), true);
        }
    }

    /** Hotkey action: stop active navigation if running, otherwise toggle HUD visibility. */
    public static void triggerStopOrToggleHud(Minecraft mc) {
        if (mc == null || mc.player == null) {
            return;
        }
        if (INSTANCE.isActive()) {
            INSTANCE.stop();
            mc.player.displayClientMessage(Component.literal(I18n.tr("metronav.key.nav_stopped")), true);
        } else {
            MetroNavConfig cfg = MetroNavConfig.get();
            cfg.hudEnabled = !cfg.hudEnabled;
            MetroNavConfig.save();
            mc.player.displayClientMessage(Component.literal(I18n.tr("metronav.settings.status_toggle",
                    I18n.tr("metronav.settings.hud"),
                    I18n.tr(cfg.hudEnabled ? "metronav.common.on" : "metronav.common.off"))), true);
        }
    }

    /** nextIndex 之后第一个地铁站航点的下标；没有就是 -1。 */
    public int upcomingStationIndex() {
        if (!active) {
            return -1;
        }
        for (int i = nextIndex; i < waypoints.size(); i++) {
            if (waypoints.get(i).isMetro()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 沿路线走到第 {@code index} 个航点还有多远。
     *
     * <p>直接拿「到当前这个 12 格小路点的直线距离」当提示会得到「距车站 10 米」这种废话，
     * 所以要沿链长换算：整段剩余 − 该点之后的剩余链长。
     */
    public double distanceAhead(int index, double px, double pz) {
        if (!active || index < 0 || index >= waypoints.size() || cum.length != waypoints.size()) {
            return 0;
        }
        double tail = chain - cum[index];
        return Math.max(0.0, remainingDistance(px, pz) - tail);
    }

    /**
     * 乘车提示。只有在「当前目标就是地铁站航点」时才有意义——
     * 步行段返回 null，由读出台退回到普通指路文案。
     */
    public TransitCue transitCue() {
        return transitCue(Double.NaN, Double.NaN, Double.NaN);
    }

    /**
     * 带玩家位置的乘车提示：站名以「你现在离哪个站最近」为准。
     * 计划里的站名是按距离/序号落下来的，数据一歪就是「到了大风说石碧」；
     * 物理上最近的站才是真的在那儿。
     */
    public TransitCue transitCue(double px, double py, double pz) {
        if (!active || nextIndex >= waypoints.size()) {
            return null;
        }
        Waypoint cur = waypoints.get(nextIndex);
        String hereName = null;
        if (index != null && !Double.isNaN(px)) {
            RailwayIndex.StationNode near = index.nearest(px, py, pz, 70);
            long sid = nextIndex < waypointStation.size() ? waypointStation.get(nextIndex) : 0L;
            if (near != null && sid == near.id) {
                hereName = near.name;
            }
        }
        if (!cur.isMetro()) {
            return null;
        }
        int li = cur.legIndex;
        int legStart = -1;
        int legEnd = -1;
        for (int i = 0; i < waypoints.size(); i++) {
            Waypoint w = waypoints.get(i);
            if (w.legIndex != li || !w.isMetro()) {
                continue;
            }
            if (legStart < 0) {
                legStart = i;
            }
            legEnd = i;
        }
        if (legStart < 0 || legEnd < legStart) {
            return null;
        }
        String terminus = waypoints.get(legEnd).title;
        int hops = legEnd - nextIndex;      // 还要坐几站到终点站（含下一站）
        String next = nextIndex + 1 <= legEnd ? waypoints.get(nextIndex + 1).title : terminus;

        // 下车后要接的下一段地铁（支持站内换乘与经站外步行衔接的换乘）
        String transferLine = null;
        String transferTerminus = null;
        int nextMetroStart = -1;
        for (int i = legEnd + 1; i < waypoints.size(); i++) {
            Waypoint w = waypoints.get(i);
            if (w.isMetro()) {
                if (w.legIndex != li) {
                    nextMetroStart = i;
                }
                break;
            }
            if (w.isDrive()) {
                break;
            }
        }
        if (nextMetroStart >= 0) {
            Waypoint after = waypoints.get(nextMetroStart);
            transferLine = after.lineName;
            int end2 = nextMetroStart;
            for (int i = nextMetroStart; i < waypoints.size(); i++) {
                Waypoint w = waypoints.get(i);
                if (!w.isMetro() || w.legIndex != after.legIndex) {
                    break;
                }
                end2 = i;
            }
            transferTerminus = waypoints.get(end2).title;
        }

        String hint = null;
        String text;
        TransitCue.Phase phase;
        String here = hereName != null ? hereName : cur.title;
        // 「到站」必须是「人已经在这个站」，且校验垂直高度差防止地下站正上方地表误判到站。
        double toCur = Double.isNaN(px) ? 0.0 : Math.hypot(cur.x - px, cur.z - pz);
        boolean yOk = Double.isNaN(py) || Double.isNaN(cur.y) || Math.abs(cur.y - py) <= 18.0;
        boolean atCur = !Double.isNaN(px) && toCur <= 24.0 && yOk;
        if (hops <= 0 && atCur) {
            phase = TransitCue.Phase.ALIGHT;
            if (transferLine != null) {
                String dirPart = transferTerminus != null ? I18n.tr("metronav.nav.dir_toward", transferTerminus) : "";
                text = I18n.tr("metronav.nav.cue_alight_transfer", here, transferLine, dirPart);
                hint = I18n.tr("metronav.nav.cue_transfer_hint", transferLine);
            } else {
                text = I18n.tr("metronav.nav.cue_alight", here);
            }
        } else if (hops <= 0) {
            // 当前目标就是本段要下车的站：这时才说「准备下车 / 换乘」，
            // 站名必须是这一站（cur），不是它的下一站——否则在上一站就会念出换乘站的站名。
            phase = TransitCue.Phase.APPROACH;
            if (transferLine != null) {
                String dirPart = transferTerminus != null ? I18n.tr("metronav.nav.dir_toward", transferTerminus) : "";
                text = I18n.tr("metronav.nav.cue_approach_transfer", here, transferLine, dirPart);
                hint = I18n.tr("metronav.nav.cue_transfer_hint", transferLine);
            } else {
                text = I18n.tr("metronav.nav.cue_approach", here);
            }
        } else {
            phase = TransitCue.Phase.RIDE;
            // 当前目标站就是下一站；「还有几站」含它自己
            text = I18n.tr("metronav.nav.cue_next_stops", cur.title, hops + 1, terminus);
        }
        return new TransitCue(phase, cur.lineName, next, terminus, hops, text, hint);
    }

    /**
     * 玩家到「当前这一段」的横向偏离距离。t<0 / t>1 时退化为到端点的距离，
     * 这样走到路线尽头之外也能算出一个合理的偏离量。
     */
    private double crossTrack(double px, double pz) {
        if (nextIndex >= waypoints.size()) {
            return 0;
        }
        Waypoint a = waypoints.get(nextIndex);
        if (nextIndex + 1 >= waypoints.size()) {
            return a.distanceTo(px, pz);
        }
        Waypoint b = waypoints.get(nextIndex + 1);
        double vx = b.x - a.x;
        double vz = b.z - a.z;
        double len2 = vx * vx + vz * vz;
        if (len2 < 1e-6) {
            return a.distanceTo(px, pz);
        }
        double t = ((px - a.x) * vx + (pz - a.z) * vz) / len2;
        if (t <= 0) {
            return a.distanceTo(px, pz);
        }
        if (t >= 1) {
            return b.distanceTo(px, pz);
        }
        return Math.abs((px - a.x) * vz - (pz - a.z) * vx) / Math.sqrt(len2);
    }

    private boolean insideArea(Waypoint w, double px, double pz) {
        return w.area && px >= w.areaMinX - 1.0 && px <= w.areaMaxX + 1.0
                && pz >= w.areaMinZ - 1.0 && pz <= w.areaMaxZ + 1.0;
    }

    public void tick(Minecraft client) {
        MetroNavSounds.tick(client);
        syncMtrMute(client);
        if (!active) {
            return;
        }
        if (client == null || client.player == null || client.level == null) {
            stop();
            return;
        }
        debugTick++;
        if (debugTick % 40 == 0) {
            debugLog("tick nextIndex=" + nextIndex + "/" + waypoints.size()
                    + (nextIndex < waypoints.size()
                        ? " cur=(" + Math.round(waypoints.get(nextIndex).x) + "," + Math.round(waypoints.get(nextIndex).y)
                          + "," + Math.round(waypoints.get(nextIndex).z) + ") r=" + waypoints.get(nextIndex).radius
                          + " area=" + waypoints.get(nextIndex).area
                          + " player=(" + Math.round(client.player.getX()) + "," + Math.round(client.player.getY())
                          + "," + Math.round(client.player.getZ()) + ")"
                        : ""));
        }
        double px = client.player.getX();
        double py = client.player.getVehicle() != null ? client.player.getVehicle().getY() : client.player.getY();
        double pz = client.player.getZ();
        tickCounter++;
        // 先于航点推进触发地铁到站预警，避免高速列车一步跨过下车站导致到站播报与横幅被静默跳过
        updateMetroArrivalAlert(client, px, pz);
        while (nextIndex < waypoints.size()) {
            Waypoint w = waypoints.get(nextIndex);
            if (isReached(w, px, py, pz) || isPassed(w, nextIndex, px, py, pz)) {
                nextIndex++;
                resetStuck();
            } else {
                break;
            }
        }
        if (nextIndex >= waypoints.size()) {
            arrived = true;
            offRoute = false;
            MetroNavSounds.syncMtrAnnouncementSuppression(false);
            return;
        }
        skipIfWalkingAway(px, pz);
        updateMetroArrivalAlert(client, px, pz);
        updateOffRoute(px, pz);
        maybeRefreshWalkAvoidance(client, px, py, pz);
        maybeReplan(client, px, pz);
    }

    /** 地铁提前一站预警 + 到达下车/换乘站提示音与屏幕横幅，防止挂机坐过站。 */
    private void updateMetroArrivalAlert(Minecraft client, double px, double pz) {
        if (!MetroNavConfig.get().arrivalAlertEnabled || nextIndex >= waypoints.size()) {
            return;
        }
        Waypoint cur = waypoints.get(nextIndex);
        if (!cur.isMetro()) {
            return;
        }
        int legId = cur.legIndex;
        int legStartIdx = nextIndex;
        while (legStartIdx > 0 && waypoints.get(legStartIdx - 1).legIndex == legId) {
            legStartIdx--;
        }
        int alightIdx = nextIndex;
        while (alightIdx + 1 < waypoints.size() && waypoints.get(alightIdx + 1).legIndex == legId) {
            alightIdx++;
        }
        Waypoint alightWp = waypoints.get(alightIdx);
        int stopsLeft = alightIdx - nextIndex;
        double distToAlight = alightWp.distanceTo(px, pz);

        // 判断列车是否已驶离上一站站区（避免玩家还在起始站台等车时提前误报下一站）
        boolean departedPrev = false;
        if (nextIndex > legStartIdx) {
            Waypoint prevWp = waypoints.get(nextIndex - 1);
            double span = prevWp.distanceTo(cur.x, cur.z);
            double departDist = Math.min(48.0, Math.max(24.0, span * 0.25));
            departedPrev = prevWp.distanceTo(px, pz) >= departDist && !insideArea(prevWp, px, pz);
        }

        Waypoint nextLegWp = (alightIdx + 1 < waypoints.size()) ? waypoints.get(alightIdx + 1) : null;
        boolean isTransfer = nextLegWp != null && nextLegWp.isMetro();
        String nextLine = isTransfer ? nextLegWp.lineName : null;

        int preKey = legId * 10 + 1;
        int arriveKey = legId * 10 + 2;
        long now = System.currentTimeMillis();

        // 1. 到达下车站/换乘站附近：报出具体站名与换乘线路 + 立刻下车横幅
        double arriveDist = Math.max(58.0, alightWp.radius + 16.0);
        String alightTitle = cleanLineName(alightWp.title);
        String nextLineClean = nextLine != null ? cleanLineName(nextLine) : null;
        if (stopsLeft == 0 && (distToAlight <= arriveDist || insideArea(alightWp, px, pz))) {
            if (lastAlertState != arriveKey) {
                lastAlertState = arriveKey;
                List<String> txLines = collectTransferLines(alightIdx, cur.lineName, nextLine);
                alertTitle = I18n.tr(isTransfer ? "metronav.nav.alert_arrived_transfer" : "metronav.nav.alert_arrived", alightTitle);
                alertSub = isTransfer
                        ? I18n.tr("metronav.nav.alert_arrived_transfer_sub", nextLineClean)
                        : I18n.tr("metronav.nav.alert_arrived_sub", cleanLineName(destinationName));
                alertColor = cur.lineColor;
                alertUntilMs = now + 6000L;
                MetroNavSounds.announce(client,
                        isTransfer ? MetroNavSounds.Kind.ARRIVED_TRANSFER : MetroNavSounds.Kind.ARRIVED_ALIGHT,
                        alightWp.title, txLines, nextLine,
                        true, 1.0F, 1.50F);
            }
            return;
        }

        // 2. 下一站即为下车站/换乘站（stopsLeft == 0 且已驶离上一站，或距目标站 <= 220m）
        if (stopsLeft == 0 && (departedPrev || distToAlight <= 220.0)) {
            if (lastAlertState != preKey && lastAlertState != arriveKey) {
                lastAlertState = preKey;
                List<String> txLines = collectTransferLines(alightIdx, cur.lineName, nextLine);
                alertTitle = I18n.tr(isTransfer ? "metronav.nav.alert_pre_transfer" : "metronav.nav.alert_pre", alightTitle);
                alertSub = isTransfer
                        ? I18n.tr("metronav.nav.alert_pre_transfer_sub", nextLineClean)
                        : (!txLines.isEmpty()
                            ? I18n.tr("metronav.nav.alert_pre_sub_tx", String.join("、", txLines))
                            : I18n.tr("metronav.nav.alert_pre_sub", cleanLineName(destinationName)));
                alertColor = cur.lineColor;
                alertUntilMs = now + 6000L;
                MetroNavSounds.announce(client,
                        isTransfer ? MetroNavSounds.Kind.PRE_TRANSFER : MetroNavSounds.Kind.PRE_ALIGHT,
                        alightWp.title, txLines, nextLine,
                        true, 0.9F, 1.18F);
            }
            return;
        }

        // 3. 常规中途下一站报站（驶离前站前往普通经停站时，报出下一站名与该站可换乘路线）
        if (stopsLeft >= 1 && departedPrev && lastNextStationWpIdx != nextIndex) {
            lastNextStationWpIdx = nextIndex;
            List<String> txLines = collectTransferLines(nextIndex, cur.lineName, null);
            alertTitle = I18n.tr("metronav.nav.alert_next_station", cleanLineName(cur.title));
            alertSub = !txLines.isEmpty()
                    ? I18n.tr("metronav.nav.alert_next_station_tx", String.join("、", txLines), stopsLeft)
                    : I18n.tr("metronav.nav.alert_next_station_sub", stopsLeft);
            alertColor = cur.lineColor;
            alertUntilMs = now + 5000L;
            MetroNavSounds.announce(client, MetroNavSounds.Kind.NEXT_STATION,
                    cur.title, txLines, null,
                    false, 0.0F, 1.0F);
        }
    }

    /** 车厢动态 LCD 报站条轻量只读快照（仅在航点/路线变化时重建，渲染帧零分配）。 */
    public static final class PidsView {
        public final int lineColor;
        public final String[] stopNames;
        public final int nextSlot;
        public final int targetSlot;
        public final boolean targetIsTransfer;
        public final boolean hasHiddenMid;
        public final String[] nextTxLabels;
        public final int[] nextTxColors;

        PidsView(int lineColor, String[] stopNames, int nextSlot, int targetSlot,
                 boolean targetIsTransfer, boolean hasHiddenMid, String[] nextTxLabels, int[] nextTxColors) {
            this.lineColor = lineColor;
            this.stopNames = stopNames;
            this.nextSlot = nextSlot;
            this.targetSlot = targetSlot;
            this.targetIsTransfer = targetIsTransfer;
            this.hasHiddenMid = hasHiddenMid;
            this.nextTxLabels = nextTxLabels;
            this.nextTxColors = nextTxColors;
        }
    }

    /** 为当前地铁段构建最多 4 站的动态 LCD 滑动窗口（仅在航点推进或重新规划时调用）。 */
    public PidsView buildPidsView() {
        if (!active || arrived || nextIndex < 0 || nextIndex >= waypoints.size()) {
            return null;
        }
        Waypoint cur = waypoints.get(nextIndex);
        if (!cur.isMetro()) {
            return null;
        }
        int legId = cur.legIndex;
        int startIdx = nextIndex;
        while (startIdx > 0 && waypoints.get(startIdx - 1).legIndex == legId) {
            startIdx--;
        }
        int endIdx = nextIndex;
        while (endIdx + 1 < waypoints.size() && waypoints.get(endIdx + 1).legIndex == legId) {
            endIdx++;
        }
        int count = endIdx - startIdx + 1;
        if (count < 2) {
            return null;
        }
        int[] indices;
        int nextSlot;
        int targetSlot;
        boolean hasHiddenMid = false;
        if (count <= 4) {
            indices = new int[count];
            for (int i = 0; i < count; i++) {
                indices[i] = startIdx + i;
            }
            nextSlot = nextIndex - startIdx;
            targetSlot = count - 1;
        } else if (nextIndex == startIdx) {
            indices = new int[]{startIdx, startIdx + 1, startIdx + 2, endIdx};
            nextSlot = 0;
            targetSlot = 3;
            hasHiddenMid = (endIdx > startIdx + 3);
        } else if (nextIndex >= endIdx - 1) {
            int base = endIdx - 3;
            indices = new int[]{base, base + 1, base + 2, endIdx};
            nextSlot = nextIndex - base;
            targetSlot = 3;
        } else {
            indices = new int[]{nextIndex - 1, nextIndex, nextIndex + 1, endIdx};
            nextSlot = 1;
            targetSlot = 3;
            hasHiddenMid = (endIdx > nextIndex + 2);
        }
        String[] names = new String[indices.length];
        for (int i = 0; i < indices.length; i++) {
            String rawTitle = cleanLineName(waypoints.get(indices[i]).title);
            names[i] = rawTitle.isEmpty() ? NavText.station(waypoints.get(indices[i]).title) : rawTitle;
        }
        Waypoint afterLeg = (endIdx + 1 < waypoints.size()) ? waypoints.get(endIdx + 1) : null;
        boolean targetIsTransfer = afterLeg != null && afterLeg.isMetro();
        String preferredLine = (nextIndex == endIdx && targetIsTransfer) ? afterLeg.lineName : null;

        List<String> txLines = collectTransferLines(nextIndex, cur.lineName, preferredLine);
        String[] txLabels = new String[txLines.size()];
        int[] txColors = new int[txLines.size()];
        for (int i = 0; i < txLines.size(); i++) {
            txLabels[i] = txLines.get(i);
            txColors[i] = resolveStationLineColor(nextIndex, txLines.get(i),
                    (preferredLine != null && i == 0 && afterLeg != null) ? afterLeg.lineColor : 0x3B82F6);
        }
        return new PidsView(cur.lineColor, names, nextSlot, targetSlot, targetIsTransfer, hasHiddenMid, txLabels, txColors);
    }

    private int resolveStationLineColor(int wpIdx, String lineLabel, int fallbackRgb) {
        if (index != null && wpIdx >= 0 && wpIdx < waypointStation.size()) {
            long stId = waypointStation.get(wpIdx);
            java.util.Set<Long> rids = index.routesAtStation.get(stId);
            if (rids != null) {
                String wantBase = baseLineName(lineLabel);
                for (Long rid : rids) {
                    RailwayIndex.RouteNode rn = index.routes.get(rid);
                    if (rn != null && rn.name != null && baseLineName(cleanLineName(rn.name)).equals(wantBase)) {
                        if (rn.color != 0) {
                            return rn.color;
                        }
                    }
                }
            }
        }
        return fallbackRgb != 0 ? fallbackRgb : 0x3B82F6;
    }

    /** 读取某航点车站经过的全部可换乘线路（自动排除当前线、合并上下行与快慢车、按线路号排序，最多 4 条）。 */
    private List<String> collectTransferLines(int wpIdx, String currentLine, String preferredLine) {
        List<String> result = new ArrayList<>();
        String curBase = baseLineName(currentLine);
        String prefClean = cleanLineName(preferredLine);
        String prefBase = baseLineName(prefClean);
        if (!prefClean.isEmpty() && !prefBase.equals(curBase)) {
            result.add(prefClean);
        }
        if (index == null || wpIdx < 0 || wpIdx >= waypointStation.size()) {
            return result;
        }
        long stId = waypointStation.get(wpIdx);
        if (stId == 0L) {
            return result;
        }
        java.util.Set<Long> rids = index.routesAtStation.get(stId);
        if (rids == null || rids.isEmpty()) {
            return result;
        }
        java.util.Map<String, String> byBase = new java.util.LinkedHashMap<>();
        for (Long rid : rids) {
            RailwayIndex.RouteNode rn = index.routes.get(rid);
            if (rn == null || rn.name == null || rn.name.isEmpty()) {
                continue;
            }
            String clean = cleanLineName(rn.name);
            String base = baseLineName(clean);
            if (clean.isEmpty() || base.equals(curBase) || (!prefBase.isEmpty() && base.equals(prefBase))) {
                continue;
            }
            // 同线既有普车又有快车时，在可换乘清单里保留简洁主线名（如 5号线），避免重复播报「5号线、5号线快车」
            if (!byBase.containsKey(base) || !rn.express) {
                byBase.put(base, rn.express ? base : clean);
            }
        }
        List<String> others = new ArrayList<>(byBase.values());
        others.sort((a, b) -> {
            int na = extractLineNum(a);
            int nb = extractLineNum(b);
            if (na != nb) return Integer.compare(na, nb);
            return a.compareTo(b);
        });
        for (String ln : others) {
            if (result.size() >= 4) {
                break;
            }
            if (!result.contains(ln)) {
                result.add(ln);
            }
        }
        return result;
    }

    private static String cleanLineName(String raw) {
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

    private static String baseLineName(String raw) {
        return NavText.baseLineName(cleanLineName(raw));
    }

    private static int extractLineNum(String s) {
        if (s == null) return 9999;
        int n = 0;
        boolean found = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                n = n * 10 + (c - '0');
                found = true;
            } else if (found) {
                break;
            }
        }
        return found ? n : 9999;
    }

    /**
     * 偏离路线判定。
     *
     * <p>为什么不直接每帧比对：玩家正常走路也会有 10 格以内的摆动（贴墙、绕树、跳下去再爬上来），
     * 一超阈值就报警会把正常玩家烦死；所以要求「连续 N tick 都偏出走廊」才认。
     *
     * <p>为什么坐地铁时不判：车站之间是直线距离，实际轨道是弯的、还会爬坡下坡，
     * 列车走在中途离这条直线几十格是常态，这时候报「已偏离路线」纯属添乱。
     */
    private void updateOffRoute(double px, double pz) {
        MetroNavConfig cfg = MetroNavConfig.get();
        Waypoint cur = waypoints.get(nextIndex);
        boolean riding = cur.isMetro();
        boolean nearStation = insideArea(cur, px, pz);
        double limit = Math.max(cfg.offRouteWarnBlocks, cur.radius * 6.0);
        boolean off = !riding && !nearStation && crossTrack(px, pz) > limit;
        if (off) {
            offRouteTicks++;
        } else {
            offRouteTicks = 0;
        }
        offRoute = !riding && offRouteTicks >= Math.max(1, cfg.offRouteWarnTicks);
    }

    private void resetStuck() {
        bestDist = Double.MAX_VALUE;
        awayTicks = 0;
        progressTicks = 0;
        lastSkipCheckX = Double.NaN;
        lastSkipCheckZ = Double.NaN;
    }

    private double lastSkipCheckX = Double.NaN;
    private double lastSkipCheckZ = Double.NaN;

    /**
     * 越走越远就跳过这个路点。
     *
     * <p>「在原地转圈」的根子：玩家绕墙/踩水/下坡走，横向出了走廊 → isPassed 不认（它要求横向 24 格内）→ 当前航点永远是身后那个点 → 箭头一直指回去 → 玩家往回走 → 又指向前 → 反复。
     * 这里给的判据是「你在离这个点越来越远」，那这个点就不可能再被「走到」了，跳过它（12 格一个的小路点跳过没任何损失）。
     * 地铁航点不跳：列车离站本来就会越来越远。
     */
    private void skipIfWalkingAway(double px, double pz) {
        if (nextIndex + 1 >= waypoints.size()) {
            resetStuck();
            return; // 最后一个点必须真到
        }
        Waypoint w = waypoints.get(nextIndex);
        if (w.isMetro()) {
            resetStuck(); // 地铁站不能跳：跳了就是坐错车
            return;
        }
        if (!Double.isNaN(lastSkipCheckX) && Math.hypot(px - lastSkipCheckX, pz - lastSkipCheckZ) < 0.08) {
            return; // 玩家静止（停车或查看地图）时绝不误跳过航点
        }
        lastSkipCheckX = px;
        lastSkipCheckZ = pz;
        double d = w.distanceTo(px, pz);
        if (d < bestDist - 0.5) {
            bestDist = d;
            awayTicks = 0;
            progressTicks = 0;
        } else {
            progressTicks++;
            if (d > bestDist + 2.0) {
                awayTicks++;
            } else {
                awayTicks = Math.max(0, awayTicks - 2);
            }
        }
        boolean skip = awayTicks >= STUCK_TICKS
                || (progressTicks >= NO_PROGRESS_NEAR_TICKS && bestDist <= NO_PROGRESS_NEAR_BLOCKS)
                || (progressTicks >= NO_PROGRESS_FAR_TICKS && bestDist <= NO_PROGRESS_FAR_BLOCKS);
        if (skip) {
            nextIndex++;
            resetStuck();
        }
    }

    /**
     * 步行段实时避障与区块加载续算：
     * 1) 刚下地铁进入末段步行时，起点规划阶段该区域尚未加载区块，此处原地重算避障路网；
     * 2) 远距离步行靠近未加载前沿长直线时，随着新区块加载无缝延伸避障路径；
     * 3) 玩家与当前步行航点之间突然出现墙体/围栏/水域时，1 秒内自动绕行重算。
     */
    private void maybeRefreshWalkAvoidance(Minecraft client, double px, double py, double pz) {
        if (arrived || client.player == null || client.level == null || nextIndex >= waypoints.size()) {
            return;
        }
        if (!MetroNavConfig.get().autoRoad) {
            blockedTicks = 0;
            return;
        }
        Waypoint cur = waypoints.get(nextIndex);
        if (cur.isMetro()) {
            blockedTicks = 0;
            lastWalkLegChecked = -1;
            return;
        }
        int legIdx = cur.legIndex;
        int legEnd = nextIndex;
        while (legEnd + 1 < waypoints.size()) {
            Waypoint w = waypoints.get(legEnd + 1);
            if (w.isMetro() || w.legIndex != legIdx) {
                break;
            }
            legEnd++;
        }
        Waypoint endWp = waypoints.get(legEnd);
        if (endWp.distanceTo(px, pz) <= Math.max(4.0, endWp.radius)) {
            blockedTicks = 0;
            return;
        }

        boolean trigger = false;
        boolean driving = cur.isDrive();
        RoadGraph.Profile prof = driving ? RoadGraph.Profile.DRIVE : RoadGraph.Profile.WALK;
        boolean cooledDown = (tickCounter - lastWalkReplanTick) >= WALK_REPLAN_COOLDOWN_TICKS;

        // 首次记录玩家初始锚点，避免刚开导航停在原地时就重复刷重算
        if (Double.isNaN(lastWalkReplanX)) {
            lastWalkReplanX = px;
            lastWalkReplanZ = pz;
            lastWalkReplanTick = tickCounter;
        }
        double movedSince = Math.hypot(px - lastWalkReplanX, pz - lastWalkReplanZ);

        // 1) 刚进入一个新的步行段（例如刚下地铁），如果该段存在未避障长跳段或前方被挡，立即避障重算
        if (legIdx != lastWalkLegChecked) {
            lastWalkLegChecked = legIdx;
            if (!driving && (cur.distanceTo(px, pz) > 22.0
                    || hasLongJumpInLeg(nextIndex, legEnd, 14.0)
                    || RoadGraph.isPathBlocked(client.level, prof, px, py, pz, cur.x, cur.y, cur.z))) {
                trigger = true;
            }
        }

        // 2) 远距离行进续算：驾车每前进 >=48 格就把新加载区块内的宏观道路升级为精确 3D 避障；步行靠近未加载前沿时续算
        if (!trigger && cooledDown && tickCounter % 20 == 0) {
            if (driving) {
                double frontierDist = distToLongJump(nextIndex, legEnd, 22.0, px, pz);
                boolean nearUnplannedJump = frontierDist <= 100.0 && movedSince >= 20.0;
                boolean macroUpgrade = movedSince >= 48.0 && endWp.distanceTo(px, pz) > 40.0;
                if (nearUnplannedJump || macroUpgrade) {
                    trigger = true;
                }
            } else {
                double frontierDist = distToLongJump(nextIndex, legEnd, 22.0, px, pz);
                if (frontierDist <= 75.0 && movedSince >= 30.0) {
                    trigger = true;
                }
            }
        }

        // 3) 高架/立交高程层切换检测：玩家开上高架桥（或驶离高架下到地面）与当前航点高差 >=3.5 格时，自动贴合玩家所在层重算
        if (!trigger && tickCounter % 10 == 0) {
            if (Math.abs(py - cur.y) >= 3.5) {
                elevMismatchTicks++;
            } else {
                elevMismatchTicks = 0;
            }
            if (elevMismatchTicks >= 2 && cooledDown && movedSince >= 3.0) {
                trigger = true;
            }
        }

        // 4) 实时撞墙/障碍检测：仅在行进中（movedSince >= 4 格）触发，避免停车看地图时反复重算
        if (!trigger && tickCounter % 10 == 0) {
            double distToCur = cur.distanceTo(px, pz);
            boolean blockedNow = distToCur > 3.0
                    && RoadGraph.isPathBlocked(client.level, prof, px, py, pz, cur.x, cur.y, cur.z);
            if (!blockedNow && nextIndex + 1 <= legEnd && distToCur < (driving ? 20.0 : 12.0)) {
                Waypoint nxt = waypoints.get(nextIndex + 1);
                if (cur.distanceTo(nxt) > 3.0 && cur.distanceTo(nxt) <= 30.0) {
                    blockedNow = RoadGraph.isPathBlocked(client.level, prof, cur.x, cur.y, cur.z, nxt.x, nxt.y, nxt.z);
                }
            }
            if (blockedNow) {
                blockedTicks++;
            } else {
                blockedTicks = 0;
            }
            if (blockedTicks >= 2 && cooledDown && movedSince >= 4.0) {
                trigger = true;
            }
        }

        if (trigger) {
            double yawRad = Math.toRadians(client.player.getYRot());
            double hx = -Math.sin(yawRad);
            double hz = Math.cos(yawRad);
            replanCurrentWalkLeg(client.level, px, py, pz, legEnd, hx, hz);
        }
    }

    private double distToLongJump(int fromIdx, int legEnd, double threshold, double px, double pz) {
        double accum = waypoints.get(fromIdx).distanceTo(px, pz);
        if (accum > threshold) {
            return 0.0; // 已位于长跳段上（如驶过前沿点），立即续算道路
        }
        for (int i = fromIdx; i < legEnd; i++) {
            double seg = waypoints.get(i).distanceTo(waypoints.get(i + 1));
            if (seg > threshold) {
                return accum;
            }
            accum += seg;
        }
        return Double.POSITIVE_INFINITY;
    }

    private boolean hasLongJumpInLeg(int fromIdx, int legEnd, double threshold) {
        for (int i = fromIdx; i < legEnd; i++) {
            if (waypoints.get(i).distanceTo(waypoints.get(i + 1)) > threshold) {
                return true;
            }
        }
        return false;
    }

    private void replanCurrentWalkLeg(net.minecraft.client.multiplayer.ClientLevel level,
                                      double px, double py, double pz, int legEnd,
                                      double headingX, double headingZ) {
        lastWalkReplanTick = tickCounter;
        lastWalkReplanX = px;
        lastWalkReplanZ = pz;
        blockedTicks = 0;
        elevMismatchTicks = 0;

        Waypoint cur = waypoints.get(nextIndex);
        Waypoint endWp = waypoints.get(legEnd);
        boolean driving = cur.isDrive();
        List<double[]> pts = driving
                ? WalkPlanner.drivePath(level, px, py, pz, endWp.x, endWp.y, endWp.z, headingX, headingZ)
                : WalkPlanner.path(level, px, py, pz, endWp.x, endWp.y, endWp.z);
        RoadGraph.Result road = WalkPlanner.lastRoad();
        if (road == null || pts == null || pts.size() < 2) {
            return;
        }

        List<Waypoint> replacement = new ArrayList<>(pts.size());
        List<Long> repStations = new ArrayList<>(pts.size());
        long endStationId = legEnd < waypointStation.size() ? waypointStation.get(legEnd) : 0L;
        int repKind = driving ? RoutePlanner.DRIVE : RoutePlanner.WALK;
        // 跳过首点（玩家当前脚下位置），避免生成零距离停滞点
        for (int i = 1; i < pts.size(); i++) {
            double[] p = pts.get(i);
            boolean isLast = (i == pts.size() - 1);
            Waypoint tmpl = isLast ? endWp : cur;
            replacement.add(new Waypoint(
                    p[0], p[1], p[2],
                    repKind, cur.legIndex,
                    tmpl.radius, tmpl.speed,
                    tmpl.lineColor, tmpl.lineName, tmpl.title, tmpl.action,
                    tmpl.area, tmpl.transfer,
                    tmpl.areaMinX, tmpl.areaMinZ, tmpl.areaMaxX, tmpl.areaMaxZ
            ));
            repStations.add(isLast ? endStationId : 0L);
        }
        if (replacement.isEmpty()) {
            return;
        }

        // 原地替换 [nextIndex .. legEnd]
        for (int i = legEnd; i >= nextIndex; i--) {
            waypoints.remove(i);
            if (i < waypointStation.size()) {
                waypointStation.remove(i);
            }
        }
        waypoints.addAll(nextIndex, replacement);
        waypointStation.addAll(nextIndex, repStations);
        recomputeChain();
        resetStuck();
        offRoute = false;
        offRouteTicks = 0;
        debugLog("walkAvoidance replanned leg=" + cur.legIndex + " pts=" + replacement.size()
                + " partial=" + road.partial + " visited=" + road.visited);
    }

    /**
     * 偏离路线后从玩家当前位置重新规划（和 HowToGo 的「已偏离路线，正在重新规划」一个意思）。
     *
     * <p>为什么必须有：步行段是「从出发点到终点的一条直线」，现实里中间有墙、水、山，玩家只能绕着走。绕出走廊后旧路线再也修正不回来，只能靠重规划把人重新接回一条新直线。
     */
    private void maybeReplan(Minecraft client, double px, double pz) {
        if (!offRoute || arrived || index == null || client.player == null || client.level == null) {
            return;
        }
        if (replans >= MAX_REPLANS || tickCounter - lastReplanTick < REPLAN_COOLDOWN_TICKS) {
            return;
        }
        if (Math.hypot(px - lastReplanX, pz - lastReplanZ) < 8.0) {
            return; // 人几乎没动，重算出来还是同一条线
        }
        double py = client.player.getVehicle() != null ? client.player.getVehicle().getY() : client.player.getY();
        if (nextIndex < waypoints.size() && waypoints.get(nextIndex).isDrive()) {
            int curLeg = waypoints.get(nextIndex).legIndex;
            int legEnd = nextIndex;
            while (legEnd + 1 < waypoints.size()
                    && waypoints.get(legEnd + 1).legIndex == curLeg
                    && waypoints.get(legEnd + 1).isDrive()) {
                legEnd++;
            }
            double yawRad = Math.toRadians(client.player.getYRot());
            replanCurrentWalkLeg(client.level, px, py, pz, legEnd, -Math.sin(yawRad), Math.cos(yawRad));
            replans++;
            lastReplanTick = tickCounter;
            lastReplanX = px;
            lastReplanZ = pz;
            return;
        }
        RoutePlanner.Plan p = RoutePlanner.planMixed(index, client.level, px, py, pz,
                destX, destY, destZ, MetroNavConfig.get());
        if (p == null || p.legs.isEmpty() || p.unreachable) {
            return;
        }
        int keep = replans;
        startMixed(index, p);
        if (!active) {
            return;
        }
        replans = keep + 1;
        lastReplanTick = tickCounter;
        lastReplanX = px;
        lastReplanZ = pz;
    }

    /** 刚刚重算过（HUD 用来把「正在指回路线」换成「已重新规划」）。 */
    public boolean replannedRecently() {
        return tickCounter - lastReplanTick < 100;
    }

    public int replanCount() {
        return replans;
    }

    /** 站/点到达判定。 */
    private boolean isReached(Waypoint w, double px, double py, double pz) {
        double dx = w.x - px;
        double dz = w.z - pz;
        double h2 = dx * dx + dz * dz;
        double r = w.radius;
        double dy = Math.abs(w.y - py);
        // 驾车/步行中间航点限制高度差（防止开在高架桥上时误消耗桥下地面航点）；终点允许水平近距到达
        boolean isFinal = (nextIndex == waypoints.size() - 1);
        double maxDy = (w.isMetro() || isFinal) ? Math.max(12.0, r * 2.0) : (w.isDrive() ? 4.0 : 5.0);
        boolean reached = (h2 <= (r * 0.6) * (r * 0.6) && (isFinal || dy <= maxDy + 1.5))
                || (h2 <= r * r && dy <= maxDy);
        if (w.area) {
            // 进站即算完成这一段（不必走到站台/轨道的精确坐标）。
            // 注意必须和上面的半径判定「或」起来：走向车站的步行段，第一个航点就是玩家
            // 自己站的位置，只用包围盒判定时它永远不是「到达」，导航从出发起就卡住，
            // 箭头一直是"•"、距离一直不下降。
            reached = reached || (px >= w.areaMinX - 1.0 && px <= w.areaMaxX + 1.0
                    && pz >= w.areaMinZ - 1.0 && pz <= w.areaMaxZ + 1.0);
        }
        return reached;
    }

    /**
     * 已经「走过」这个航点：玩家越过该航点到下一航点的连线末端，且离这条连线不远。
     * <p>
     * 只靠 isReached 推进时，玩家只要没进 4 格半径（贴着墙走、绕开楼房、抄近路砍弯、
     * 走上旁边的坡）就会永久卡在同一个航点：HUD 的距离会停在几百米不再下降，
     * 箭头一直指回身后的航点，走到目的地也判不出到达。
     */
    private boolean isPassed(Waypoint w, int i, double px, double py, double pz) {
        if (i + 1 >= waypoints.size()) {
            return false; // 最后一个点必须真正到达
        }
        if (!w.isMetro() && Math.abs(w.y - py) > 4.5) {
            return false; // 处于高架桥不同高程层时，不误跳过桥下/桥上航点
        }
        Waypoint n = waypoints.get(i + 1);
        double vx = n.x - w.x;
        double vz = n.z - w.z;
        double len2 = vx * vx + vz * vz;
        if (len2 < 1e-6) {
            return false;
        }
        double t = ((px - w.x) * vx + (pz - w.z) * vz) / len2;
        if (t < 1.0) {
            return false; // 还没走过这一段
        }
        double cross = Math.abs((px - w.x) * vz - (pz - w.z) * vx) / Math.sqrt(len2);
        return cross <= Math.max(24.0, w.radius * 6.0); // 偏离走廊太远就继续指回来
    }

    public double remainingDistance(double px, double pz) {
        int n = waypoints.size();
        if (!active || nextIndex >= n) {
            return 0;
        }
        int rem = n - nextIndex;
        Waypoint a = waypoints.get(nextIndex);
        if (rem == 1) {
            return a.distanceTo(px, pz);
        }
        Waypoint b = waypoints.get(nextIndex + 1);
        double tail = (nextIndex + 1 < cum.length) ? Math.max(0.0, chain - cum[nextIndex + 1]) : 0.0;
        if (a.legIndex != b.legIndex) {
            // 跨段交接点不额外叠加站内跳变距离
            return a.distanceTo(px, pz) + tail;
        }
        double sc = nextIndex < segScale.length ? segScale[nextIndex] : 1.0;
        double segLen = (nextIndex + 1 < cum.length) ? Math.max(0.0, cum[nextIndex + 1] - cum[nextIndex]) : a.distanceTo(b) * sc;
        double vx = b.x - a.x;
        double vz = b.z - a.z;
        double len2 = vx * vx + vz * vz;
        if (len2 < 1e-9) {
            return a.distanceTo(px, pz) + tail;
        }
        double t = ((px - a.x) * vx + (pz - a.z) * vz) / len2;
        if (t < 0) {
            t = 0;
        } else if (t > 1) {
            t = 1;
        }
        double qx = a.x + vx * t;
        double qz = a.z + vz * t;
        return Math.hypot(px - qx, pz - qz) + segLen * (1.0 - t) + tail;
    }

    public double remainingSeconds(double px, double py, double pz) {
        int n = waypoints.size();
        if (!active || nextIndex >= n) {
            return 0;
        }
        Waypoint first = waypoints.get(nextIndex);
        double sec = first.distanceTo(px, pz) / speedOf(first);
        if (nextIndex < tailTravelSec.length) {
            sec += tailTravelSec[nextIndex];
            MetroNavConfig cfg = MetroNavConfig.get();
            sec += tailBoardings[nextIndex] * cfg.boardingPenaltySeconds;
            sec += tailTransfers[nextIndex] * cfg.transferPenaltySeconds;
        }
        return sec;
    }

    /** 驾车模式下计算实时车道信息（结合前方 65m 内的弯道/终点自动推荐车道）。 */
    public RoadGraph.LaneInfo currentLaneInfo(net.minecraft.client.multiplayer.ClientLevel level,
                                              double px, double py, double pz) {
        if (!active || arrived || level == null || nextIndex >= waypoints.size()) {
            return null;
        }
        Waypoint cur = waypoints.get(nextIndex);
        if (!cur.isDrive()) {
            return null;
        }
        // 使用前方道路切线方向扫描车道（而非抖动的 player->cur 向量），复杂路口不乱跳车道数
        double hx = cur.x - px;
        double hz = cur.z - pz;
        if (nextIndex + 1 < waypoints.size()) {
            Waypoint nxt = waypoints.get(nextIndex + 1);
            if (nxt.legIndex == cur.legIndex) {
                double sx = nxt.x - cur.x;
                double sz = nxt.z - cur.z;
                if (Math.hypot(sx, sz) >= 4.0) {
                    hx = sx;
                    hz = sz;
                }
            }
        }

        int turn = RoadGraph.LaneInfo.TURN_STRAIGHT;
        double turnDist = remainingDistance(px, pz);
        if (turnDist <= 35.0) {
            turn = RoadGraph.LaneInfo.TURN_ARRIVE;
        } else {
            double accum = cur.distanceTo(px, pz);
            double prevX = px;
            double prevZ = pz;
            double aX = cur.x;
            double aZ = cur.z;
            for (int i = nextIndex; i + 1 < waypoints.size() && accum <= 65.0; i++) {
                Waypoint wpA = waypoints.get(i);
                Waypoint wpB = waypoints.get(i + 1);
                if (wpB.legIndex != cur.legIndex) {
                    break;
                }
                double v1x = aX - prevX;
                double v1z = aZ - prevZ;
                double v2x = wpB.x - wpA.x;
                double v2z = wpB.z - wpA.z;
                if (Math.hypot(v1x, v1z) > 1.5 && Math.hypot(v2x, v2z) > 1.5) {
                    double a1 = Math.atan2(-v1x, v1z);
                    double a2 = Math.atan2(-v2x, v2z);
                    double deg = Math.toDegrees(Math.atan2(Math.sin(a2 - a1), Math.cos(a2 - a1)));
                    if (Math.abs(deg) > 135.0) {
                        turn = RoadGraph.LaneInfo.TURN_UTURN;
                        turnDist = accum;
                        break;
                    } else if (deg > 30.0) {
                        turn = RoadGraph.LaneInfo.TURN_RIGHT;
                        turnDist = accum;
                        break;
                    } else if (deg < -30.0) {
                        turn = RoadGraph.LaneInfo.TURN_LEFT;
                        turnDist = accum;
                        break;
                    }
                }
                prevX = wpA.x;
                prevZ = wpA.z;
                aX = wpB.x;
                aZ = wpB.z;
                accum += wpA.distanceTo(wpB);
            }
        }
        return RoadGraph.analyzeLanes(level, px, py, pz, hx, hz, turn, turnDist);
    }

    private double speedOf(Waypoint w) {
        return w.speed > 0 ? w.speed : MetroNavConfig.get().walkSpeedMps;
    }
}
