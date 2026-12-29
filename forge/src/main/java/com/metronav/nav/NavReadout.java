package com.metronav.nav;

import com.metronav.I18n;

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
    public final double remSeconds;
    public final double progress;
    public final String hint;
    public final int transitStopsRemaining;
    public final boolean transitAlight;
    public final NavigationSession.TransitCue transitCue;

    private NavReadout(
            State state,
            String header,
            String lineName,
            int lineColor,
            String instruction,
            String distanceLabel,
            String nextLabel,
            String etaLabel,
            double remSeconds,
            double progress,
            String hint,
            int transitStopsRemaining,
            boolean transitAlight,
            NavigationSession.TransitCue transitCue) {
        this.state = state;
        this.header = header;
        this.lineName = lineName == null ? "" : lineName;
        this.lineColor = lineColor;
        this.instruction = instruction == null ? "" : instruction;
        this.distanceLabel = distanceLabel == null ? "" : distanceLabel;
        this.nextLabel = nextLabel;
        this.etaLabel = etaLabel == null ? "" : etaLabel;
        this.remSeconds = remSeconds;
        this.progress = progress;
        this.hint = hint;
        this.transitStopsRemaining = transitStopsRemaining;
        this.transitAlight = transitAlight;
        this.transitCue = transitCue;
    }

    public static NavReadout of(NavigationSession session, double x, double y, double z) {
        if (session == null || !session.isActive()) {
            return null;
        }
        String header = I18n.tr("metronav.nav.header", session.destinationName());
        if (session.isArrived()) {
            return new NavReadout(
                    State.ARRIVED,
                    header,
                    "",
                    0,
                    I18n.tr("metronav.nav.arrived_inst", session.destinationName()),
                    "",
                    null,
                    "",
                    0.0,
                    1.0,
                    null,
                    0,
                    false,
                    null
            );
        }
        NavigationSession.Waypoint wp = session.currentTarget();
        if (wp == null) {
            return null;
        }
        double remDist = session.remainingDistance(x, z);
        double remSec = session.remainingSeconds(x, y, z);
        double chain = session.chainLength();
        double prog = chain > 1.0E-6 ? Math.max(0.0, Math.min(1.0, 1.0 - remDist / chain)) : 0.0;
        String distLabel = NavText.distance(remDist);
        String etaLabel = I18n.tr("metronav.nav.eta_approx", NavText.duration(remSec));
        String nextLabel = null;
        if (wp.isMetro()) {
            nextLabel = I18n.tr("metronav.nav.dist_to_station", NavText.station(wp.title), NavText.distance(wp.distanceTo(x, z)));
        } else {
            int upIdx = session.upcomingStationIndex();
            if (upIdx > session.currentIndex()) {
                NavigationSession.Waypoint upWp = session.waypointAt(upIdx);
                if (upWp != null) {
                    nextLabel = I18n.tr("metronav.nav.dist_to_station", NavText.station(upWp.title), NavText.distance(session.distanceAhead(upIdx, x, z)));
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
                    I18n.tr(replanned ? "metronav.nav.off_route_replanned" : "metronav.nav.off_route"),
                    distLabel,
                    nextLabel,
                    etaLabel,
                    remSec,
                    prog,
                    I18n.tr(replanned ? "metronav.nav.off_route_hint_replanned" : "metronav.nav.off_route_hint"),
                    0,
                    false,
                    null
            );
        }
        if (wp.isMetro()) {
            NavigationSession.TransitCue cue = session.transitCue(x, y, z);
            String inst = cue != null ? cue.text : wp.action;
            String hint = cue != null ? cue.hint : null;
            int stopsRem = cue != null ? cue.stopsRemaining : 0;
            boolean alightNow = cue != null && cue.phase == NavigationSession.TransitCue.Phase.ALIGHT;
            return new NavReadout(
                    State.TRANSIT,
                    header,
                    wp.lineName,
                    wp.lineColor,
                    inst,
                    distLabel,
                    nextLabel,
                    etaLabel,
                    remSec,
                    prog,
                    hint,
                    stopsRem,
                    alightNow,
                    cue
            );
        }
        String hint = null;
        if (wp.isDrive() && session.isCurrentLegRoadDisconnected()) {
            double gap = session.currentLegRoadGapMeters();
            hint = wp.disconnected
                    ? I18n.tr("metronav.nav.drive_no_road_hint")
                    : I18n.tr("metronav.nav.drive_roadside_hint", Math.round(gap));
        } else if (session.upcomingTransfer() != null) {
            hint = I18n.tr("metronav.nav.next_transfer", session.upcomingTransfer());
        }
        return new NavReadout(
                State.STEP,
                header,
                wp.lineName,
                wp.lineColor,
                wp.action,
                distLabel,
                nextLabel,
                etaLabel,
                remSec,
                prog,
                hint,
                0,
                false,
                null
        );
    }

    public boolean arrived() {
        return this.state == State.ARRIVED;
    }
}
