package com.metronav.render;

import com.metronav.MetroNavConfig;
import com.metronav.gui.NavTheme;
import com.metronav.map.MapCache;
import com.metronav.nav.NavReadout;
import com.metronav.nav.NavigationSession;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

public final class NavHud {
    private static final String[] ARROWS = {"v", "/", "<", "\\", "^", "/", ">", "\\"};
    private static final String[] TURN_LABELS = {"掉头", "左后转", "左转", "左前方", "直行", "右前方", "右转", "右后转"};
    private static double lastRel = 0.0;
    private static int lastGeneration = -1;
    private static int lastWaypointIdx = -1;
    private static int lastIdx = -1;
    private static long lastArrowNano = 0L;

    private static double prevPlayerX = Double.NaN;
    private static double prevPlayerZ = Double.NaN;
    private static long prevSampleMs = 0L;
    private static double smoothSpeedMps = 0.0;

    private NavHud() {}

    public static void render(GuiGraphics ctx) {
        try {
            MapCache.get().backgroundTick(Minecraft.getInstance());
            NavigationSession session = NavigationSession.get();
            if (session == null || !session.isActive()) {
                return;
            }
            if (!MetroNavConfig.get().hudEnabled) {
                return;
            }
            Minecraft client = Minecraft.getInstance();
            if (client == null || client.player == null || client.font == null) {
                return;
            }

            double px = client.player.getX();
            double py = client.player.getY();
            double pz = client.player.getZ();
            float yaw = client.player.getYRot();

            updateSpeed(px, pz);

            NavReadout readout = NavReadout.of(session, px, py, pz);
            if (readout == null) {
                return;
            }

            Font font = client.font;
            NavigationSession.Waypoint target = session.currentTarget();
            int dirIdx = target != null ? computeArrowIndex(client, session, target) : 4;
            if (dirIdx < 0 || dirIdx > 7) dirIdx = 4;

            int x0 = 10;
            int y0 = 10;
            int cardW = 248;
            int topCardH = 56;

            int signColor;
            int iconIndex;
            String boxSubLabel;
            double stepDist = target != null ? target.distanceTo(px, pz) : 0.0;

            if (readout.state == NavReadout.State.ARRIVED) {
                signColor = NavTheme.SIGN_GREEN;
                iconIndex = 9;
                boxSubLabel = "已到达";
            } else if (readout.state == NavReadout.State.OFF_ROUTE) {
                signColor = NavTheme.SIGN_AMBER;
                iconIndex = dirIdx;
                boxSubLabel = shortDist(stepDist);
            } else if (readout.state == NavReadout.State.TRANSIT) {
                signColor = readout.lineColor != 0 ? NavTheme.opaque(readout.lineColor) : NavTheme.SIGN_BLUE;
                NavigationSession.TransitCue tc = session.transitCue(px, py, pz);
                if (tc != null && tc.phase == NavigationSession.TransitCue.Phase.ALIGHT) {
                    iconIndex = 0;
                    boxSubLabel = "请下车";
                } else if (tc != null && tc.stopsRemaining > 0) {
                    iconIndex = 8;
                    boxSubLabel = "剩" + tc.stopsRemaining + "站";
                } else {
                    iconIndex = 8;
                    boxSubLabel = shortDist(stepDist);
                }
            } else {
                signColor = NavTheme.SIGN_GREEN;
                iconIndex = dirIdx;
                boxSubLabel = shortDist(stepDist);
            }

            // 1. Top Turn-by-Turn / Transit Sign Banner
            int borderCol = readout.state == NavReadout.State.OFF_ROUTE ? 0xFFF87171 : NavTheme.BORDER_BRIGHT;
            NavTheme.drawRoundedCard(ctx, x0, y0, cardW, topCardH, NavTheme.BG_CARD, borderCol);
            ctx.fill(x0 + 2, y0 + 1, x0 + cardW - 2, y0 + 4, signColor);

            // Left Maneuver Sign Box (44 x 44)
            int boxX = x0 + 6;
            int boxY = y0 + 7;
            int boxS = 44;
            NavTheme.fillRoundedRect(ctx, boxX, boxY, boxS, boxS, signColor);
            ctx.fill(boxX + 2, boxY + 1, boxX + boxS - 2, boxY + 2, NavTheme.withAlpha(0xFFFFFF, 80));

            int iconColor = NavTheme.idealTextColor(signColor);
            NavTheme.drawManeuverIcon(ctx, boxX + boxS / 2, boxY + 15, iconIndex, iconColor);

            String trimmedSub = NavTheme.truncate(font, boxSubLabel, boxS - 4);
            int subW = font.width(trimmedSub);
            ctx.drawString(font, trimmedSub, boxX + (boxS - subW) / 2, boxY + 32, iconColor);

            int textX = boxX + boxS + 8;
            int availW = cardW - (textX - x0) - 8;

            // Row 1: Line Pill Badge + Destination Header
            String badgeText;
            int badgeRgb;
            if (readout.state == NavReadout.State.OFF_ROUTE) {
                badgeText = "偏离路线";
                badgeRgb = NavTheme.SIGN_RED;
            } else if (readout.state == NavReadout.State.ARRIVED) {
                badgeText = "到达终点";
                badgeRgb = NavTheme.SIGN_GREEN;
            } else if (!readout.lineName.isEmpty()) {
                badgeText = readout.lineName;
                badgeRgb = readout.lineColor != 0 ? readout.lineColor : 0x2563EB;
            } else {
                badgeText = "步行导航";
                badgeRgb = 0x0284C7;
            }
            int pillW = NavTheme.drawPillBadge(ctx, font, badgeText, textX, y0 + 7, badgeRgb);

            String headerStr = NavTheme.truncate(font, readout.header, availW - pillW - 6);
            ctx.drawString(font, headerStr, textX + pillW + 5, y0 + 9, NavTheme.TEXT_SECONDARY);

            // Row 2: Primary Action Instruction
            String mainInst = readout.instruction;
            if (readout.state == NavReadout.State.STEP && target != null && !target.isMetro()) {
                String turnHint = upcomingWalkTurn(session, px, pz);
                if (!turnHint.isEmpty() && !mainInst.contains(turnHint)) {
                    mainInst = TURN_LABELS[dirIdx] + " | " + mainInst + " (" + turnHint + ")";
                } else if (stepDist >= 1.5) {
                    mainInst = TURN_LABELS[dirIdx] + " | " + mainInst;
                }
            }
            String line2 = NavTheme.truncate(font, mainInst, availW);
            int instColor = readout.state == NavReadout.State.OFF_ROUTE ? NavTheme.TEXT_AMBER
                    : (readout.state == NavReadout.State.ARRIVED ? NavTheme.TEXT_GREEN : NavTheme.TEXT_PRIMARY);
            ctx.drawString(font, line2, textX, y0 + 24, instColor);

            // Row 3: Next Station / Hint / Distance Sub-bar
            String subLine;
            int subColor = NavTheme.TEXT_SECONDARY;
            if (readout.hint != null && !readout.hint.isEmpty()) {
                subLine = "提示: " + readout.hint;
                subColor = NavTheme.TEXT_AMBER;
            } else if (readout.nextLabel != null && !readout.nextLabel.isEmpty()) {
                subLine = readout.nextLabel + " | 全程剩 " + readout.distanceLabel;
                subColor = NavTheme.TEXT_SECONDARY;
            } else if (readout.state == NavReadout.State.ARRIVED) {
                subLine = "本次导航已完成，按 N 可重新选择目的地";
                subColor = NavTheme.TEXT_GREEN;
            } else {
                subLine = "距离终点剩余 " + readout.distanceLabel;
            }
            ctx.drawString(font, NavTheme.truncate(font, subLine, availW), textX, y0 + 39, subColor);

            // 2. Middle Route Timeline & Progress Bar Strip
            int stripY = y0 + topCardH + 3;
            int stripH = 26;
            NavTheme.drawRoundedCard(ctx, x0, stripY, cardW, stripH, NavTheme.BG_CARD, NavTheme.BORDER_SUBTLE);

            int barX = x0 + 8;
            int barY = stripY + 5;
            int barW = cardW - 16;
            int accentCol = readout.lineColor != 0 ? readout.lineColor : NavTheme.ACCENT_EMERALD;
            NavTheme.drawProgressBar(ctx, barX, barY, barW, 3, readout.progress, accentCol);

            String legChain = buildLegBreadcrumb(session);
            int pct = (int) Math.round(Math.max(0.0, Math.min(1.0, readout.progress)) * 100.0);
            String pctStr = pct + "%";
            int pctW = font.width(pctStr);
            ctx.drawString(font, NavTheme.truncate(font, legChain, barW - pctW - 8), barX, stripY + 13, NavTheme.TEXT_PRIMARY);
            ctx.drawString(font, pctStr, x0 + cardW - 8 - pctW, stripY + 13, NavTheme.TEXT_GREEN);

            // 3. Bottom Telemetry, ETA Clock & Speedometer Bar
            int botY = stripY + stripH + 3;
            int botH = 22;
            NavTheme.drawRoundedCard(ctx, x0, botY, cardW, botH, NavTheme.BG_APP_BAR, NavTheme.BORDER_SUBTLE);

            double remSec = session.remainingSeconds(px, py, pz);
            String etaClock = NavTheme.formatEtaClock(remSec);
            String etaText = readout.state == NavReadout.State.ARRIVED
                    ? "已抵达终点"
                    : "预计 " + etaClock + " 到达 (" + readout.etaLabel.replace("约 ", "") + ")";
            ctx.drawString(font, etaText, x0 + 8, botY + 7, NavTheme.TEXT_GREEN);

            String speedStr = String.format(Locale.ROOT, "%.1fm/s", smoothSpeedMps);
            String compassStr = NavTheme.cardinalHeading(yaw);
            String rightTelemetry = speedStr + " | " + compassStr + " | 按N地图";
            int rtW = font.width(rightTelemetry);
            ctx.drawString(font, rightTelemetry, x0 + cardW - 7 - rtW, botY + 7, NavTheme.TEXT_SECONDARY);
        } catch (Throwable ignored) {
        }
    }

