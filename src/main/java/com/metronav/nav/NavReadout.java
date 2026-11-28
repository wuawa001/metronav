package com.metronav.nav;

public final class NavReadout {
    public enum State {
        STEP,
        TRANSIT,
        OFF_ROUTE,
        ARRIVED
    }

    public final State state;
    public final String header;
    public final String lineName;
    public final int lineColor;
    public final String instruction;
    public final String distanceLabel;
    public final String nextLabel;
    public final String etaLabel;
    public final double progress;
    public final String hint;

    private NavReadout(
            State state,
            String header,
            String lineName,
            int lineColor,
            String instruction,
            String distanceLabel,
            String nextLabel,
            String etaLabel,
            double progress,
            String hint) {
        this.state = state;
        this.header = header;
        this.lineName = lineName == null ? "" : lineName;
        this.lineColor = lineColor;
        this.instruction = instruction == null ? "" : instruction;
        this.distanceLabel = distanceLabel == null ? "" : distanceLabel;
        this.nextLabel = nextLabel;
        this.etaLabel = etaLabel == null ? "" : etaLabel;
        this.progress = progress;
        this.hint = hint;
    }

    public static NavReadout of(NavigationSession session, double x, double y, double z) {
        if (session == null || !session.isActive()) {
            return null;
        }
        String header = "前往 " + session.destinationName();
        if (session.isArrived()) {
            return new NavReadout(
                    State.ARRIVED,
                    header,
                    "",
                    0,
                    session.destinationName() + " | 已到达目的地",
                    "",
                    null,
                    "",
                    1.0,
                    null
            );
        }
        NavigationSession.Waypoint wp = session.currentTarget();
        if (wp == null) {
            return null;
        }
        double remDist = session.remainingDistance(x, z);
        double chain = session.chainLength();
        double prog = chain > 1.0E-6 ? Math.max(0.0, Math.min(1.0, 1.0 - remDist / chain)) : 0.0;
        String distLabel = NavText.distance(remDist);
        String etaLabel = "约 " + NavText.duration(session.remainingSeconds(x, y, z));
        String nextLabel = null;
        if (wp.isMetro()) {
            nextLabel = "距 " + NavText.station(wp.title) + " " + NavText.distance(wp.distanceTo(x, z));
        } else {
            int upIdx = session.upcomingStationIndex();
            if (upIdx > session.currentIndex()) {
                NavigationSession.Waypoint upWp = session.waypointAt(upIdx);
                if (upWp != null) {
                    nextLabel = "距 " + NavText.station(upWp.title) + " " + NavText.distance(session.distanceAhead(upIdx, x, z));
                }
            }
        }
        if (session.offRoute()) {
            boolean replanned = session.replannedRecently();
            return new NavReadout(
                    State.OFF_ROUTE,
                    header,
                    wp.lineName,
                    wp.lineColor,
                    replanned ? "已偏离路线，已按当前位置重新规划" : "已偏离路线，正在指回路线",
                    distLabel,
                    nextLabel,
                    etaLabel,
                    prog,
                    replanned ? "路线已从当前位置重新计算，请跟随方向指引" : "最近的路线点在后方，请跟随箭头方向返回路线"
            );
        }
        if (wp.isMetro()) {
            NavigationSession.TransitCue cue = session.transitCue(x, y, z);
            String inst = cue != null ? cue.text : wp.action;
            String hint = cue != null ? cue.hint : null;
            return new NavReadout(
                    State.TRANSIT,
                    header,
                    wp.lineName,
                    wp.lineColor,
                    inst,
                    distLabel,
                    nextLabel,
                    etaLabel,
                    prog,
                    hint
            );
        }
        String hint = session.upcomingTransfer() != null ? "下一站换乘 " + session.upcomingTransfer() : null;
        return new NavReadout(
                State.STEP,
                header,
                wp.lineName,
                wp.lineColor,
                wp.action,
                distLabel,
                nextLabel,
                etaLabel,
                prog,
                hint
        );
    }

    public boolean arrived() {
        return this.state == State.ARRIVED;
    }
}
