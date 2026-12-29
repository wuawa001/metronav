package com.metronav.nav;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import com.metronav.map.MapPlaceStore;
import net.minecraft.client.multiplayer.ClientLevel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

public final class RoutePlanner {
    private RoutePlanner() {}

    public static final int WALK = 0;
    public static final int METRO = 1;
    public static final int DRIVE = 2;
    public static final int WALK_COLOR = 0x00E5FF;
    public static final int DRIVE_COLOR = 0x10B981;

    public static final class Leg {
        public int kind;
        public String name;
        public int color;
        public long routeId = -1;
        public double distance;
        public double speed; // m/s
        public boolean express;
        public final List<Long> stationIds = new ArrayList<>();
        /** 每站的站台坐标（和 stationIds 对齐）。 */
        public final List<double[]> stationPoints = new ArrayList<>();
        public final List<double[]> points = new ArrayList<>();
        /** 地铁段专用：沿 MTR 真实弯曲轨道采样的视觉渲染折线（为空时退回 points）；
         *  与 points 严格分离，避免影响导航航点数与乘车停站计数。 */
        public final List<double[]> trackPoints = new ArrayList<>();
        public final List<String> stationNames = new ArrayList<>();
        /** 驾车段是否在路边/无道路处提前断开（严禁拉斜线穿草地）。 */
        public boolean roadDisconnected = false;
        /** 驾车段断开点距实际目标点的剩余距离（米）。 */
        public double roadGapMeters = 0.0;

        public boolean isMetro() {
            return kind == METRO;
        }

        public boolean isDrive() {
            return kind == DRIVE;
        }

        public List<double[]> renderPoints() {
            return !trackPoints.isEmpty() ? trackPoints : points;
        }

    }

    public static final class Plan {
        public final List<Leg> legs = new ArrayList<>();
        public double totalDistance;
        public double estSeconds;
        public boolean unreachable = true;
        public String destinationName = "";
        /** 真正要去的坐标（点的那个点），不一定等于最后一个航点。 */
        public double destX, destY, destZ;
        /** 目标站 id（0 = 目的地不是车站）。 */
        public long destStationId;
        /**
         * 为什么这样规划（给玩家看的）。地铁被否掉时必须说清原因：
         * 以前界面只显示「线路数 32」，玩家看到的是结果，不是理由。
         */
        public String decisionNote = "";
        /** 步行段是不是用自动识别的路网算出来的（false = 直线兜底）。 */
        public boolean viaRoads = false;
        /** 沿道路比直线多走了多少米。 */
        public double roadExtraMeters = 0;
        /** 站外换乘一共走了多少米（两块不相连 station area 之间）。 */
        public double walkTransferMeters = 0;
        /** 方案策略标签键（用于多方案对比切换，如最快 / 少换乘 / 少步行）。 */
        public String strategyKey = "metronav.route.opt.fastest";

        public int transferCount() {
            int metroLegs = 0;
            for (Leg l : legs) {
                if (l.isMetro()) {
                    metroLegs++;
                }
            }
            return Math.max(0, metroLegs - 1);
        }

        public double walkDistance() {
            double sum = 0.0;
            for (Leg l : legs) {
                if (l.kind == WALK) {
                    sum += l.distance;
                }
            }
            return sum;
        }

        /** 统一总里程口径：严格等于各展示路段 leg.distance 之和，杜绝总计与分段不自洽。 */
        public void recomputeTotalDistance() {
            double sum = 0.0;
            for (Leg l : legs) {
                if (l != null && Double.isFinite(l.distance) && l.distance > 0.0) {
                    sum += l.distance;
                }
            }
            this.totalDistance = sum;
        }

        /** 若方案含路边断开的驾车段，返回断开处距目标点的剩余步行距离（米），供路线卡片明示。 */
        public double disconnectedWalkGapMeters() {
            double gap = 0.0;
            for (Leg l : legs) {
                if (l != null && l.isDrive() && l.roadDisconnected && Double.isFinite(l.roadGapMeters) && l.roadGapMeters > 0.0) {
                    gap += l.roadGapMeters;
                }
            }
            return gap;
        }

        public String routeSignature() {
            StringBuilder sb = new StringBuilder();
            for (Leg l : legs) {
                if (sb.length() > 0) sb.append('|');
                if (l.isMetro()) {
                    long s0 = l.stationIds.isEmpty() ? 0L : l.stationIds.get(0);
                    long s1 = l.stationIds.isEmpty() ? 0L : l.stationIds.get(l.stationIds.size() - 1);
                    // R14: Include intermediate stop hash so clockwise/counter-clockwise circular routes never collide
                    sb.append("M:").append(l.routeId).append(':').append(s0).append('>').append(s1)
                            .append('#').append(l.stationIds.size()).append(':').append(l.stationIds.hashCode());
                } else if (l.isDrive()) {
                    sb.append('D');
                } else {
                    sb.append('W');
                }
            }
            return sb.toString();
        }
    }

    /** 沿道路比直线多走了多少米（负数归零）。 */
    private static double walkDist0(double via, double px, double pz, double dx, double dz,
                                    RoadGraph.Result road) {
        if (road == null || via < 1.0) {
            return 0;
        }
        double straight = Math.hypot(dx - px, dz - pz);
        return Math.max(0, via - straight);
    }

    private static final class NodeKey {
        final long station;
        final int route;