    private static void updateSpeed(double px, double pz) {
        long now = System.currentTimeMillis();
        if (!Double.isNaN(prevPlayerX) && prevSampleMs > 0L) {
            long dt = now - prevSampleMs;
            if (dt >= 100L && dt <= 2000L) {
                double dist = Math.hypot(px - prevPlayerX, pz - prevPlayerZ);
                double instMps = dist / (dt / 1000.0);
                smoothSpeedMps = smoothSpeedMps * 0.65 + instMps * 0.35;
                if (smoothSpeedMps < 0.05) smoothSpeedMps = 0.0;
                prevPlayerX = px;
                prevPlayerZ = pz;
                prevSampleMs = now;
            } else if (dt > 2000L) {
                prevPlayerX = px;
                prevPlayerZ = pz;
                prevSampleMs = now;
                smoothSpeedMps = 0.0;
            }
        } else {
            prevPlayerX = px;
            prevPlayerZ = pz;
            prevSampleMs = now;
        }
    }

    private static String shortDist(double meters) {
        if (Double.isNaN(meters) || meters < 0) return "--";
        if (meters >= 1000.0) {
            return String.format(Locale.ROOT, "%.1fkm", meters / 1000.0);
        }
        return Math.round(meters) + "m";
    }

    private static String upcomingWalkTurn(NavigationSession session, double px, double pz) {
        int cur = session.currentIndex();
        int count = session.waypointCount();
        if (cur < 0 || cur + 1 >= count) return "";
        NavigationSession.Waypoint wp1 = session.waypointAt(cur);
        NavigationSession.Waypoint wp2 = session.waypointAt(cur + 1);
        if (wp1 == null || wp2 == null || wp1.isMetro() || wp2.isMetro()) return "";
        double d1 = wp1.distanceTo(px, pz);
        if (d1 > 35.0 || d1 < 1.5) return "";
        double a1 = Math.atan2(-(wp1.x - px), wp1.z - pz);
        double a2 = Math.atan2(-(wp2.x - wp1.x), wp2.z - wp1.z);
        double diff = Math.toDegrees(Math.atan2(Math.sin(a2 - a1), Math.cos(a2 - a1)));
        if (diff > 35.0) {
            return "前方" + Math.round(d1) + "m右转";
        } else if (diff < -35.0) {
            return "前方" + Math.round(d1) + "m左转";
        }
        return "";
    }

