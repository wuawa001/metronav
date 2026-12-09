package com.metronav.nav;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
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
            double sum = walkTransferMeters;
            for (Leg l : legs) {
                if (l.kind == WALK) {
                    sum += l.distance;
                }
            }
            return sum;
        }

        public String routeSignature() {
            StringBuilder sb = new StringBuilder();
            for (Leg l : legs) {
                if (sb.length() > 0) sb.append('|');
                if (l.isMetro()) {
                    long s0 = l.stationIds.isEmpty() ? 0L : l.stationIds.get(0);
                    long s1 = l.stationIds.isEmpty() ? 0L : l.stationIds.get(l.stationIds.size() - 1);
                    sb.append("M:").append(l.routeId).append(':').append(s0).append('>').append(s1);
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
                plan.walkTransferMeters += st.walkLink;
                plan.totalDistance += st.walkLink;
            }
            if (st.key.route == -1) {
                continue;
            }
            long rid = routeList.get(st.key.route).id;
            if (rid != curRouteId) {
                if (curLeg != null) {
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
        if (curLeg != null) {
            finishLeg(index, routeList, routeIndexById, curLeg, plan);
        }
        for (Leg leg : plan.legs) {
            plan.totalDistance += leg.distance;
        }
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

    /** 查找距离 (x, z) 在 maxRadius 格内最近的至多 limit 个车站（按水平距离升序）。 */
    private static List<RailwayIndex.StationNode> nearestStations(RailwayIndex index, double x, double z,
                                                                  double maxRadius, int limit) {
        List<RailwayIndex.StationNode> list = new ArrayList<>();
        if (index == null || index.stations.isEmpty()) {
            return list;
        }
        double r2 = maxRadius * maxRadius;
        for (RailwayIndex.StationNode sn : index.stations.values()) {
            double dx = sn.x - x;
            double dz = sn.z - z;
            if (dx * dx + dz * dz <= r2) {
                list.add(sn);
            }
        }
        list.sort((a, b) -> Double.compare(
                (a.x - x) * (a.x - x) + (a.z - z) * (a.z - z),
                (b.x - x) * (b.x - x) + (b.z - z) * (b.z - z)));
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

        MetroCandidate(RailwayIndex.StationNode origin, RailwayIndex.StationNode dest, Plan metro, double estTotalSec) {
            this.origin = origin;
            this.dest = dest;
            this.metro = metro;
            this.estTotalSec = estTotalSec;
        }
    }

    /** 在起终点 600 格内至多 3×3 候选车站组合中选出综合最优的可达地铁方案。 */
    private static MetroCandidate bestMetroCandidate(RailwayIndex index, double px, double pz,
                                                     double dx, double dz, double accessSpeed, MetroNavConfig cfg) {
        return bestMetroCandidate(index, px, pz, dx, dz, accessSpeed, cfg, cfg.transferPenaltySeconds, 1.0);
    }

    private static MetroCandidate bestMetroCandidate(RailwayIndex index, double px, double pz,
                                                     double dx, double dz, double accessSpeed, MetroNavConfig cfg,
                                                     double searchTransferPenalty, double accessWeight) {
        List<RailwayIndex.StationNode> origins = nearestStations(index, px, pz, 600.0, 3);
        List<RailwayIndex.StationNode> dests = nearestStations(index, dx, dz, 600.0, 3);
        if (origins.isEmpty() || dests.isEmpty()) {
            return null;
        }
        double sp = Math.max(2.0, accessSpeed);
        double aw = Math.max(0.5, accessWeight);
        double extraTransferBias = Math.max(0.0, searchTransferPenalty - cfg.transferPenaltySeconds);
        MetroCandidate best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (RailwayIndex.StationNode o : origins) {
            double d1 = Math.hypot(o.x - px, o.z - pz);
            for (RailwayIndex.StationNode d : dests) {
                if (o.id == d.id) {
                    continue;
                }
                double d2 = Math.hypot(dx - d.x, dz - d.z);
                Plan mp = planMetro(index, o.id, d.id, cfg, searchTransferPenalty);
                if (mp == null || mp.unreachable || mp.legs.isEmpty()) {
                    continue;
                }
                double realEst = mp.estSeconds + (d1 + d2) / sp;
                double score = mp.estSeconds + mp.transferCount() * extraTransferBias + ((d1 + d2) / sp) * aw;
                if (best == null || score < bestScore) {
                    bestScore = score;
                    best = new MetroCandidate(o, d, mp, realEst);
                }
            }
        }
        return best;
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
        List<double[]> w1 = originWalkCache.computeIfAbsent(mc.origin.id,
                id -> WalkPlanner.path(level, px, py, pz, mc.origin.x, mc.origin.y, mc.origin.z));
        List<double[]> w2 = destWalkCache.computeIfAbsent(mc.dest.id,
                id -> WalkPlanner.path(level, mc.dest.x, mc.dest.y, mc.dest.z, dx, dy, dz));
        double w1d = WalkPlanner.pathLength(w1);
        double w2d = WalkPlanner.pathLength(w2);
        double totalSec = mc.metro.estSeconds + (w1d + w2d) / walkSpeed;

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
        if (w1.size() >= 2 && w1d >= 6.0) {
            Leg wl = new Leg();
            wl.kind = WALK;
            wl.name = I18n.tr("metronav.plan.walk_to", mc.origin.name);
            wl.color = WALK_COLOR;
            wl.speed = cfg.walkSpeedMps;
            wl.points.addAll(w1);
            wl.distance = w1d;
            p.legs.add(wl);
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
        }
        p.walkTransferMeters = mc.metro.walkTransferMeters;
        p.estSeconds = totalSec;
        p.totalDistance = mc.metro.totalDistance + w1d + w2d;
        return p;
    }

    /**
     * 计算多套不重复的出行对比方案（至多 3 套）：
     * - 步行+地铁模式：最快推荐 / 少换乘 / 少步行
     * - 车道驾车模式：自动推荐（P+R 联运或全程驾车） + 另一套对比方案
     */
    public static List<Plan> planMixedAlternatives(RailwayIndex index, ClientLevel level,
                                                   double px, double py, double pz,
                                                   double dx, double dy, double dz, MetroNavConfig cfg) {
        List<Plan> out = new ArrayList<>();
        Plan primary = planMixed(index, level, px, py, pz, dx, dy, dz, cfg);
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
            boolean primaryHasMetro = false;
            for (Leg l : primary.legs) {
                if (l.isMetro()) {
                    primaryHasMetro = true;
                    break;
                }
            }
            if (primaryHasMetro) {
                List<double[]> drivePts = WalkPlanner.drivePath(level, px, py, pz, dx, dy, dz);
                double driveDist = WalkPlanner.pathLength(drivePts);
                double driveSpeed = Math.max(4.0, cfg.driveSpeedMps);
                Plan pureDrive = new Plan();
                pureDrive.unreachable = false;
                pureDrive.strategyKey = "metronav.route.opt.pure_drive";
                pureDrive.destX = dx;
                pureDrive.destY = dy;
                pureDrive.destZ = dz;
                if (exactDestStation != null) {
                    pureDrive.destinationName = exactDestStation.name;
                    pureDrive.destStationId = exactDestStation.id;
                }
                Leg dl = new Leg();
                dl.kind = DRIVE;
                dl.name = I18n.tr("metronav.nav.drive_title");
                dl.color = DRIVE_COLOR;
                dl.speed = driveSpeed;
                dl.points.addAll(drivePts);
                dl.distance = driveDist;
                pureDrive.legs.add(dl);
                pureDrive.estSeconds = driveDist / driveSpeed;
                pureDrive.totalDistance = driveDist;
                if (seen.add(pureDrive.routeSignature())) {
                    out.add(pureDrive);
                }
            } else if (Math.hypot(dx - px, dz - pz) >= 220.0) {
                double driveSpeed = Math.max(4.0, cfg.driveSpeedMps);
                MetroCandidate mc = bestMetroCandidate(index, px, pz, dx, dz, driveSpeed, cfg);
                if (mc != null && mc.estTotalSec <= primary.estSeconds * 1.45 + 60.0) {
                    List<double[]> d1Pts = WalkPlanner.drivePath(level, px, py, pz, mc.origin.x, mc.origin.y, mc.origin.z);
                    double d1Dist = WalkPlanner.pathLength(d1Pts);
                    boolean lastWalk = Math.hypot(dx - mc.dest.x, dz - mc.dest.z) <= 45.0;
                    List<double[]> d2Pts = lastWalk
                            ? WalkPlanner.path(level, mc.dest.x, mc.dest.y, mc.dest.z, dx, dy, dz)
                            : WalkPlanner.drivePath(level, mc.dest.x, mc.dest.y, mc.dest.z, dx, dy, dz);
                    double d2Dist = WalkPlanner.pathLength(d2Pts);
                    double egressSpeed = lastWalk ? Math.max(2.0, cfg.walkSpeedMps) : driveSpeed;
                    Plan pr = new Plan();
                    pr.unreachable = false;
                    pr.strategyKey = "metronav.route.opt.metro_pr";
                    pr.destX = dx;
                    pr.destY = dy;
                    pr.destZ = dz;
                    if (exactDestStation != null) {
                        pr.destinationName = exactDestStation.name;
                        pr.destStationId = exactDestStation.id;
                    }
                    if (d1Pts.size() >= 2 && d1Dist >= 8.0) {
                        Leg l1 = new Leg();
                        l1.kind = DRIVE;
                        l1.name = I18n.tr("metronav.plan.drive_to", mc.origin.name);
                        l1.color = DRIVE_COLOR;
                        l1.speed = driveSpeed;
                        l1.points.addAll(d1Pts);
                        l1.distance = d1Dist;
                        pr.legs.add(l1);
                    }
                    pr.legs.addAll(mc.metro.legs);
                    if (d2Pts.size() >= 2 && d2Dist >= 8.0) {
                        Leg l2 = new Leg();
                        l2.kind = lastWalk ? WALK : DRIVE;
                        l2.name = I18n.tr(lastWalk ? "metronav.plan.walk_to_dest" : "metronav.plan.drive_to_dest");
                        l2.color = lastWalk ? WALK_COLOR : DRIVE_COLOR;
                        l2.speed = egressSpeed;
                        l2.points.addAll(d2Pts);
                        l2.distance = d2Dist;
                        pr.legs.add(l2);
                    }
                    pr.estSeconds = mc.metro.estSeconds + d1Dist / driveSpeed + d2Dist / egressSpeed;
                    pr.totalDistance = mc.metro.totalDistance + d1Dist + d2Dist;
                    if (seen.add(pr.routeSignature())) {
                        out.add(pr);
                    }
                }
            }
            return out;
        }

        double walkSpeed = Math.max(0.5, cfg.walkSpeedMps);
        Map<Long, List<double[]>> oCache = new HashMap<>();
        Map<Long, List<double[]>> dCache = new HashMap<>();
        boolean primaryHasMetro = false;
        for (Leg l : primary.legs) {
            if (l.isMetro()) {
                primaryHasMetro = true;
                break;
            }
        }

        // Strategy 2: Less Transfers (heavily penalize transfers to surface 0-transfer or fewer-transfer paths)
        double highTransferPen = Math.max(cfg.transferPenaltySeconds * 4.0, 720.0);
        MetroCandidate mcLessXfer = bestMetroCandidate(index, px, pz, dx, dz, walkSpeed, cfg, highTransferPen, 1.0);
        if (mcLessXfer != null) {
            Plan alt = assembleWalkMetroPlan(level, px, py, pz, dx, dy, dz, mcLessXfer, exactDestStation, cfg,
                    "metronav.route.opt.less_transfer", oCache, dCache);
            if (alt != null && alt.estSeconds <= primary.estSeconds * 1.75 + 120.0
                    && (!primaryHasMetro || alt.transferCount() < primary.transferCount())
                    && seen.add(alt.routeSignature())) {
                out.add(alt);
            }
        }

        // Strategy 3: Less Walking (3x weight on access/egress walk -> boards/alights at closest stations)
        MetroCandidate mcLessWalk = bestMetroCandidate(index, px, pz, dx, dz, walkSpeed, cfg, cfg.transferPenaltySeconds, 3.0);
        if (mcLessWalk != null && out.size() < 3) {
            Plan alt = assembleWalkMetroPlan(level, px, py, pz, dx, dy, dz, mcLessWalk, exactDestStation, cfg,
                    "metronav.route.opt.less_walk", oCache, dCache);
            if (alt != null && alt.estSeconds <= primary.estSeconds * 1.85 + 120.0
                    && alt.walkDistance() + 30.0 < primary.walkDistance()
                    && seen.add(alt.routeSignature())) {
                out.add(alt);
            }
        }

        return out;
    }

    /** Mixed plan: walking/driving to/from stations + metro in between. Always returns a plan. */
    public static Plan planMixed(RailwayIndex index, ClientLevel level,
                                 double px, double py, double pz,
                                 double dx, double dy, double dz, MetroNavConfig cfg) {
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

        // 车道级驾车导航模式：支持纯驾车，跨城长距且地铁更快时自动规划「驾车接驳 -> 地铁 -> 末段驾车/步行」联运
        if (cfg.driveMode) {
            List<double[]> drivePts = WalkPlanner.drivePath(level, px, py, pz, dx, dy, dz);
            RoadGraph.Result driveRoad = WalkPlanner.lastRoad();
            plan.viaRoads = driveRoad != null;
            double driveDist = WalkPlanner.pathLength(drivePts);
            plan.roadExtraMeters = walkDist0(driveDist, px, pz, dx, dz, driveRoad);
            double driveSpeed = Math.max(4.0, cfg.driveSpeedMps);
            double driveSec = driveDist / driveSpeed;

            if (directDist >= 220.0) {
                MetroCandidate mc = bestMetroCandidate(index, px, pz, dx, dz, driveSpeed, cfg);
                if (mc != null && mc.estTotalSec <= driveSec * 1.15) {
                    List<double[]> d1Pts = WalkPlanner.drivePath(level, px, py, pz, mc.origin.x, mc.origin.y, mc.origin.z);
                    double d1Dist = WalkPlanner.pathLength(d1Pts);
                    double d2Straight = Math.hypot(dx - mc.dest.x, dz - mc.dest.z);
                    boolean lastWalk = d2Straight <= 45.0;
                    List<double[]> d2Pts = lastWalk
                            ? WalkPlanner.path(level, mc.dest.x, mc.dest.y, mc.dest.z, dx, dy, dz)
                            : WalkPlanner.drivePath(level, mc.dest.x, mc.dest.y, mc.dest.z, dx, dy, dz);
                    double d2Dist = WalkPlanner.pathLength(d2Pts);
                    double egressSpeed = lastWalk ? Math.max(2.0, cfg.walkSpeedMps) : driveSpeed;
                    double metroTotalSec = mc.metro.estSeconds + d1Dist / driveSpeed + d2Dist / egressSpeed;
                    if (metroTotalSec <= driveSec * 1.18) {
                        if (d1Pts.size() >= 2 && d1Dist >= 8.0) {
                            Leg l1 = new Leg();
                            l1.kind = DRIVE;
                            l1.name = I18n.tr("metronav.plan.drive_to", mc.origin.name);
                            l1.color = DRIVE_COLOR;
                            l1.speed = driveSpeed;
                            l1.points.addAll(d1Pts);
                            l1.distance = d1Dist;
                            plan.legs.add(l1);
                        }
                        plan.legs.addAll(mc.metro.legs);
                        if (d2Pts.size() >= 2 && d2Dist >= 8.0) {
                            Leg l2 = new Leg();
                            l2.kind = lastWalk ? WALK : DRIVE;
                            l2.name = I18n.tr(lastWalk ? "metronav.plan.walk_to_dest" : "metronav.plan.drive_to_dest");
                            l2.color = lastWalk ? WALK_COLOR : DRIVE_COLOR;
                            l2.speed = egressSpeed;
                            l2.points.addAll(d2Pts);
                            l2.distance = d2Dist;
                            plan.legs.add(l2);
                        }
                        plan.estSeconds = metroTotalSec;
                        plan.totalDistance = mc.metro.totalDistance + d1Dist + d2Dist;
                        plan.decisionNote = I18n.tr("metronav.plan.drive_metro_note",
                                NavText.duration(metroTotalSec), NavText.duration(driveSec));
                        return plan;
                    }
                }
            }

            Leg dl = new Leg();
            dl.kind = DRIVE;
            dl.name = I18n.tr("metronav.nav.drive_title");
            dl.color = DRIVE_COLOR;
            dl.speed = driveSpeed;
            dl.points.addAll(drivePts);
            dl.distance = driveDist;
            plan.legs.add(dl);
            plan.estSeconds = driveSec;
            plan.totalDistance = driveDist;
            plan.decisionNote = plan.viaRoads
                    ? I18n.tr(driveRoad.vehicle ? "metronav.plan.wide_road" : "metronav.plan.road_avoid", NavText.distance(driveDist))
                    : I18n.tr("metronav.plan.beyond_loaded");
            return plan;
        }

        List<double[]> walkPts = WalkPlanner.path(level, px, py, pz, dx, dy, dz);
        RoadGraph.Result walkRoad = WalkPlanner.lastRoad();
        plan.viaRoads = walkRoad != null;
        double walkDist = WalkPlanner.pathLength(walkPts);
        plan.roadExtraMeters = walkDist0(walkDist, px, pz, dx, dz, walkRoad);
        double walkSpeed = Math.max(0.5, cfg.walkSpeedMps);
        double walkSec = walkDist / walkSpeed;

        MetroCandidate mc = bestMetroCandidate(index, px, pz, dx, dz, walkSpeed, cfg);
        RailwayIndex.StationNode originStation = mc != null ? mc.origin : (index != null ? index.nearest(px, py, pz, 600) : null);
        RailwayIndex.StationNode destStation = mc != null ? mc.dest : (index != null ? index.nearest(dx, dy, dz, 600) : null);

        List<double[]> w1 = null;
        List<double[]> w2 = null;
        Plan metro = null;
        double metroTotalSec = Double.MAX_VALUE;
        if (mc != null) {
            w1 = WalkPlanner.path(level, px, py, pz, mc.origin.x, mc.origin.y, mc.origin.z);
            w2 = WalkPlanner.path(level, mc.dest.x, mc.dest.y, mc.dest.z, dx, dy, dz);
            double w1d = WalkPlanner.pathLength(w1);
            double w2d = WalkPlanner.pathLength(w2);
            metroTotalSec = mc.metro.estSeconds + (w1d + w2d) / walkSpeed;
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
            plan.estSeconds = metroTotalSec;
            plan.totalDistance = metro.totalDistance + w1d + w2d;
        } else {
            Leg wl = new Leg();
            wl.kind = WALK;
            wl.name = I18n.tr("metronav.plan.walk_towards_dest");
            wl.color = WALK_COLOR;
            wl.speed = cfg.walkSpeedMps;
            wl.points.addAll(walkPts);
            wl.distance = walkDist;
            plan.legs.add(wl);
            plan.estSeconds = walkSec;
            plan.totalDistance = walkDist;
        }
        return plan;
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