        NodeKey(long station, int route) {
            this.station = station;
            this.route = route;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof NodeKey)) {
                return false;
            }
            NodeKey k = (NodeKey) o;
            return k.station == station && k.route == route;
        }

        @Override
        public int hashCode() {
            return (int) (station ^ (station >>> 32)) * 31 + route;
        }
    }

    private static final class State {
        final NodeKey key;
        final double cost;
        final double realCost;
        final State prev;
        /** 走到这个状态时「站外换乘」走了多少米（0 = 不是站外换乘）。 */
        final double walkLink;
        /** 这一跳落脚的站台坐标（A* 展开时就知道，别事后再按序号猜）。 */
        final double[] point;

        State(NodeKey key, double cost, double realCost, State prev) {
            this(key, cost, realCost, prev, 0, null);
        }

        State(NodeKey key, double cost, double realCost, State prev, double walkLink) {
            this(key, cost, realCost, prev, walkLink, null);
        }

        State(NodeKey key, double cost, double realCost, State prev, double walkLink, double[] point) {
            this.key = key;
            this.cost = cost;
            this.realCost = realCost;
            this.prev = prev;
            this.walkLink = walkLink;
            this.point = point;
        }
    }

    /** Metro-only plan between two stations. */
    public static Plan planMetro(RailwayIndex index, long originId, long destId, MetroNavConfig cfg) {
        return planMetro(index, originId, destId, cfg, cfg.transferPenaltySeconds);
    }

    /** Metro-only plan using a custom search transfer penalty while preserving true ETA in estSeconds. */
    public static Plan planMetro(RailwayIndex index, long originId, long destId, MetroNavConfig cfg, double searchTransferPenalty) {
        Plan plan = new Plan();
        if (originId == destId) {
            plan.unreachable = false;
            return plan;
        }
        if (!index.stations.containsKey(originId) || !index.stations.containsKey(destId)) {
            return plan;
        }

        List<RailwayIndex.RouteNode> routeList = new ArrayList<>(index.routes.values());
        Map<Long, Integer> routeIndexById = new HashMap<>();
        for (int i = 0; i < routeList.size(); i++) {
            routeIndexById.put(routeList.get(i).id, i);
        }
        double boarding = cfg.boardingPenaltySeconds;
        double realTransfer = cfg.transferPenaltySeconds;
        double searchTransfer = Math.max(0.0, searchTransferPenalty);
        double dwell = cfg.dwellSeconds;

        PriorityQueue<State> pq = new PriorityQueue<>(Comparator.comparingDouble(s -> s.cost));
        Map<NodeKey, Double> best = new HashMap<>();
        State start = new State(new NodeKey(originId, -1), 0, 0, null);
        pq.add(start);
        best.put(start.key, 0.0);

        State goal = null;
        while (!pq.isEmpty()) {
            State cur = pq.poll();
            if (cur.cost > best.getOrDefault(cur.key, Double.POSITIVE_INFINITY)) {
                continue;
            }
            if (cur.key.station == destId) {
                goal = cur;
                break;
            }
            Set<Long> routesHere = index.routesAtStation.getOrDefault(cur.key.station, Collections.emptySet());
            if (cur.key.route == -1) {
                for (long rid : routesHere) {
                    Integer ri = routeIndexById.get(rid);
                    if (ri == null) {
                        continue;
                    }
                    NodeKey nk = new NodeKey(cur.key.station, ri);
                    double nc = cur.cost + boarding;
                    double nrc = cur.realCost + boarding;
                    if (nc < best.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                        best.put(nk, nc);
                        pq.add(new State(nk, nc, nrc, cur));
                    }
                }
                if (cur.prev == null) {
                    List<RailwayIndex.Link> originLinks = index.walkLinks.get(cur.key.station);
                    if (originLinks != null) {
                        for (RailwayIndex.Link link : originLinks) {
                            NodeKey nk = new NodeKey(link.other, -1);
                            double walkSec = link.distance / Math.max(1.0, cfg.walkSpeedMps);
                            double nc = cur.cost + walkSec;
                            double nrc = cur.realCost + walkSec;
                            if (nc < best.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                                best.put(nk, nc);
                                pq.add(new State(nk, nc, nrc, cur, link.distance));
                            }
                        }
                    }
                }
            } else {
                RailwayIndex.RouteNode rn = routeList.get(cur.key.route);
                double speed = speedOf(rn, cfg);
                List<Integer> occurrences = index.stationRouteIndices
                        .getOrDefault(cur.key.station, Collections.emptyMap())
                        .get(rn.id);
                if (occurrences == null || occurrences.isEmpty()) {
                    // 索引缺失时的兜底：直接扫线路站点表，避免整条线被判为不可达
                    List<Integer> scanned = new ArrayList<>();
                    for (int i2 = 0; i2 < rn.stationIds.size(); i2++) {
                        if (rn.stationIds.get(i2) == cur.key.station) {
                            scanned.add(i2);
                        }
                    }
                    occurrences = scanned.isEmpty() ? null : scanned;
                }
                if (occurrences != null) {
                    int n = rn.stationIds.size();
                    for (int i : occurrences) {
                        if (i > 0) {
                            tryHop(index, cur, rn, i - 1, speed, dwell, best, pq);
                        }
                        if (i + 1 < n) {
                            tryHop(index, cur, rn, i + 1, speed, dwell, best, pq);
                        } else if (rn.circular) {
                            tryHop(index, cur, rn, 0, speed, dwell, best, pq);
                        }
                        if (i == 0 && rn.circular) {
                            tryHop(index, cur, rn, n - 1, speed, dwell, best, pq);
                        }
                    }
                }
                // 站外换乘：下车走到附近另一个站区再上车（数据里两块 area 不相连的换乘站）。
                // 只允许在线路的两端这么做：中途下车走过去，规划器会为了省几十秒把
                // 「再坐一站」换成「走一段」，导航就会在到站前就让你换乘（人还在下一站）。
                boolean atTerminal = !cfg.transferWalkAtTerminalOnly
                        || isTerminalOf(index, rn, cur.key.station);
                List<RailwayIndex.Link> links = atTerminal ? index.walkLinks.get(cur.key.station) : null;
                if (links != null) {
                    for (RailwayIndex.Link link : links) {
                        NodeKey nk = new NodeKey(link.other, -1);
                        double walkSec = link.distance / Math.max(1.0, cfg.walkSpeedMps);
                        double nc = cur.cost + walkSec + searchTransfer * 0.5;
                        double nrc = cur.realCost + walkSec + realTransfer * 0.5;
                        if (nc < best.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                            best.put(nk, nc);
                            pq.add(new State(nk, nc, nrc, cur, link.distance));
                        }
                    }
                }
                for (long rid : routesHere) {
                    Integer ri = routeIndexById.get(rid);
                    if (ri == null || ri == cur.key.route) {
                        continue;
                    }
                    NodeKey nk = new NodeKey(cur.key.station, ri);
                    double nc = cur.cost + searchTransfer;
                    double nrc = cur.realCost + realTransfer;
                    if (nc < best.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                        best.put(nk, nc);
                        pq.add(new State(nk, nc, nrc, cur));
                    }
                }
            }
        }

        if (goal == null) {
            return plan;
        }

        List<State> chain = new ArrayList<>();
        for (State s = goal; s != null; s = s.prev) {
            chain.add(s);
        }
        Collections.reverse(chain);

        long curRouteId = -1;
        Leg curLeg = null;
        long prevStation = Long.MIN_VALUE;
        for (State st : chain) {
            if (st.walkLink > 0) {
                if (curLeg != null) {
                    if (curLeg.stationIds.size() >= 2) {
                        finishLeg(index, routeList, routeIndexById, curLeg, plan);
                    }
                    curLeg = null;
                    curRouteId = -1;
                    prevStation = Long.MIN_VALUE;
                }
                plan.walkTransferMeters += st.walkLink;
                RailwayIndex.StationNode fromSn = st.prev != null ? index.stations.get(st.prev.key.station) : null;
                RailwayIndex.StationNode toSn = index.stations.get(st.key.station);
                if (fromSn != null && toSn != null) {
                    Leg walkLeg = new Leg();
                    walkLeg.kind = WALK;
                    walkLeg.name = toSn.name;
                    walkLeg.color = WALK_COLOR;
                    walkLeg.distance = st.walkLink;
                    walkLeg.speed = Math.max(0.5, cfg.walkSpeedMps);
                    walkLeg.points.add(new double[]{fromSn.x, fromSn.y, fromSn.z});
                    walkLeg.points.add(new double[]{toSn.x, toSn.y, toSn.z});
                    plan.legs.add(walkLeg);
                }
            }
            if (st.key.route == -1) {
                if (curLeg != null) {
                    if (curLeg.stationIds.size() >= 2) {
                        finishLeg(index, routeList, routeIndexById, curLeg, plan);
                    }
                    curLeg = null;
                    curRouteId = -1;
                    prevStation = Long.MIN_VALUE;
                }
                continue;
            }
            long rid = routeList.get(st.key.route).id;
            if (rid != curRouteId) {
                if (curLeg != null && curLeg.stationIds.size() >= 2) {
                    finishLeg(index, routeList, routeIndexById, curLeg, plan);
                }
                RailwayIndex.RouteNode rn = routeList.get(st.key.route);
                curLeg = new Leg();
                curLeg.kind = METRO;
                curLeg.name = rn.name;
                curLeg.color = rn.color;
                curLeg.routeId = rid;
                curLeg.speed = speedOf(rn, cfg);
                curLeg.express = rn.express;
                curLeg.stationIds.add(st.key.station);
                curLeg.stationPoints.add(st.point != null ? st.point : stationPoint(index, rid, st.key.station, rn));
                curRouteId = rid;
                prevStation = st.key.station;
            } else if (st.key.station != prevStation) {
                curLeg.distance += distance(index, prevStation, st.key.station);
                curLeg.stationIds.add(st.key.station);
                curLeg.stationPoints.add(st.point != null ? st.point : stationPoint(index, rid, st.key.station, routeList.get(st.key.route)));
                prevStation = st.key.station;
            }
        }
        if (curLeg != null && curLeg.stationIds.size() >= 2) {
            finishLeg(index, routeList, routeIndexById, curLeg, plan);
        }
        plan.recomputeTotalDistance();
        plan.unreachable = false;
        plan.estSeconds = goal.realCost;
        RailwayIndex.StationNode d = index.stations.get(destId);
        plan.destinationName = d == null ? "" : d.name;
        return plan;
    }

    /** 这条线在这一站的站台坐标；拿不到返回 null（调用方退回站点区中心）。 */
    private static double[] stationPoint(RailwayIndex index, long routeId, long stationId,
                                         RailwayIndex.RouteNode rn) {
        if (rn == null) {
            return null;
        }
        List<Integer> occ = index.stationRouteIndices
                .getOrDefault(stationId, java.util.Collections.emptyMap()).get(routeId);
        // 一条线上同一个站出现两次（两条站台、支线折返）时序号是有歧义的；
        // 猜错就是「早一站 / 晚一站」，所以宁可不给，退回站点区中心。
        if (occ == null || occ.size() != 1) {
            return null;
        }
        int idx = occ.get(0);
        if (idx >= 0 && idx < rn.stationPoints.size()) {
            return rn.stationPoints.get(idx);
        }
        return null;
    }

    /** 这个站在线路上是不是首站或末站（站外换乘只在这两处允许）。 */
    private static boolean isTerminalOf(RailwayIndex index, RailwayIndex.RouteNode rn, long stationId) {
        List<Integer> occ = index.stationRouteIndices
                .getOrDefault(stationId, java.util.Collections.emptyMap()).get(rn.id);
        if (occ == null || occ.isEmpty()) {
            return rn.stationIds.isEmpty() || rn.stationIds.get(0) == stationId
                    || rn.stationIds.get(rn.stationIds.size() - 1) == stationId;
        }
        for (int i : occ) {
            if (i == 0 || i == rn.stationIds.size() - 1) {
                return true;
            }
        }
        return false;
    }

    private static void finishLeg(RailwayIndex index, List<RailwayIndex.RouteNode> routeList,
                                  Map<Long, Integer> routeIndexById, Leg leg, Plan plan) {
        for (int i = 0; i < leg.stationIds.size(); i++) {
            long sid = leg.stationIds.get(i);
            RailwayIndex.StationNode sn = index.stations.get(sid);
            double[] pt = null;
            if (i < leg.stationPoints.size()) {
                pt = leg.stationPoints.get(i);
            }
            if (pt == null && sn != null) {
                pt = new double[]{sn.x, sn.y, sn.z};
            }
            if (pt != null) {
                leg.points.add(pt);
                leg.stationNames.add(sn == null ? "?" : sn.name);
            }
        }
        if (leg.isMetro() && leg.stationIds.size() >= 2) {
            Integer ri = routeIndexById.get(leg.routeId);
            RailwayIndex.RouteNode rn = (ri != null && ri >= 0 && ri < routeList.size()) ? routeList.get(ri) : null;
            if (rn != null && !rn.hopCurves.isEmpty()) {
                stitchMetroTrackPoints(rn, leg);
            }
        }
        plan.legs.add(leg);
    }

    private static void stitchMetroTrackPoints(RailwayIndex.RouteNode rn, Leg leg) {
        int n = rn.stationIds.size();
        if (n < 2) return;
        boolean anyCurve = false;
        List<double[]> stitched = new ArrayList<>();
        for (int i = 0; i + 1 < leg.stationIds.size(); i++) {
            long sA = leg.stationIds.get(i);
            long sB = leg.stationIds.get(i + 1);
            List<double[]> hop = findHopCurve(rn, sA, sB);
            if (hop != null && hop.size() >= 2) {
                anyCurve = true;
                for (double[] p : hop) {
                    appendStitchedPoint(stitched, p);
                }
            } else {
                if (i < leg.points.size()) appendStitchedPoint(stitched, leg.points.get(i));
                if (i + 1 < leg.points.size()) appendStitchedPoint(stitched, leg.points.get(i + 1));
            }
        }
        if (anyCurve && stitched.size() >= 2) {
            leg.trackPoints.clear();
            leg.trackPoints.addAll(stitched);
        }
    }

    private static List<double[]> findHopCurve(RailwayIndex.RouteNode rn, long sA, long sB) {
        int n = rn.stationIds.size();
        int hopCount = rn.circular ? n : (n - 1);
        for (int idx = 0; idx < hopCount; idx++) {
            long a = rn.stationIds.get(idx);
            long b = rn.stationIds.get((idx + 1) % n);
            if (a == sA && b == sB) {
                List<double[]> c = rn.hopCurve(idx, false);
                if (c != null) return c;
            }
        }
        for (int idx = 0; idx < hopCount; idx++) {
            long a = rn.stationIds.get(idx);
            long b = rn.stationIds.get((idx + 1) % n);
            if (a == sB && b == sA) {
                List<double[]> c = rn.hopCurve(idx, true);
                if (c != null) return c;
            }
        }
        return null;
    }

    private static void appendStitchedPoint(List<double[]> out, double[] pt) {
        if (pt == null || pt.length < 3) return;
        if (!out.isEmpty()) {
            double[] last = out.get(out.size() - 1);
            if (Math.hypot(pt[0] - last[0], pt[2] - last[2]) < 0.4) {
                return;
            }
        }
        out.add(pt);
    }

    private static final double STATION_ACCESS_CLAMP = 120.0;
    private static final String[] EXPLICIT_ENTRANCE_KEYWORDS = {
            "入口", "出口", "进站口", "出站口", "站口", "地铁口", "进站", "出站", "exit", "entrance"
    };
    private static final String[] EXCLUDED_NON_ENTRANCE_WORDS = {
            "路口", "港口", "河口", "村口", "渡口", "岔口", "街口", "门口", "巷口", "山口", "洞口", "谷口", "海口", "江口", "水口"
    };
    private static final java.util.regex.Pattern SHORT_GATE_PATTERN =
            java.util.regex.Pattern.compile("^(?:[a-z][0-9]?|[0-9]{1,2}|[东西南北中]|[一二三四五六七八九十])号?口$");

    /**
     * 严格校验地名标注是否为指定车站的轨道交通出入口（杜绝“城东路口/港口”及短站名子串误配）：
     * 要求标注名以站名开头，显式排除道路/水系/地名后缀，仅认出入口关键词或规范口号（如 A口/1号口/东口）。
     */
    public static boolean isStationEntranceLabel(String stationName, String placeName) {
        if (stationName == null || placeName == null) return false;
        String baseName = stationName.trim().toLowerCase(java.util.Locale.ROOT);
        if (baseName.endsWith("站") && baseName.length() > 1) {
            baseName = baseName.substring(0, baseName.length() - 1);
        }
        if (baseName.isEmpty()) return false;
        String pn = placeName.trim().toLowerCase(java.util.Locale.ROOT);
        if (!pn.startsWith(baseName)) return false;
        String rest = pn.substring(baseName.length()).trim();
        if (rest.startsWith("站")) {
            rest = rest.substring(1).trim();
        }
        while (!rest.isEmpty() && (rest.charAt(0) == '-' || rest.charAt(0) == '_' || rest.charAt(0) == '·' || rest.charAt(0) == ' ')) {
            rest = rest.substring(1);
        }
        if (rest.isEmpty()) return false;
        for (String bad : EXCLUDED_NON_ENTRANCE_WORDS) {
            if (rest.contains(bad)) return false;
        }
        for (String kw : EXPLICIT_ENTRANCE_KEYWORDS) {
            if (rest.contains(kw)) return true;
        }
        return SHORT_GATE_PATTERN.matcher(rest).matches();
    }

    /**
     * 解析车站出入口接入点（三级降级策略，避免步行距离按大站站台中心多算 100~200m）：
     * <ol>
     *   <li>优先匹配 {@link MapPlaceStore} 中以站名开头且符合出入口规范（如“城东A口/入口”，排除路口/港口）且在站区 220m 内的标注点；</li>
     *   <li>次选使用 MTR 站区包围盒（按 ±120m 钳位）最近边界点（玩家已在站区内时与 NavigationSession 进站判定一致，步行距离归 0）；</li>
     *   <li>若无入口标注且站区无有效包围盒，回退到车站中心坐标 (sn.x, sn.y, sn.z)。</li>
     * </ol>
     */
    public static double[] stationAccessPoint(RailwayIndex.StationNode sn, double fromX, double fromY, double fromZ) {
        return stationAccessPoint(sn, null, fromX, fromY, fromZ);
    }

    public static double[] stationAccessPoint(RailwayIndex.StationNode sn, ClientLevel level,
                                              double fromX, double fromY, double fromZ) {
        List<MapPlaceStore.Place> places = Collections.emptyList();
        try {
            places = MapPlaceStore.get().all();
        } catch (Throwable ignored) {
        }
        double[] pt = stationAccessPoint(sn, fromX, fromY, fromZ, places);
        if (level != null && pt != null && pt.length >= 3) {
            // 入口通常位于地面层，深埋地下站不能强行用地下站台 Y 造成垂直穿地寻路
            double groundY = RoadGraph.standY(level, (int) Math.floor(pt[0]), (int) Math.floor(pt[2]), fromY, 2);
            if (!Double.isNaN(groundY) && Math.abs(groundY - fromY) <= 24.0) {
                pt[1] = groundY;
            } else {
                double surfY = WalkPlanner.surfaceY(level, pt[0], pt[2], Double.NaN);
                if (!Double.isNaN(surfY) && Math.abs(surfY - fromY) <= 18.0) {
                    pt[1] = surfY;
                } else {
                    pt[1] = fromY;
                }
            }
        }
        return pt;
    }

    public static double[] stationAccessPoint(RailwayIndex.StationNode sn, double fromX, double fromY, double fromZ,
                                              List<MapPlaceStore.Place> places) {
        if (sn == null) {
            return new double[]{fromX, fromY, fromZ};
        }
        double cMinX = Math.max(sn.minX, sn.x - STATION_ACCESS_CLAMP);
        double cMaxX = Math.min(sn.maxX, sn.x + STATION_ACCESS_CLAMP);
        double cMinZ = Math.max(sn.minZ, sn.z - STATION_ACCESS_CLAMP);
        double cMaxZ = Math.min(sn.maxZ, sn.z + STATION_ACCESS_CLAMP);
        boolean validBox = (cMaxX - cMinX >= 4.0) || (cMaxZ - cMinZ >= 4.0);
        if (cMinX > cMaxX) {
            cMinX = sn.x;
            cMaxX = sn.x;
        }
        if (cMinZ > cMaxZ) {
            cMinZ = sn.z;
            cMaxZ = sn.z;
        }

        // Tier 1: Explicit station entrance pin in MapPlaceStore (strict prefix + transit entrance match)
        if (places != null && !places.isEmpty() && sn.name != null && !sn.name.isEmpty()) {
            MapPlaceStore.Place bestPin = null;
            double bestDist = Double.MAX_VALUE;
            for (MapPlaceStore.Place p : places) {
                if (p == null || !isStationEntranceLabel(sn.name, p.name)) continue;
                double boxDx = Math.max(0.0, Math.max(cMinX - p.x, p.x - cMaxX));
                double boxDz = Math.max(0.0, Math.max(cMinZ - p.z, p.z - cMaxZ));
                if (Math.hypot(boxDx, boxDz) > 220.0) continue;
                double d = Math.hypot(p.x - fromX, p.z - fromZ);
                if (d < bestDist) {
                    bestDist = d;
                    bestPin = p;
                }
            }
            if (bestPin != null) {
                return new double[]{bestPin.x, fromY, bestPin.z};
            }
        }

        // Tier 2: Station footprint boundary (0m if already inside; 1.5m inset from nearest edge if outside)
        if (validBox) {
            if (fromX >= cMinX - 0.5 && fromX <= cMaxX + 0.5 && fromZ >= cMinZ - 0.5 && fromZ <= cMaxZ + 0.5) {
                return new double[]{fromX, fromY, fromZ};
            }
            double bx = Math.max(cMinX, Math.min(cMaxX, fromX));
            double bz = Math.max(cMinZ, Math.min(cMaxZ, fromZ));
            double toCx = sn.x - bx;
            double toCz = sn.z - bz;
            double toCLen = Math.hypot(toCx, toCz);
            if (toCLen > 2.0) {
                double inset = Math.min(1.5, toCLen * 0.25);
                bx += (toCx / toCLen) * inset;
                bz += (toCz / toCLen) * inset;
            }
            return new double[]{bx, fromY, bz};
        }

        // Tier 3: Fallback to station center
        return new double[]{sn.x, sn.y, sn.z};
    }

    private static double stationAccessDistXZ(RailwayIndex.StationNode sn, double fromX, double fromZ) {
        double[] ap = stationAccessPoint(sn, fromX, sn.y, fromZ);
        return Math.hypot(ap[0] - fromX, ap[2] - fromZ);
    }

    /** 查找距离 (x, z) 在 maxRadius 格内最近的至多 limit 个车站（按出入口/边界水平距离升序）。 */
    private static List<RailwayIndex.StationNode> nearestStations(RailwayIndex index, double x, double z,
                                                                  double maxRadius, int limit) {
        List<RailwayIndex.StationNode> list = new ArrayList<>();
        if (index == null || index.stations.isEmpty()) {
            return list;
        }
        Map<Long, Double> dists = new HashMap<>();
        for (RailwayIndex.StationNode sn : index.stations.values()) {
            double d = stationAccessDistXZ(sn, x, z);
            if (d <= maxRadius) {
                list.add(sn);
                dists.put(sn.id, d);
            }
        }
        list.sort(Comparator.comparingDouble(a -> dists.getOrDefault(a.id, Double.MAX_VALUE)));
        if (list.size() > limit) {
            return new ArrayList<>(list.subList(0, limit));
        }
        return list;
    }

    private static final class MetroCandidate {
        final RailwayIndex.StationNode origin;
        final RailwayIndex.StationNode dest;
        final Plan metro;
        final double estTotalSec;
        final double score;

        MetroCandidate(RailwayIndex.StationNode origin, RailwayIndex.StationNode dest, Plan metro,
                       double estTotalSec, double score) {
            this.origin = origin;
            this.dest = dest;
            this.metro = metro;
            this.estTotalSec = estTotalSec;
            this.score = score;
        }
    }

    private static final class DrivePathEntry {
        final List<double[]> points;
        final boolean disconnected;
        final double gapMeters;

        DrivePathEntry(List<double[]> points, boolean disconnected, double gapMeters) {
            this.points = points;
            this.disconnected = disconnected;
            this.gapMeters = gapMeters;
        }
    }

    /** Shared road-path cache between planMixed and planMixedAlternatives to eliminate duplicate searches (R4). */
    private static final class MixedContext {
        Plan primary;
        Plan pureDirectPlan; // pure walk or pure drive plan computed during primary evaluation
        final Map<Long, List<double[]>> oWalkCache = new HashMap<>();
        final Map<Long, List<double[]>> dWalkCache = new HashMap<>();
        final Map<Long, DrivePathEntry> oDriveCache = new HashMap<>();
        final Map<Long, DrivePathEntry> dDriveCache = new HashMap<>();
        final Map<String, Plan> metroCache = new HashMap<>();
    }

    /** 在起终点 600 格内至多 3×3 候选车站组合中选出综合最优的可达地铁方案。 */
    private static MetroCandidate bestMetroCandidate(RailwayIndex index, double px, double pz,
                                                     double dx, double dz, double accessSpeed, MetroNavConfig cfg,
                                                     Map<String, Plan> metroCache) {
        List<MetroCandidate> top = topMetroCandidates(index, px, pz, dx, dz, accessSpeed, cfg,
                cfg.transferPenaltySeconds, 1.0, 1, metroCache);
        return top.isEmpty() ? null : top.get(0);
    }

    /** Returns up to maxK distinct metro candidates sorted by weighted score (R3). */
    private static List<MetroCandidate> topMetroCandidates(RailwayIndex index, double px, double pz,
                                                           double dx, double dz, double accessSpeed, MetroNavConfig cfg,
                                                           double searchTransferPenalty, double accessWeight, int maxK,
                                                           Map<String, Plan> metroCache) {
        List<RailwayIndex.StationNode> origins = nearestStations(index, px, pz, 600.0, 3);
        List<RailwayIndex.StationNode> dests = nearestStations(index, dx, dz, 600.0, 3);
        if (origins.isEmpty() || dests.isEmpty() || maxK <= 0) {
            return Collections.emptyList();
        }
        double sp = Math.max(2.0, accessSpeed);
        double aw = Math.max(0.5, accessWeight);
        double extraTransferBias = Math.max(0.0, searchTransferPenalty - cfg.transferPenaltySeconds);
        long penKey = Math.round(searchTransferPenalty);
        List<MetroCandidate> all = new ArrayList<>();
        for (RailwayIndex.StationNode o : origins) {
            double d1 = stationAccessDistXZ(o, px, pz);
            for (RailwayIndex.StationNode d : dests) {
                if (o.id == d.id) {
                    continue;
                }
                double d2 = stationAccessDistXZ(d, dx, dz);
                Plan mp;
                if (metroCache != null) {
                    String ck = o.id + ">" + d.id + "@" + penKey;
                    if (metroCache.containsKey(ck)) {
                        mp = metroCache.get(ck);
                    } else {
                        mp = planMetro(index, o.id, d.id, cfg, searchTransferPenalty);
                        metroCache.put(ck, mp);
                    }
                } else {
                    mp = planMetro(index, o.id, d.id, cfg, searchTransferPenalty);
                }
                if (mp == null || mp.unreachable || mp.legs.isEmpty()) {
                    continue;
                }
                double realEst = mp.estSeconds + (d1 + d2) / sp;
                // R3: Apply extra walking weight (aw - 1) to out-of-station walk transfers as well as access/egress
                double extraWalkXferSec = (mp.walkTransferMeters / Math.max(0.5, cfg.walkSpeedMps)) * Math.max(0.0, aw - 1.0);
                double score = mp.estSeconds + mp.transferCount() * extraTransferBias
                        + ((d1 + d2) / sp) * aw + extraWalkXferSec;
                all.add(new MetroCandidate(o, d, mp, realEst, score));
            }
        }
        all.sort(Comparator.comparingDouble(c -> c.score));
        List<MetroCandidate> distinct = new ArrayList<>(Math.min(maxK, all.size()));
        Set<String> seenMetroSigs = new HashSet<>();
        for (MetroCandidate c : all) {
            String sig = c.origin.id + ">" + c.dest.id + "|" + c.metro.routeSignature();
            if (seenMetroSigs.add(sig)) {
                distinct.add(c);
                if (distinct.size() >= maxK) break;
            }
        }
        return distinct;
    }

    /** 组装起终点步行 + 地铁联运 Plan（用于多方案生成，复用真实步行路网并缓存首末段）。 */
    private static Plan assembleWalkMetroPlan(ClientLevel level, double px, double py, double pz,
                                              double dx, double dy, double dz,
                                              MetroCandidate mc, RailwayIndex.StationNode exactDestStation,
                                              MetroNavConfig cfg, String strategyKey,
                                              Map<Long, List<double[]>> originWalkCache,
                                              Map<Long, List<double[]>> destWalkCache) {
        if (mc == null || mc.metro == null || mc.metro.legs.isEmpty()) {
            return null;
        }
        double walkSpeed = Math.max(0.5, cfg.walkSpeedMps);
        double[] oAccess = stationAccessPoint(mc.origin, level, px, py, pz);
        double[] dAccess = stationAccessPoint(mc.dest, level, dx, dy, dz);
        List<double[]> w1 = originWalkCache.computeIfAbsent(mc.origin.id,
                id -> WalkPlanner.path(level, px, py, pz, oAccess[0], oAccess[1], oAccess[2]));
        List<double[]> w2 = destWalkCache.computeIfAbsent(mc.dest.id,
                id -> WalkPlanner.path(level, dAccess[0], dAccess[1], dAccess[2], dx, dy, dz));
        double w1d = WalkPlanner.pathLength(w1);
        double w2d = WalkPlanner.pathLength(w2);

        Plan p = new Plan();
        p.unreachable = false;
        p.strategyKey = strategyKey;
        p.destX = dx;
        p.destY = dy;
        p.destZ = dz;
        if (exactDestStation != null) {
            p.destinationName = exactDestStation.name;
            p.destStationId = exactDestStation.id;
        }
        double includedWalk = 0.0;
        if (w1.size() >= 2 && w1d >= 6.0) {
            Leg wl = new Leg();
            wl.kind = WALK;
            wl.name = I18n.tr("metronav.plan.walk_to", mc.origin.name);
            wl.color = WALK_COLOR;
            wl.speed = cfg.walkSpeedMps;
            wl.points.addAll(w1);
            wl.distance = w1d;
            p.legs.add(wl);
            includedWalk += w1d;
        }
        p.legs.addAll(mc.metro.legs);
        if (w2.size() >= 2 && w2d >= 6.0) {
            Leg wl2 = new Leg();
            wl2.kind = WALK;
            wl2.name = I18n.tr("metronav.plan.walk_to_dest");
            wl2.color = WALK_COLOR;
            wl2.speed = cfg.walkSpeedMps;
            wl2.points.addAll(w2);
            wl2.distance = w2d;
            p.legs.add(wl2);
            includedWalk += w2d;
        }
        p.walkTransferMeters = mc.metro.walkTransferMeters;
        p.estSeconds = mc.metro.estSeconds + includedWalk / walkSpeed;
        p.recomputeTotalDistance();
        return p;
    }

    /**
     * 计算多套不重复的出行对比方案（至多 3 套）：
     * - R1: "最快推荐" 永远是所有输出方案里预计耗时最短的方案
     * - R2: 主方案纯步行（0 换乘）时绝不输出换乘更多的 "少换乘" 方案
     * - R3: 每种策略从 top-6 候选中选首个不重复方案
     * - R4: 完整复用 primary 阶段已算好的步行/驾车路网结果，避免重复寻路
     */
    public static List<Plan> planMixedAlternatives(RailwayIndex index, ClientLevel level,
                                                   double px, double py, double pz,
                                                   double dx, double dy, double dz, MetroNavConfig cfg) {
        List<Plan> out = new ArrayList<>();
        MixedContext ctx = computePrimaryWithContext(index, level, px, py, pz, dx, dy, dz, cfg);
        Plan primary = ctx.primary;
        if (primary == null || primary.legs.isEmpty()) {
            return out;
        }
        primary.strategyKey = "metronav.route.opt.fastest";
        out.add(primary);
        Set<String> seen = new HashSet<>();
        seen.add(primary.routeSignature());

        if (index == null || index.routes.isEmpty()) {
            return out;
        }

        RailwayIndex.StationNode exactDestStation = index.nearest(dx, dy, dz, 45);
        if (cfg.driveMode) {
            boolean primaryHasMetro = hasMetroLeg(primary);
            if (primaryHasMetro && ctx.pureDirectPlan != null) {
                Plan pureDrive = ctx.pureDirectPlan;
                pureDrive.strategyKey = "metronav.route.opt.pure_drive";
                if (seen.add(pureDrive.routeSignature())) {
                    // R1: Guarantee "Fastest" tab is never slower than "Pure Drive"
                    if (pureDrive.estSeconds + 1.0 < primary.estSeconds) {
                        pureDrive.strategyKey = "metronav.route.opt.fastest";
                        primary.strategyKey = "metronav.route.opt.metro_pr";
                        out.set(0, pureDrive);
                        out.add(primary);
                    } else {
                        out.add(pureDrive);
                    }
                }
            } else if (!primaryHasMetro && Math.hypot(dx - px, dz - pz) >= 220.0) {
                double driveSpeed = Math.max(4.0, cfg.driveSpeedMps);
                List<MetroCandidate> cands = topMetroCandidates(index, px, pz, dx, dz, driveSpeed, cfg,
                        cfg.transferPenaltySeconds, 1.0, 3, ctx.metroCache);
                for (MetroCandidate mc : cands) {
                    if (mc.estTotalSec > primary.estSeconds * 1.45 + 60.0) continue;
                    Plan pr = assembleDriveMetroPlan(level, px, py, pz, dx, dy, dz, mc, exactDestStation, cfg,
                            "metronav.route.opt.metro_pr", ctx.oDriveCache, ctx.dDriveCache, ctx.dWalkCache);
                    if (pr != null && seen.add(pr.routeSignature())) {
                        if (pr.estSeconds + 1.0 < primary.estSeconds) {
                            pr.strategyKey = "metronav.route.opt.fastest";
                            primary.strategyKey = "metronav.route.opt.pure_drive";
                            out.set(0, pr);
                            out.add(primary);
                        } else {
                            out.add(pr);
                        }
                        break;
                    }
                }
            }
            return out;
        }

        // Walk + Metro mode (R1: ensure "Fastest" is strictly fastest if pure walk beat metro)
        if (hasMetroLeg(primary) && ctx.pureDirectPlan != null && ctx.pureDirectPlan.estSeconds + 1.0 < primary.estSeconds) {
            Plan pureWalk = ctx.pureDirectPlan;
            pureWalk.strategyKey = "metronav.route.opt.fastest";
            if (seen.add(pureWalk.routeSignature())) {
                out.set(0, pureWalk);
                if (primary.walkDistance() + 30.0 < pureWalk.walkDistance()) {
                    primary.strategyKey = "metronav.route.opt.less_walk";
                    out.add(primary);
                }
                primary = pureWalk;
            }
        }

        double walkSpeed = Math.max(0.5, cfg.walkSpeedMps);
        boolean primaryHasMetro = hasMetroLeg(primary);

        // Strategy 2: Less Transfers (R2: only when primary itself has metro transfers; R3: scan top-6 candidates)
        if (primaryHasMetro && primary.transferCount() > 0 && out.size() < 3) {
            double highTransferPen = Math.max(cfg.transferPenaltySeconds * 4.0, 720.0);
            List<MetroCandidate> lessXferCands = topMetroCandidates(index, px, pz, dx, dz, walkSpeed, cfg,
                    highTransferPen, 1.0, 6, ctx.metroCache);
            for (MetroCandidate mc : lessXferCands) {
                if (mc.metro.transferCount() >= primary.transferCount()) {
                    continue;
                }
                Plan alt = assembleWalkMetroPlan(level, px, py, pz, dx, dy, dz, mc, exactDestStation, cfg,
                        "metronav.route.opt.less_transfer", ctx.oWalkCache, ctx.dWalkCache);
                if (alt != null && alt.estSeconds <= primary.estSeconds * 1.75 + 120.0
                        && alt.transferCount() < primary.transferCount()
                        && seen.add(alt.routeSignature())) {
                    out.add(alt);
                    break;
                }
            }
        }

        // Strategy 3: Less Walking (3x weight on access/egress walk; R3: scan top-6 candidates)
        if (out.size() < 3) {
            List<MetroCandidate> lessWalkCands = topMetroCandidates(index, px, pz, dx, dz, walkSpeed, cfg,
                    cfg.transferPenaltySeconds, 3.0, 6, ctx.metroCache);
            for (MetroCandidate mc : lessWalkCands) {
                Plan alt = assembleWalkMetroPlan(level, px, py, pz, dx, dy, dz, mc, exactDestStation, cfg,
                        "metronav.route.opt.less_walk", ctx.oWalkCache, ctx.dWalkCache);
                if (alt != null && alt.estSeconds <= primary.estSeconds * 1.85 + 120.0
                        && alt.walkDistance() + 30.0 < primary.walkDistance()
                        && seen.add(alt.routeSignature())) {
                    out.add(alt);
                    break;
                }
            }
        }

        // R1 final invariant: promote strictly fastest alternative WITHOUT mislabeling demoted plans
        promoteFastestAndValidateLabels(out);
        return out;
    }

    /**
     * R1: Ensures {@code out.get(0)} ("fastest") is strictly fastest and that every remaining alternative's
     * label ("less_transfer" / "less_walk") genuinely holds relative to the promoted fastest plan.
     * Demoted plans that are Pareto-dominated (slower, not fewer transfers, not less walk) are dropped
     * instead of receiving a swapped misleading label.
     */
    public static void promoteFastestAndValidateLabels(List<Plan> out) {
        if (out == null || out.size() <= 1) {
            return;
        }
        int fastestIdx = 0;
        for (int i = 1; i < out.size(); i++) {
            if (out.get(i).estSeconds + 1.0 < out.get(fastestIdx).estSeconds) {
                fastestIdx = i;
            }
        }
        if (fastestIdx == 0) {
            return;
        }
        Plan best = out.remove(fastestIdx);
        best.strategyKey = "metronav.route.opt.fastest";
        boolean bestHasMetro = hasMetroLeg(best);

        List<Plan> validated = new ArrayList<>(out.size() + 1);
        validated.add(best);
        Set<String> usedKeys = new HashSet<>();
        usedKeys.add("metronav.route.opt.fastest");

        // Keep already-labeled non-primary alternatives first if they still satisfy their invariant against `best`
        List<Plan> demotedPrimaries = new ArrayList<>(1);
        for (int i = 0; i < out.size(); i++) {
            Plan p = out.get(i);
            if ("metronav.route.opt.fastest".equals(p.strategyKey)) {
                demotedPrimaries.add(p);
                continue;
            }
            if ("metronav.route.opt.less_transfer".equals(p.strategyKey)) {
                if (bestHasMetro && p.transferCount() < best.transferCount() && usedKeys.add(p.strategyKey)) {
                    validated.add(p);
                }
            } else if ("metronav.route.opt.less_walk".equals(p.strategyKey)) {
                if (p.walkDistance() + 30.0 < best.walkDistance() && usedKeys.add(p.strategyKey)) {
                    validated.add(p);
                }
            } else if (p.strategyKey != null && usedKeys.add(p.strategyKey)) {
                validated.add(p);
            }
        }

        // Only keep the demoted old primary if it genuinely offers fewer transfers OR >=30m less walk than `best`
        for (Plan oldPrimary : demotedPrimaries) {
            if (bestHasMetro && oldPrimary.transferCount() < best.transferCount()
                    && usedKeys.add("metronav.route.opt.less_transfer")) {
                oldPrimary.strategyKey = "metronav.route.opt.less_transfer";
                validated.add(oldPrimary);
            } else if (oldPrimary.walkDistance() + 30.0 < best.walkDistance()
                    && usedKeys.add("metronav.route.opt.less_walk")) {
                oldPrimary.strategyKey = "metronav.route.opt.less_walk";
                validated.add(oldPrimary);
            }
            // Otherwise oldPrimary is Pareto-dominated by `best` -> drop cleanly
        }

        out.clear();
        out.addAll(validated);
    }

    private static boolean hasMetroLeg(Plan plan) {
        if (plan == null) return false;
        for (Leg l : plan.legs) {
            if (l.isMetro()) return true;
        }
        return false;
    }

    private static DrivePathEntry computeDriveEntry(ClientLevel level, double ax, double ay, double az,
                                                      double bx, double by, double bz) {
        List<double[]> pts = WalkPlanner.drivePath(level, ax, ay, az, bx, by, bz);
        return new DrivePathEntry(pts, WalkPlanner.lastDriveDisconnected(), WalkPlanner.lastDriveGapMeters());
    }

    private static Plan assembleDriveMetroPlan(ClientLevel level, double px, double py, double pz,
                                               double dx, double dy, double dz,
                                               MetroCandidate mc, RailwayIndex.StationNode exactDestStation,
                                               MetroNavConfig cfg, String strategyKey,
                                               Map<Long, DrivePathEntry> oDriveCache,
                                               Map<Long, DrivePathEntry> dDriveCache,
                                               Map<Long, List<double[]>> dWalkCache) {
        if (mc == null || mc.metro == null || mc.metro.legs.isEmpty()) return null;
        double driveSpeed = Math.max(4.0, cfg.driveSpeedMps);
        double[] oAccess = stationAccessPoint(mc.origin, level, px, py, pz);
        double[] dAccess = stationAccessPoint(mc.dest, level, dx, dy, dz);
        DrivePathEntry d1Entry = oDriveCache.computeIfAbsent(mc.origin.id,
                id -> computeDriveEntry(level, px, py, pz, oAccess[0], oAccess[1], oAccess[2]));
        List<double[]> d1Pts = d1Entry.points;
        double d1Dist = WalkPlanner.pathLength(d1Pts);
        double destAccessGap = Math.hypot(dx - dAccess[0], dz - dAccess[2]);
        boolean lastWalk = destAccessGap <= 45.0;
        List<double[]> d2Pts;
        boolean d2Disconnected = false;
        double d2Gap = 0.0;
        if (lastWalk) {
            d2Pts = dWalkCache.computeIfAbsent(mc.dest.id,
                    id -> WalkPlanner.path(level, dAccess[0], dAccess[1], dAccess[2], dx, dy, dz));
        } else {
            DrivePathEntry d2Entry = dDriveCache.computeIfAbsent(mc.dest.id,
                    id -> computeDriveEntry(level, dAccess[0], dAccess[1], dAccess[2], dx, dy, dz));
            d2Pts = d2Entry.points;
            d2Disconnected = d2Entry.disconnected;
            d2Gap = d2Entry.gapMeters;
        }
        double d2Dist = WalkPlanner.pathLength(d2Pts);
        double egressSpeed = lastWalk ? Math.max(2.0, cfg.walkSpeedMps) : driveSpeed;

        Plan pr = new Plan();
        pr.unreachable = false;
        pr.strategyKey = strategyKey;
        pr.destX = dx;
        pr.destY = dy;
        pr.destZ = dz;
        if (exactDestStation != null) {
            pr.destinationName = exactDestStation.name;
            pr.destStationId = exactDestStation.id;
        }
        double extraSec = 0.0;
        if (d1Pts.size() >= 2 && d1Dist >= 8.0) {
            Leg l1 = new Leg();
            l1.kind = DRIVE;
            l1.name = I18n.tr("metronav.plan.drive_to", mc.origin.name);
            l1.color = DRIVE_COLOR;
            l1.speed = driveSpeed;
            l1.points.addAll(d1Pts);
            l1.distance = d1Dist;
            l1.roadDisconnected = d1Entry.disconnected;
            l1.roadGapMeters = d1Entry.gapMeters;
            pr.legs.add(l1);
            extraSec += d1Dist / driveSpeed;
        }
        pr.legs.addAll(mc.metro.legs);
        if ((d2Pts.size() >= 2 && d2Dist >= 8.0) || (!lastWalk && d2Disconnected && destAccessGap >= 8.0)) {
            Leg l2 = new Leg();
            l2.kind = lastWalk ? WALK : DRIVE;
            l2.name = I18n.tr(lastWalk ? "metronav.plan.walk_to_dest" : "metronav.plan.drive_to_dest");
            l2.color = lastWalk ? WALK_COLOR : DRIVE_COLOR;
            l2.speed = egressSpeed;
            l2.points.addAll(d2Pts);
            l2.distance = d2Dist;
            l2.roadDisconnected = d2Disconnected;
            l2.roadGapMeters = d2Gap;
            pr.legs.add(l2);
            extraSec += d2Dist / egressSpeed;
        }
        pr.estSeconds = mc.metro.estSeconds + extraSec;
        pr.recomputeTotalDistance();
        return pr;
    }

    /** Mixed plan: walking/driving to/from stations + metro in between. Always returns a plan. */
    public static Plan planMixed(RailwayIndex index, ClientLevel level,
                                 double px, double py, double pz,
                                 double dx, double dy, double dz, MetroNavConfig cfg) {
        return computePrimaryWithContext(index, level, px, py, pz, dx, dy, dz, cfg).primary;
    }

    private static MixedContext computePrimaryWithContext(RailwayIndex index, ClientLevel level,
                                                          double px, double py, double pz,
                                                          double dx, double dy, double dz, MetroNavConfig cfg) {
        MixedContext ctx = new MixedContext();
        Plan plan = new Plan();
        plan.unreachable = false;
        plan.destX = dx;
        plan.destY = dy;
        plan.destZ = dz;

        RailwayIndex.StationNode exactDestStation = index != null ? index.nearest(dx, dy, dz, 45) : null;
        if (exactDestStation != null) {
            plan.destinationName = exactDestStation.name;
            plan.destStationId = exactDestStation.id;
        }
        double directDist = Math.hypot(dx - px, dz - pz);

        // 车道级驾车导航模式：支持纯驾车，跨城长距且地铁联运确实更快时才选联运 (R1/R4)
        if (cfg.driveMode) {
            List<double[]> drivePts = WalkPlanner.drivePath(level, px, py, pz, dx, dy, dz);
            RoadGraph.Result driveRoad = WalkPlanner.lastRoad();
            boolean driveDisconnected = WalkPlanner.lastDriveDisconnected();
            double driveGap = WalkPlanner.lastDriveGapMeters();
            double driveDist = WalkPlanner.pathLength(drivePts);
            double driveSpeed = Math.max(4.0, cfg.driveSpeedMps);
            double driveSec = driveDist / driveSpeed + (driveDisconnected ? driveGap / Math.max(2.0, cfg.walkSpeedMps) : 0.0);

            Plan pureDrive = new Plan();
            pureDrive.unreachable = false;
            pureDrive.destX = dx;
            pureDrive.destY = dy;
            pureDrive.destZ = dz;
            if (exactDestStation != null) {
                pureDrive.destinationName = exactDestStation.name;
                pureDrive.destStationId = exactDestStation.id;
            }
            pureDrive.viaRoads = driveRoad != null;
            pureDrive.roadExtraMeters = walkDist0(driveDist, px, pz, dx, dz, driveRoad);
            Leg dl = new Leg();
            dl.kind = DRIVE;
            dl.name = I18n.tr("metronav.nav.drive_title");
            dl.color = DRIVE_COLOR;
            dl.speed = driveSpeed;
            dl.points.addAll(drivePts);
            dl.distance = driveDist;
            dl.roadDisconnected = driveDisconnected;
            dl.roadGapMeters = driveGap;
            pureDrive.legs.add(dl);
            pureDrive.estSeconds = driveSec;
            pureDrive.recomputeTotalDistance();
            if (driveDisconnected) {
                pureDrive.decisionNote = drivePts.size() >= 2
                        ? I18n.tr("metronav.nav.drive_roadside_hint", Math.round(driveGap))
                        : I18n.tr("metronav.nav.drive_no_road_hint");
            } else {
                pureDrive.decisionNote = pureDrive.viaRoads
                        ? I18n.tr(driveRoad.vehicle ? "metronav.plan.wide_road" : "metronav.plan.road_avoid", NavText.distance(driveDist))
                        : I18n.tr("metronav.plan.beyond_loaded");
            }
            ctx.pureDirectPlan = pureDrive;

            if (directDist >= 220.0) {
                // R13: Generous pre-screen over top-3 candidates so real-road detours never drop valid P+R early
                List<MetroCandidate> prCands = topMetroCandidates(index, px, pz, dx, dz, driveSpeed, cfg,
                        cfg.transferPenaltySeconds, 1.0, 3, ctx.metroCache);
                Plan bestPr = null;
                for (MetroCandidate mc : prCands) {
                    if (mc.estTotalSec > driveSec * 1.35 + 30.0) continue;
                    Plan pr = assembleDriveMetroPlan(level, px, py, pz, dx, dy, dz, mc, exactDestStation, cfg,
                            "metronav.route.opt.fastest", ctx.oDriveCache, ctx.dDriveCache, ctx.dWalkCache);
                    if (pr != null && (bestPr == null || pr.estSeconds < bestPr.estSeconds)) {
                        bestPr = pr;
                    }
                }
                // R1 / R13: Unified criterion — pick P+R as Fastest iff genuinely faster or equal to pure drive
                if (bestPr != null && bestPr.estSeconds <= driveSec) {
                    bestPr.viaRoads = pureDrive.viaRoads;
                    bestPr.roadExtraMeters = pureDrive.roadExtraMeters;
                    bestPr.decisionNote = I18n.tr("metronav.plan.drive_metro_note",
                            NavText.duration(bestPr.estSeconds), NavText.duration(driveSec));
                    ctx.primary = bestPr;
                    return ctx;
                }
            }
            ctx.primary = pureDrive;
            return ctx;
        }

        // 目的地恰好是车站中心时，纯步行目标点对齐到车站出入口/边界，避免多算站内 100~200m
        double walkTargetX = dx;
        double walkTargetY = dy;
        double walkTargetZ = dz;
        if (exactDestStation != null && Math.hypot(dx - exactDestStation.x, dz - exactDestStation.z) <= 8.0) {
            double[] stAccess = stationAccessPoint(exactDestStation, level, px, py, pz);
            walkTargetX = stAccess[0];
            walkTargetY = stAccess[1];
            walkTargetZ = stAccess[2];
        }
        List<double[]> walkPts = WalkPlanner.path(level, px, py, pz, walkTargetX, walkTargetY, walkTargetZ);
        RoadGraph.Result walkRoad = WalkPlanner.lastRoad();
        plan.viaRoads = walkRoad != null;
        double walkDist = WalkPlanner.pathLength(walkPts);
        plan.roadExtraMeters = walkDist0(walkDist, px, pz, walkTargetX, walkTargetZ, walkRoad);
        double walkSpeed = Math.max(0.5, cfg.walkSpeedMps);
        double walkSec = walkDist / walkSpeed;

        // Cache reusable pure-walk plan for R1/R4
        Plan pureWalk = new Plan();
        pureWalk.unreachable = false;
        pureWalk.destX = walkTargetX;
        pureWalk.destY = walkTargetY;
        pureWalk.destZ = walkTargetZ;
        if (exactDestStation != null) {
            pureWalk.destinationName = exactDestStation.name;
            pureWalk.destStationId = exactDestStation.id;
        }
        pureWalk.viaRoads = plan.viaRoads;
        pureWalk.roadExtraMeters = plan.roadExtraMeters;
        Leg pwl = new Leg();
        pwl.kind = WALK;
        pwl.name = exactDestStation != null
                ? I18n.tr("metronav.plan.walk_to", exactDestStation.name)
                : I18n.tr("metronav.plan.walk_towards_dest");
        pwl.color = WALK_COLOR;
        pwl.speed = cfg.walkSpeedMps;
        pwl.points.addAll(walkPts);
        pwl.distance = walkDist;
        pureWalk.legs.add(pwl);
        pureWalk.estSeconds = walkSec;
        pureWalk.recomputeTotalDistance();
        ctx.pureDirectPlan = pureWalk;

        MetroCandidate mc = bestMetroCandidate(index, px, pz, dx, dz, walkSpeed, cfg, ctx.metroCache);
        RailwayIndex.StationNode originStation = mc != null ? mc.origin : (index != null ? index.nearest(px, py, pz, 600) : null);
        RailwayIndex.StationNode destStation = mc != null ? mc.dest : (index != null ? index.nearest(dx, dy, dz, 600) : null);

        List<double[]> w1 = null;
        List<double[]> w2 = null;
        Plan metro = null;
        double metroTotalSec = Double.MAX_VALUE;
        if (mc != null) {
            double[] oAccess = stationAccessPoint(mc.origin, level, px, py, pz);
            double[] dAccess = stationAccessPoint(mc.dest, level, dx, dy, dz);
            w1 = WalkPlanner.path(level, px, py, pz, oAccess[0], oAccess[1], oAccess[2]);
            w2 = WalkPlanner.path(level, dAccess[0], dAccess[1], dAccess[2], dx, dy, dz);
            // R4: Seed caches so planMixedAlternatives never recomputes these walks
            ctx.oWalkCache.put(mc.origin.id, w1);
            ctx.dWalkCache.put(mc.dest.id, w2);
            double w1d = WalkPlanner.pathLength(w1);
            double w2d = WalkPlanner.pathLength(w2);
            double incWalk = (w1.size() >= 2 && w1d >= 6.0 ? w1d : 0.0) + (w2.size() >= 2 && w2d >= 6.0 ? w2d : 0.0);
            metroTotalSec = mc.metro.estSeconds + incWalk / walkSpeed;
            metro = mc.metro;
        }

        boolean useMetro = metro != null
                && (metroTotalSec <= walkSec * 1.2 || (exactDestStation != null && metroTotalSec <= walkSec * 1.6));

        String detourNote = plan.roadExtraMeters > 20
                ? I18n.tr("metronav.plan.road_detour", Math.round(plan.roadExtraMeters)) : "";
        String roadNote = plan.viaRoads
                ? I18n.tr("metronav.plan.road_auto", NavText.distance(walkDist), detourNote)
                : I18n.tr("metronav.plan.road_straight");
        if (useMetro) {
            String walkXfer = metro.walkTransferMeters > 1
                    ? I18n.tr("metronav.plan.walk_transfer_extra", Math.round(metro.walkTransferMeters)) : "";
            plan.decisionNote = I18n.tr("metronav.plan.metro_vs_walk",
                    NavText.duration(metroTotalSec), NavText.duration(walkSec),
                    Math.round(cfg.boardingPenaltySeconds), Math.round(cfg.transferPenaltySeconds), walkXfer);
        } else if (originStation == null) {
            plan.decisionNote = I18n.tr("metronav.plan.no_origin_station", roadNote);
        } else if (destStation == null) {
            plan.decisionNote = I18n.tr("metronav.plan.no_dest_station", roadNote);
        } else if (metro == null) {
            plan.decisionNote = I18n.tr("metronav.plan.no_metro_path", originStation.name, destStation.name, roadNote);
        } else {
            plan.decisionNote = I18n.tr("metronav.plan.metro_slower",
                    NavText.duration(metroTotalSec), NavText.duration(walkSec),
                    Math.round(cfg.boardingPenaltySeconds), Math.round(cfg.transferPenaltySeconds), roadNote);
        }
        pureWalk.decisionNote = plan.decisionNote;

        if (useMetro && w1 != null && w2 != null) {
            double w1d = WalkPlanner.pathLength(w1);
            double w2d = WalkPlanner.pathLength(w2);
            if (w1.size() >= 2 && w1d >= 6.0) {
                Leg wl = new Leg();
                wl.kind = WALK;
                wl.name = I18n.tr("metronav.plan.walk_to", originStation.name);
                wl.color = WALK_COLOR;
                wl.speed = cfg.walkSpeedMps;
                wl.points.addAll(w1);
                wl.distance = w1d;
                plan.legs.add(wl);
            }
            plan.legs.addAll(metro.legs);
            if (w2.size() >= 2 && w2d >= 6.0) {
                Leg wl2 = new Leg();
                wl2.kind = WALK;
                wl2.name = I18n.tr("metronav.plan.walk_to_dest");
                wl2.color = WALK_COLOR;
                wl2.speed = cfg.walkSpeedMps;
                wl2.points.addAll(w2);
                wl2.distance = w2d;
                plan.legs.add(wl2);
            }
            plan.walkTransferMeters = metro.walkTransferMeters;
            plan.estSeconds = metroTotalSec;
            plan.recomputeTotalDistance();
            ctx.primary = plan;
        } else {
            ctx.primary = pureWalk;
        }
        return ctx;
    }

    private static void tryHop(RailwayIndex index, State cur, RailwayIndex.RouteNode rn, int to,
                               double speed, double dwell, Map<NodeKey, Double> best, PriorityQueue<State> pq) {
        long toId = rn.stationIds.get(to);
        if (toId == cur.key.station) {
            return;
        }
        RailwayIndex.StationNode a = index.stations.get(cur.key.station);
        RailwayIndex.StationNode b = index.stations.get(toId);
        if (a == null || b == null) {
            return;
        }
        double dist = Math.sqrt((b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y) + (b.z - a.z) * (b.z - a.z));
        double effSpeed = speed > 0 ? speed : 11.0;
        double stepCost = dwell + dist / effSpeed;
        double nc = cur.cost + stepCost;
        double nrc = cur.realCost + stepCost;
        NodeKey nk = new NodeKey(toId, cur.key.route);
        double[] pt = to >= 0 && to < rn.stationPoints.size() ? rn.stationPoints.get(to) : null;
        if (nc < best.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
            best.put(nk, nc);
            pq.add(new State(nk, nc, nrc, cur, 0, pt));
        }
    }

    private static double speedOf(RailwayIndex.RouteNode rn, MetroNavConfig cfg) {
        if (rn.mode == org.mtr.core.data.TransportMode.TRAIN && cfg.metroSpeedMps > 0) {
            // 列车用配置的平均旅速：TransportMode.TRAIN 的默认值(20 km/h)远低于实际列车，
            // 直接用它会让地铁时间被放大约 3 倍，规划器于是永远选择步行。
            return cfg.metroSpeedMps;
        }
        if (rn.mode != null && rn.mode.defaultSpeedMetersPerMillisecond > 0) {
            return rn.mode.defaultSpeedMetersPerMillisecond * 1000.0;
        }
        return 11.0;
    }

    private static double distance(RailwayIndex index, long aId, long bId) {
        RailwayIndex.StationNode a = index.stations.get(aId);
        RailwayIndex.StationNode b = index.stations.get(bId);
        if (a == null || b == null) {
            return 0;
        }
        return Math.sqrt((b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y) + (b.z - a.z) * (b.z - a.z));
    }
}