    private static String buildLegBreadcrumb(NavigationSession session) {
        int count = session.waypointCount();
        int curIdx = session.currentIndex();
        NavigationSession.Waypoint curWp = session.currentTarget();
        int activeLeg = curWp != null ? curWp.legIndex : -1;

        List<String> legNames = new ArrayList<>();
        List<Integer> legIndices = new ArrayList<>();
        int lastLeg = -999;
        for (int i = 0; i < count; i++) {
            NavigationSession.Waypoint w = session.waypointAt(i);
            if (w == null) continue;
            if (w.legIndex != lastLeg) {
                lastLeg = w.legIndex;
                String label = w.isMetro() ? (w.lineName != null && !w.lineName.isEmpty() ? w.lineName : "地铁") : "步行";
                legNames.add(label);
                legIndices.add(w.legIndex);
            }
        }
        if (legNames.isEmpty()) {
            return "路线进度: 第 " + Math.min(curIdx + 1, Math.max(1, count)) + "/" + Math.max(1, count) + " 节点";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < legNames.size(); i++) {
            if (i > 0) sb.append(" -> ");
            int li = legIndices.get(i);
            if (li == activeLeg) {
                sb.append("[").append(legNames.get(i)).append("]");
            } else {
                sb.append(legNames.get(i));
            }
        }
        return sb.toString();
    }

    private static double wrapDeg(double deg) {
        double d = deg % 360.0;
        if (d > 180.0) d -= 360.0;
        if (d <= -180.0) d += 360.0;
        return d;
    }

    private static int computeArrowIndex(Minecraft client, NavigationSession session, NavigationSession.Waypoint target) {
        double px = client.player.getX();
        double pz = client.player.getZ();
        NavigationSession.Waypoint aim = target;
        double dx = aim.x - px;
        double dz = aim.z - pz;
        double dist = Math.hypot(dx, dz);

        // Smooth look-ahead: when close to an intermediate walking waypoint, aim at the next
        // waypoint on the same walking leg instead of freezing or spinning around the corner.
        if (dist < 4.0 && !target.isMetro() && session != null) {
            int cur = session.currentIndex();
            if (cur >= 0 && cur + 1 < session.waypointCount()) {
                NavigationSession.Waypoint nextWp = session.waypointAt(cur + 1);
                if (nextWp != null && !nextWp.isMetro() && nextWp.legIndex == target.legIndex) {
                    double ndx = nextWp.x - px;
                    double ndz = nextWp.z - pz;
                    double ndist = Math.hypot(ndx, ndz);
                    if (ndist >= 1.0) {
                        aim = nextWp;
                        dx = ndx;
                        dz = ndz;
                        dist = ndist;
                    }
                }
            }
        }

        if (dist < 0.75) {
            return lastIdx >= 0 ? lastIdx : 4;
        }

        double playerYawRad = Math.toRadians(client.player.getYRot());
        double targetAngle = Math.atan2(-dx, dz);
        double relDeg = Math.toDegrees(Math.atan2(Math.sin(targetAngle - playerYawRad), Math.cos(targetAngle - playerYawRad)));

        int generation = session != null ? session.generation() : 0;
        int wpIdx = session != null ? session.currentIndex() : -1;
        boolean reset = (generation != lastGeneration) || (wpIdx != lastWaypointIdx) || (lastIdx < 0);
        long now = System.nanoTime();
        double dt = lastArrowNano == 0L ? (1.0 / 60.0) : Math.max(0.001, Math.min(0.1, (now - lastArrowNano) * 1.0e-9));
        lastArrowNano = now;

        if (reset) {
            lastGeneration = generation;
            lastWaypointIdx = wpIdx;
            lastRel = relDeg;
        } else {
            double delta = wrapDeg(relDeg - lastRel);
            if (Math.abs(delta) > 75.0) {
                lastRel = relDeg;
            } else {
                double alpha = 1.0 - Math.exp(-18.0 * dt);
                lastRel = wrapDeg(lastRel + delta * alpha);
            }
        }

        relDeg = lastRel;
        int idx = ((int) Math.floor((relDeg + 180.0 + 22.5) / 45.0)) % 8;
        if (idx < 0) idx += 8;
        if (reset) {
            lastIdx = idx;
        } else if (idx != lastIdx) {
            double sectorCenter = wrapDeg(lastIdx * 45.0 - 180.0);
            double angularDiff = Math.abs(wrapDeg(relDeg - sectorCenter));
            if (angularDiff > 22.5 + 6.0) {
                lastIdx = idx;
            } else {
                idx = lastIdx;
            }
        }
        return idx;
    }

    @SuppressWarnings("unused")
    private static String arrow(Minecraft client, NavigationSession.Waypoint target, int generation) {
        int idx = computeArrowIndex(client, NavigationSession.get(), target);
        return (idx >= 0 && idx < ARROWS.length) ? ARROWS[idx] : "-";
    }
}
