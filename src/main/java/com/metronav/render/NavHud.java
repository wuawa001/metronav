package com.metronav.render;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import com.metronav.MtrBridge;
import com.metronav.MtrLiveTracker;
import com.metronav.gui.NavTheme;
import com.metronav.map.MapCache;
import com.metronav.nav.NavReadout;
import com.metronav.nav.NavText;
import com.metronav.nav.NavigationSession;
import com.metronav.nav.RoadGraph;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Upgraded Apple Maps / Amap style Frosted-Glass Navigation HUD (v21).
 * Features:
 * 1. Glossy 2-tone maneuver sign box with bold geometric arrow/train/check icons
 * 2. Colored capsule pill-badge transfer chain ([步行] > [1号线] > [2号线]) + sleek progress bar
 * 3. Dedicated floating "下一站 / 即将动作" sub-pill when approaching turns, transfers, or stations
 * 4. Compact ETA clock, live speedometer, compass heading, and [N] map keycap strip
 * Fully adaptive to Dark & Light frosted-glass themes via NavTheme.
 */
public final class NavHud {
    private static final String[] ARROWS = {"v", "/", "<", "\\", "^", "/", ">", "\\"};
    private static double lastRel = 0.0;
    private static int lastGeneration = -1;
    private static int lastWaypointIdx = -1;
    private static int lastIdx = -1;
    private static long lastArrowNano = 0L;

    private static double prevPlayerX = Double.NaN;
    private static double prevPlayerZ = Double.NaN;
    private static long prevSampleMs = 0L;
    private static double smoothSpeedMps = 0.0;
    private static RoadGraph.LaneInfo cachedLaneInfo = null;
    private static long lastLaneSampleMs = 0L;
    private static String cachedLiveText = null;
    private static int cachedLiveColor = 0;
    private static long cachedLiveStation = 0L;
    private static long lastLivePollMs = 0L;
    private static int cachedPidsGen = -1;
    private static int cachedPidsIdx = -1;
    private static NavigationSession.PidsView cachedPidsView = null;

    private static final class LegChip {
        final int legIndex;
        final String label;
        final int color;
        final boolean metro;

        LegChip(int legIndex, String label, int color, boolean metro) {
            this.legIndex = legIndex;
            this.label = label;
            this.color = color;
            this.metro = metro;
        }
    }

    private NavHud() {}

    /** Computes effective HUD scale clamped to viewport dimensions so small windows never clip (R8). */
    public static double computeEffectiveScale(double rawScale, int screenW, int screenH, int cardW, int totalH) {
        double scale = Math.max(0.65, Math.min(1.50, Double.isFinite(rawScale) ? rawScale : 1.0));
        if (screenW > 20 && cardW > 0) {
            double maxScaleW = Math.max(0.45, (screenW - 12.0) / cardW);
            scale = Math.min(scale, maxScaleW);
        }
        if (screenH > 20 && totalH > 0) {
            double maxScaleH = Math.max(0.45, (screenH - 12.0) / totalH);
            scale = Math.min(scale, maxScaleH);
        }
        return scale;
    }

    /**
     * Computes screen anchor (x, y) for the scaled HUD panel in the chosen corner (0=TL,1=TR,2=BL,3=BR) (R8/R15).
     * Lifts bottom-corner HUD above the centered vanilla hotbar (182x22px) whenever they would overlap.
     */
    public static int[] computeHudAnchor(int corner, double rawScale, int screenW, int screenH, int cardW, int totalH) {
        double scale = computeEffectiveScale(rawScale, screenW, screenH, cardW, totalH);
        int scaledW = (int) Math.round(cardW * scale);
        int scaledH = (int) Math.round(totalH * scale);
        int pad = Math.min(10, Math.max(4, Math.min(screenW, screenH) / 40));
        int maxAx = Math.max(pad, screenW - scaledW - pad);
        int ax = (corner == 1 || corner == 3) ? maxAx : Math.min(pad, maxAx);
        int bottomPad = pad;
        if (corner == 2 || corner == 3) {
            int hotbarLeft = (screenW - 192) / 2;
            int hotbarRight = hotbarLeft + 192;
            boolean overlapsHotbarX = (ax < hotbarRight) && (ax + scaledW > hotbarLeft);
            if (overlapsHotbarX && screenH >= scaledH + 38) {
                bottomPad = 30;
            }
        }
        int maxAy = Math.max(pad, screenH - scaledH - bottomPad);
        int ay = (corner == 2 || corner == 3) ? maxAy : Math.min(pad, maxAy);
        return new int[]{ax, ay};
    }

    public static void render(GuiGraphics ctx) {
        try {
            MapCache.get().backgroundTick(Minecraft.getInstance());
            NavigationSession session = NavigationSession.get();
            if (session == null || !session.isActive()) {
                prevPlayerX = Double.NaN;
                prevPlayerZ = Double.NaN;
                prevSampleMs = 0L;
                smoothSpeedMps = 0.0;
                cachedLiveText = null;
                cachedLiveStation = 0L;
                cachedPidsView = null;
                cachedPidsGen = -1;
                cachedPidsIdx = -1;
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
            NavigationSession.Waypoint aimTarget = target != null ? computeWalkAim(session, target, px, pz) : null;
            int dirIdx = aimTarget != null ? computeArrowIndex(client, session, target, aimTarget) : 4;
            if (dirIdx < 0 || dirIdx > 7) dirIdx = 4;

            int cardW = 268;
            int topCardH = 60;
            int stripH = 31;
            int botH = 21;

            // Pre-evaluate dynamic sub-cards so total HUD height is exact for bottom-corner anchoring
            String turnHint = (readout.state == NavReadout.State.STEP && target != null && !target.isMetro() && aimTarget == target)
                    ? upcomingWalkTurn(session, px, pz, yaw, dirIdx) : "";
            if (readout.state != NavReadout.State.ARRIVED && target != null && target.isDrive() && client.level != null) {
                long nowMs = System.currentTimeMillis();
                if (cachedLaneInfo == null || nowMs - lastLaneSampleMs >= 200L) {
                    RoadGraph.LaneInfo fresh = session.currentLaneInfo(client.level, px, py, pz);
                    if (fresh != null) {
                        cachedLaneInfo = fresh;
                    }
                    lastLaneSampleMs = nowMs;
                }
            } else {
                cachedLaneInfo = null;
            }
            boolean hasLane = cachedLaneInfo != null;
            if (!hasLane && readout.state == NavReadout.State.TRANSIT) {
                int gen = session.generation();
                int curIdx = session.currentIndex();
                if (cachedPidsGen != gen || cachedPidsIdx != curIdx) {
                    cachedPidsGen = gen;
                    cachedPidsIdx = curIdx;
                    cachedPidsView = session.buildPidsView();
                }
            } else {
                cachedPidsView = null;
                cachedPidsGen = -1;
                cachedPidsIdx = -1;
            }
            int pidsH = cachedPidsView != null ? (cachedPidsView.nextTxLabels.length > 0 ? 43 : 29) : 0;

            String cueTag = null;
            String cueText = null;
            int cueColor = NavTheme.ACCENT_CYAN;
            if (readout.state != NavReadout.State.ARRIVED) {
                // Poll MTR 4 live next-train arrival when approaching or waiting at a boarding station
                String liveCue = pollLiveArrivalCue(session, readout, target, px, py, pz);
                if (readout.hint != null && !readout.hint.isEmpty()) {
                    cueTag = I18n.tr("metronav.hud.cue_tip");
                    cueText = readout.hint;
                    cueColor = NavTheme.SIGN_AMBER;
                } else if (!turnHint.isEmpty()) {
                    cueTag = I18n.tr("metronav.hud.cue_turn");
                    cueText = turnHint;
                    cueColor = NavTheme.SIGN_AMBER;
                } else if (liveCue != null && !liveCue.isEmpty()) {
                    cueTag = I18n.tr("metronav.hud.cue_live_train");
                    cueText = liveCue;
                    cueColor = cachedLiveColor != 0 ? cachedLiveColor : NavTheme.SIGN_GREEN;
                } else if (readout.nextLabel != null && !readout.nextLabel.isEmpty()) {
                    cueTag = I18n.tr(readout.state == NavReadout.State.TRANSIT ? "metronav.hud.cue_next_station" : "metronav.hud.cue_next_step");
                    cueText = readout.nextLabel;
                    cueColor = readout.lineColor != 0 ? readout.lineColor : NavTheme.SIGN_BLUE;
                } else {
                    String transfer = session.upcomingTransfer();
                    if (transfer != null && !transfer.isEmpty()) {
                        cueTag = I18n.tr("metronav.hud.cue_transfer");
                        cueText = transfer;
                        cueColor = NavTheme.SIGN_BLUE;
                    }
                }
            }
            boolean hasCue = cueTag != null && cueText != null && !cueText.isEmpty();

            int totalH = topCardH + 4 + (hasLane ? 38 : (pidsH > 0 ? pidsH + 4 : 0)) + stripH + 4 + (hasCue ? 23 : 0) + botH;
            MetroNavConfig cfg = MetroNavConfig.get();
            int screenW = client.getWindow().getGuiScaledWidth();
            int screenH = client.getWindow().getGuiScaledHeight();
            float scale = (float) computeEffectiveScale(cfg.hudScale, screenW, screenH, cardW, totalH);
            int[] anchor = computeHudAnchor(cfg.hudCorner, scale, screenW, screenH, cardW, totalH);

            int x0 = 0;
            int y0 = 0;

            int signColor;
            int iconIndex;
            String boxSubLabel;
            double stepDist = aimTarget != null ? aimTarget.distanceTo(px, pz) : (target != null ? target.distanceTo(px, pz) : 0.0);

            if (readout.state == NavReadout.State.ARRIVED) {
                signColor = NavTheme.SIGN_GREEN;
                iconIndex = 9;
                boxSubLabel = I18n.tr("metronav.hud.arrived_box");
            } else if (readout.state == NavReadout.State.OFF_ROUTE) {
                signColor = NavTheme.SIGN_AMBER;
                iconIndex = dirIdx;
                boxSubLabel = shortDist(stepDist);
            } else if (readout.state == NavReadout.State.TRANSIT) {
                signColor = readout.lineColor != 0 ? NavTheme.opaque(readout.lineColor) : NavTheme.SIGN_BLUE;
                if (readout.transitAlight) {
                    iconIndex = 0;
                    boxSubLabel = I18n.tr("metronav.hud.alight_box");
                } else if (readout.transitStopsRemaining > 0) {
                    iconIndex = 8;
                    boxSubLabel = I18n.tr("metronav.hud.stops_left_box", readout.transitStopsRemaining);
                } else {
                    iconIndex = 8;
                    boxSubLabel = shortDist(stepDist);
                }
            } else {
                signColor = NavTheme.SIGN_GREEN;
                iconIndex = dirIdx;
                boxSubLabel = shortDist(stepDist);
            }

            final int fSignColor = signColor;
            final int fIconIndex = iconIndex;
            final int fDirIdx = dirIdx;
            final String fBoxSubLabel = boxSubLabel;
            final double fStepDist = stepDist;
            final boolean fHasLane = hasLane;
            final int fPidsH = pidsH;
            final boolean fHasCue = hasCue;
            final String fCueTag = cueTag;
            final String fCueText = cueText;
            final int fCueColor = cueColor;
            ctx.pose().pushPose();
            try {
                ctx.pose().translate(anchor[0], anchor[1], 0.0f);
                if (Math.abs(scale - 1.0f) > 0.001f) {
                    ctx.pose().scale(scale, scale, 1.0f);
                }
                ctx.drawManaged(() -> {
                // -----------------------------------------------------------------
                // 1. Top Turn-by-Turn / Transit Frosted-Glass Banner
                // -----------------------------------------------------------------
                int borderCol = readout.state == NavReadout.State.OFF_ROUTE ? NavTheme.SIGN_RED : NavTheme.borderBright();
                NavTheme.drawGlassPanel(ctx, x0, y0, cardW, topCardH, borderCol, fSignColor);

                // Left Glossy Maneuver Sign Tile (48 x 46)
                int boxX = x0 + 7;
                int boxY = y0 + 8;
                int boxW = 48;
                int boxH = 46;
                NavTheme.fillGlossyRoundedRect(ctx, boxX, boxY, boxW, boxH, fSignColor);

                int iconColor = NavTheme.idealTextColor(fSignColor);
                NavTheme.drawManeuverIcon(ctx, boxX + boxW / 2, boxY + 17, fIconIndex, iconColor);

                String trimmedSub = NavTheme.truncate(font, fBoxSubLabel, boxW - 4);
                int subW = font.width(trimmedSub);
                ctx.drawString(font, trimmedSub, boxX + (boxW - subW) / 2, boxY + 34, iconColor, iconColor == 0xFFFFFFFF);

                int textX = boxX + boxW + 9;
                int availW = cardW - (textX - x0) - 9;

                // Row 1: Line / Mode Pill Badge + Destination Header
                String badgeText;
                int badgeRgb;
                if (readout.state == NavReadout.State.OFF_ROUTE) {
                    badgeText = I18n.tr("metronav.hud.badge_off_route");
                    badgeRgb = NavTheme.SIGN_RED;
                } else if (readout.state == NavReadout.State.ARRIVED) {
                    badgeText = I18n.tr("metronav.hud.badge_arrived");
                    badgeRgb = NavTheme.SIGN_GREEN;
                } else if (!readout.lineName.isEmpty()) {
                    badgeText = readout.lineName;
                    badgeRgb = readout.lineColor != 0 ? readout.lineColor : 0x2563EB;
                } else {
                    badgeText = I18n.tr("metronav.hud.badge_walk");
                    badgeRgb = 0x0284C7;
                }
                int pillW = NavTheme.drawPillBadge(ctx, font, badgeText, textX, y0 + 8, badgeRgb);

                String headerStr = NavTheme.truncate(font, readout.header, availW - pillW - 6);
                NavTheme.drawText(ctx, font, headerStr, textX + pillW + 5, y0 + 10, NavTheme.textSecondary());

                // Row 2: Primary Action Instruction
                String mainInst = readout.instruction;
                if (readout.state == NavReadout.State.STEP && target != null && !target.isMetro() && fStepDist >= 1.5) {
                    mainInst = I18n.tr("metronav.turn." + fDirIdx) + " · " + mainInst;
                }
                String line2 = NavTheme.truncate(font, mainInst, availW);
                int instColor = readout.state == NavReadout.State.OFF_ROUTE ? NavTheme.textAmber()
                        : (readout.state == NavReadout.State.ARRIVED ? NavTheme.textGreen() : NavTheme.textPrimary());
                NavTheme.drawText(ctx, font, line2, textX, y0 + 26, instColor);

                // Row 3: Concise Remaining Distance / Arrival Status
                String subRow;
                int subRowCol;
                if (readout.state == NavReadout.State.ARRIVED) {
                    subRow = I18n.tr("metronav.hud.arrived_sub");
                    subRowCol = NavTheme.textGreen();
                } else {
                    subRow = I18n.tr("metronav.hud.remaining_dist", readout.distanceLabel)
                            + (readout.state == NavReadout.State.OFF_ROUTE ? I18n.tr("metronav.hud.rerouting_suffix") : "");
                    subRowCol = readout.state == NavReadout.State.OFF_ROUTE ? NavTheme.textAmber() : NavTheme.textMuted();
                }
                NavTheme.drawText(ctx, font, NavTheme.truncate(font, subRow, availW), textX, y0 + 42, subRowCol);

                // -----------------------------------------------------------------
                // 2. Lane-Level Guidance Bar (Driving) OR Dynamic Metro PIDS LCD Strip (Transit)
                // -----------------------------------------------------------------
                int nextY = y0 + topCardH + 4;
                if (fHasLane) {
                    int laneH = 34;
                    drawLaneGuidanceBar(ctx, font, cachedLaneInfo, x0, nextY, cardW, laneH);
                    nextY += laneH + 4;
                } else if (cachedPidsView != null && fPidsH > 0) {
                    drawMetroPidsStrip(ctx, font, cachedPidsView, x0, nextY, cardW, fPidsH);
                    nextY += fPidsH + 4;
                }

                // -----------------------------------------------------------------
                // 3. Middle Colored Transfer Pill-Badge Strip + Sleek Progress Bar
                // -----------------------------------------------------------------
                int stripY = nextY;
                NavTheme.drawGlassPanel(ctx, x0, stripY, cardW, stripH, NavTheme.borderSubtle(), 0);

                int pct = (int) Math.round(Math.max(0.0, Math.min(1.0, readout.progress)) * 100.0);
                String pctStr = pct + "%";
                int pctW = font.width(pctStr);
                NavTheme.drawText(ctx, font, pctStr, x0 + cardW - 8 - pctW, stripY + 7, NavTheme.textGreen());

                // Colored capsule pill badges for each leg
                drawLegPillChain(ctx, font, session, x0 + 8, stripY + 5, cardW - 22 - pctW);

                // Rounded glossy progress bar
                int accentCol = readout.lineColor != 0 ? readout.lineColor : NavTheme.ACCENT_EMERALD;
                NavTheme.drawProgressBar(ctx, x0 + 8, stripY + 22, cardW - 16, 4, readout.progress, accentCol);

                nextY = stripY + stripH + 4;

                // -----------------------------------------------------------------
                // 4. Dedicated "下一站 / 即将动作" Floating Sub-Pill (when relevant)
                // -----------------------------------------------------------------
                if (fHasCue) {
                    int cueH = 19;
                    NavTheme.drawGlassPanel(ctx, x0, nextY, cardW, cueH, NavTheme.borderSubtle(), 0);
                    int tagW = NavTheme.drawPillBadge(ctx, font, fCueTag, x0 + 6, nextY + 3, fCueColor);
                    NavTheme.drawText(ctx, font,
                            NavTheme.truncate(font, fCueText, cardW - tagW - 18),
                            x0 + 11 + tagW, nextY + 5, NavTheme.textPrimary());
                    nextY += cueH + 4;
                }

                // -----------------------------------------------------------------
                // 5. Bottom Telemetry, ETA Clock, Speedometer & [N] Map Keycap Bar
                // -----------------------------------------------------------------
                NavTheme.drawGlassPanel(ctx, x0, nextY, cardW, botH, NavTheme.borderSubtle(), 0);

                double remSec = readout.remSeconds;
                String etaClock = NavTheme.formatEtaClock(remSec);
                String etaText = readout.state == NavReadout.State.ARRIVED
                        ? I18n.tr("metronav.hud.eta_arrived")
                        : I18n.tr("metronav.hud.eta_line", etaClock, NavText.duration(remSec));
                NavTheme.drawText(ctx, font, etaText, x0 + 8, nextY + 7, NavTheme.textGreen());

                // Keycap pill [N] on far right
                String mapKey = I18n.tr("metronav.hud.map_key");
                int mkW = font.width(mapKey) + 8;
                int mkX = x0 + cardW - 6 - mkW;
                NavTheme.drawRoundedCard(ctx, mkX, nextY + 4, mkW, 13, NavTheme.bgCardInner(), NavTheme.borderSubtle());
                NavTheme.drawText(ctx, font, mapKey, mkX + 4, nextY + 7, NavTheme.textAccent());

                String speedStr = String.format(Locale.ROOT, "%.1fm/s", smoothSpeedMps);
                String compassStr = NavTheme.cardinalHeading(yaw);
                String midTele = speedStr + " · " + compassStr;
                int mtW = font.width(midTele);
                int teleX = mkX - 6 - mtW;
                if (teleX > x0 + 10 + font.width(etaText)) {
                    NavTheme.drawText(ctx, font, midTele, teleX, nextY + 7, NavTheme.textSecondary());
                }
                });
            } finally {
                ctx.pose().popPose();
            }

            // -----------------------------------------------------------------
            // 6. Top-Center Frosted-Glass Metro Arrival Alert Banner (Always Unscaled Top-Center)
            // -----------------------------------------------------------------
            if (session.hasActiveAlert()) {
                ctx.drawManaged(() -> drawArrivalAlertBanner(ctx, font, session, screenW));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String pollLiveArrivalCue(NavigationSession session, NavReadout readout,
                                             NavigationSession.Waypoint target, double px, double py, double pz) {
        if (!MtrBridge.available() || readout.state == NavReadout.State.OFF_ROUTE) {
            return null;
        }
        // Show next-train countdown when walking/driving to a boarding station or waiting on the platform
        boolean showLive = false;
        if (target != null && !target.isMetro()) {
            showLive = session.upcomingStationIndex() > session.currentIndex();
        } else if (readout.state == NavReadout.State.TRANSIT && target != null) {
            NavigationSession.TransitCue tc = readout.transitCue;
            showLive = tc != null && tc.phase == NavigationSession.TransitCue.Phase.RIDE
                    && smoothSpeedMps < 1.5 && target.distanceTo(px, pz) <= Math.max(60.0, target.radius * 1.5);
        }
        if (!showLive) {
            cachedLiveText = null;
            cachedLiveStation = 0L;
            return null;
        }
        long[] info = session.upcomingMetroBoardInfo();
        if (info == null || info[0] == 0L) {
            return null;
        }
        long sid = info[0];
        long rid = info[1];
        long now = System.currentTimeMillis();
        if (sid != cachedLiveStation || now - lastLivePollMs >= 500L) {
            cachedLiveStation = sid;
            lastLivePollMs = now;
            cachedLiveText = formatLiveArrivalFromMtr(sid, rid, session.upcomingMetroLineName());
        }
        return cachedLiveText;
    }

    /** Isolated helper so MtrLiveTracker is never loaded unless MtrBridge.available() is true. */
    private static String formatLiveArrivalFromMtr(long sid, long rid, String preferLine) {
        List<MtrLiveTracker.NextArrival> list = MtrLiveTracker.queryStationArrivals(sid, rid, preferLine, 1);
        if (list.isEmpty()) {
            cachedLiveColor = 0;
            return null;
        }
        MtrLiveTracker.NextArrival a = list.get(0);
        cachedLiveColor = a.routeColor != 0 ? NavTheme.opaque(a.routeColor) : NavTheme.SIGN_GREEN;
        String line = NavText.lineName(a.routeName);
        String plat = (a.platformName != null && !a.platformName.isEmpty())
                ? I18n.tr("metronav.live.platform_tag", a.platformName) : "";
        String eta = MtrLiveTracker.formatCountdown(a.etaSeconds, a.arrivingNow);
        return I18n.tr("metronav.live.hud_arrival", line, plat, eta);
    }

    /** 车厢动态 LCD 报站条（零每帧分配，仅消费缓存的 PidsView）。 */
    private static void drawMetroPidsStrip(
            GuiGraphics ctx, Font font, NavigationSession.PidsView pids,
            int x0, int y0, int cardW, int stripH) {
        NavTheme.drawGlassPanel(ctx, x0, y0, cardW, stripH, NavTheme.borderSubtle(), 0);
        int n = pids.stopNames.length;
        if (n < 2) {
            return;
        }
        int lineRgb = pids.lineColor != 0 ? NavTheme.opaque(pids.lineColor) : NavTheme.SIGN_BLUE;
        int passedCol = NavTheme.isLight() ? 0xFFB8C4D4 : 0xFF475569;
        int padX = 24;
        int trackLeft = x0 + padX;
        int trackRight = x0 + cardW - padX;
        int spanW = Math.max(20, trackRight - trackLeft);
        int lineY = y0 + 9;

        // 1. Track segments between stops (passed gray, active animated pulse, upcoming line color)
        for (int i = 0; i + 1 < n; i++) {
            int sx = trackLeft + (spanW * i) / (n - 1);
            int ex = trackLeft + (spanW * (i + 1)) / (n - 1);
            boolean isPassedSeg = (i + 1 < pids.nextSlot);
            boolean isActiveSeg = (i + 1 == pids.nextSlot);
            boolean isDashed = pids.hasHiddenMid && (i + 1 == n - 1);
            int segCol = isPassedSeg ? passedCol : lineRgb;
            if (isDashed) {
                for (int dx = sx; dx < ex; dx += 6) {
                    ctx.fill(dx, lineY - 1, Math.min(ex, dx + 3), lineY + 1, segCol);
                }
            } else {
                ctx.fill(sx, lineY - 1, ex, lineY + 1, segCol);
                if (isActiveSeg && ex - sx > 8) {
                    int segLen = ex - sx;
                    int pulseOff = (int) ((System.currentTimeMillis() / 35L) % segLen);
                    int px1 = sx + pulseOff;
                    ctx.fill(px1, lineY - 1, Math.min(ex, px1 + 6), lineY + 1, 0xFFFFFFFF);
                }
            }
        }

        // 2. Station nodes & concise labels
        int slotW = (cardW - 12) / n;
        boolean pulseOn = ((System.currentTimeMillis() / 420L) & 1L) == 0L;
        for (int i = 0; i < n; i++) {
            int cx = trackLeft + (spanW * i) / (n - 1);
            boolean isPassed = i < pids.nextSlot;
            boolean isNext = i == pids.nextSlot;
            boolean isTarget = i == pids.targetSlot;

            if (isNext) {
                int ringCol = isTarget ? (pids.targetIsTransfer ? NavTheme.SIGN_AMBER : NavTheme.SIGN_GREEN) : lineRgb;
                if (pulseOn) {
                    ctx.fill(cx - 5, lineY - 5, cx + 5, lineY + 5, (ringCol & 0x00FFFFFF) | 0x44000000);
                }
                ctx.fill(cx - 3, lineY - 3, cx + 3, lineY + 3, ringCol);
                ctx.fill(cx - 1, lineY - 1, cx + 1, lineY + 1, 0xFFFFFFFF);
            } else if (isTarget) {
                int tCol = pids.targetIsTransfer ? NavTheme.SIGN_AMBER : NavTheme.SIGN_GREEN;
                ctx.fill(cx - 3, lineY - 3, cx + 3, lineY + 3, tCol);
                ctx.fill(cx - 1, lineY - 1, cx + 1, lineY + 1, 0xFFFFFFFF);
            } else if (isPassed) {
                ctx.fill(cx - 2, lineY - 2, cx + 2, lineY + 2, passedCol);
            } else {
                ctx.fill(cx - 2, lineY - 2, cx + 2, lineY + 2, lineRgb);
                ctx.fill(cx - 1, lineY - 1, cx + 1, lineY + 1, NavTheme.isLight() ? 0xFFFFFFFF : 0xFF0F172A);
            }

            String label = NavTheme.truncate(font, pids.stopNames[i], Math.max(24, slotW - 4));
            int lw = font.width(label);
            int lx = Math.max(x0 + 5, Math.min(x0 + cardW - 5 - lw, cx - lw / 2));
            int textCol = isPassed ? NavTheme.textMuted()
                    : (isNext ? NavTheme.textPrimary()
                    : (isTarget ? (pids.targetIsTransfer ? NavTheme.textAmber() : NavTheme.textGreen()) : NavTheme.textSecondary()));
            NavTheme.drawText(ctx, font, label, lx, y0 + 16, textCol);
        }

        // 3. Optional bottom row: colored transfer line badges for the NEXT station
        if (pids.nextTxLabels.length > 0) {
            int ty = y0 + 28;
            String txPrefix = I18n.tr("metronav.hud.pids_transfer");
            NavTheme.drawText(ctx, font, txPrefix, x0 + 8, ty + 2, NavTheme.textMuted());
            int bx = x0 + 12 + font.width(txPrefix);
            int maxX = x0 + cardW - 6;
            for (int i = 0; i < pids.nextTxLabels.length; i++) {
                String lbl = pids.nextTxLabels[i];
                int bw = font.width(lbl) + 10;
                if (bx + bw > maxX) {
                    break;
                }
                int drawnW = NavTheme.drawPillBadge(ctx, font, lbl, bx, ty, pids.nextTxColors[i]);
                bx += drawnW + 3;
            }
        }
    }

    private static void drawArrivalAlertBanner(GuiGraphics ctx, Font font, NavigationSession session, int screenW) {
        String title = session.alertTitle();
        String sub = session.alertSub();
        if (title == null || title.isEmpty()) return;
        int tw = font.width(title);
        int sw = sub != null ? font.width(sub) : 0;
        int bw = Math.max(210, Math.min(340, Math.max(tw, sw) + 34));
        int bh = (sub != null && !sub.isEmpty()) ? 36 : 24;
        int bx = (screenW - bw) / 2;
        int by = 12;
        int accent = session.alertColor() != 0 ? session.alertColor() : NavTheme.SIGN_AMBER;
        NavTheme.drawGlassPanel(ctx, bx, by, bw, bh, NavTheme.borderBright(), accent);
        NavTheme.drawText(ctx, font, NavTheme.truncate(font, title, bw - 24), bx + 14, by + 6, NavTheme.textAmber());
        if (sub != null && !sub.isEmpty()) {
            NavTheme.drawText(ctx, font, NavTheme.truncate(font, sub, bw - 24), bx + 14, by + 20, NavTheme.textPrimary());
        }
    }

    private static int cachedChipsGen = -1;
    private static String cachedChipsLang = "";
    private static List<LegChip> cachedChips = java.util.Collections.emptyList();

    /** Renders colored rounded capsule pill badges for every leg in the active journey. */
    private static void drawLegPillChain(GuiGraphics ctx, Font font, NavigationSession session, int x, int y, int maxWidth) {
        int count = session.waypointCount();
        NavigationSession.Waypoint curWp = session.currentTarget();
        int activeLeg = curWp != null ? curWp.legIndex : -1;

        int gen = session.generation();
        String lang = I18n.activeLang();
        List<LegChip> chips;
        if (cachedChipsGen == gen && lang.equals(cachedChipsLang)) {
            chips = cachedChips;
        } else {
            chips = new ArrayList<>();
            int lastLeg = -999;
            for (int i = 0; i < count; i++) {
                NavigationSession.Waypoint w = session.waypointAt(i);
                if (w == null) continue;
                if (w.legIndex != lastLeg) {
                    lastLeg = w.legIndex;
                    boolean metro = w.isMetro();
                    boolean drive = w.isDrive();
                    String label = metro
                            ? (w.lineName != null && !w.lineName.isEmpty() ? w.lineName : I18n.tr("metronav.common.metro"))
                            : I18n.tr(drive ? "metronav.common.drive" : "metronav.common.walk");
                    int col = metro ? (w.lineColor != 0 ? w.lineColor : 0x2563EB) : (drive ? 0x10B981 : 0x0284C7);
                    chips.add(new LegChip(w.legIndex, label, col, metro));
                }
            }
            cachedChips = chips;
            cachedChipsGen = gen;
            cachedChipsLang = lang;
        }

        if (chips.isEmpty()) {
            int curIdx = session.currentIndex();
            NavTheme.drawText(ctx, font,
                    I18n.tr("metronav.hud.node_progress", Math.min(curIdx + 1, Math.max(1, count)), Math.max(1, count)),
                    x, y + 2, NavTheme.textSecondary());
            return;
        }

        // Start from active leg - 1 if there are many legs so current & upcoming legs stay visible
        int activePos = 0;
        for (int i = 0; i < chips.size(); i++) {
            if (chips.get(i).legIndex == activeLeg) {
                activePos = i;
                break;
            }
        }
        int startIdx = (chips.size() > 4 && activePos > 1) ? (activePos - 1) : 0;

        int curX = x;
        int rightLimit = x + maxWidth;
        for (int i = startIdx; i < chips.size(); i++) {
            LegChip chip = chips.get(i);
            if (i > startIdx) {
                if (curX + 10 > rightLimit) break;
                NavTheme.drawText(ctx, font, ">", curX + 1, y + 2, NavTheme.textMuted());
                curX += 8;
            }
            String shortLbl = NavTheme.truncate(font, chip.label, 52);
            int estW = font.width(shortLbl) + 10;
            if (curX + estW > rightLimit) {
                int remain = chips.size() - i;
                String more = "+" + remain;
                if (curX + font.width(more) + 8 <= rightLimit + 4) {
                    NavTheme.drawPillBadge(ctx, font, more, curX, y, 0x475569, false, 210);
                }
                break;
            }
            boolean isActive = (chip.legIndex == activeLeg);
            boolean isPassed = (activeLeg >= 0 && chip.legIndex < activeLeg);
            int alpha = isActive ? 255 : (isPassed ? 110 : 220);
            int drawnW = NavTheme.drawPillBadge(ctx, font, shortLbl, curX, y, chip.color, isActive, alpha);
            curX += drawnW + 2;
        }
    }

    /** 高德 / Apple Maps 风格车道级引导条：显示 1~4 车道箭头、推荐高亮车道与玩家当前车道标记。 */
    private static void drawLaneGuidanceBar(GuiGraphics ctx, Font font, RoadGraph.LaneInfo info,
                                            int x, int y, int w, int h) {
        int accent = info.inRecommendedLane ? NavTheme.SIGN_GREEN : NavTheme.SIGN_AMBER;
        NavTheme.drawGlassPanel(ctx, x, y, w, h, info.inRecommendedLane ? NavTheme.borderBright() : NavTheme.SIGN_AMBER, accent);

        int count = Math.max(1, Math.min(4, info.laneCount));
        int slotW = 22;
        int slotH = 22;
        int gap = 3;
        int sx = x + 8;
        int sy = y + 5;

        for (int i = 0; i < count; i++) {
            int lx = sx + i * (slotW + gap);
            boolean rec = (info.recommendedMask & (1 << i)) != 0;
            boolean cur = (i == info.currentLane);

            if (rec) {
                NavTheme.fillGlossyRoundedRect(ctx, lx, sy, slotW, slotH, NavTheme.SIGN_GREEN);
            } else {
                NavTheme.drawRoundedCard(ctx, lx, sy, slotW, slotH, NavTheme.bgCardInner(), NavTheme.borderSubtle());
            }

            // 车道间白色虚线分隔
            if (i > 0) {
                int divX = lx - 2;
                ctx.fill(divX, sy + 2, divX + 1, sy + 7, 0x77FFFFFF);
                ctx.fill(divX, sy + 11, divX + 1, sy + 16, 0x77FFFFFF);
            }

            int arrowCol = rec ? 0xFFFFFFFF : NavTheme.textMuted();
            drawLaneArrowGlyph(ctx, lx + slotW / 2, sy + slotH / 2, info.laneArrows[i], arrowCol);

            // 玩家当前所在车道底部青色/金色指示条
            if (cur) {
                int markerCol = rec ? 0xFF38BDF8 : 0xFFFBBF24;
                ctx.fill(lx + 3, sy + slotH + 2, lx + slotW - 3, sy + slotH + 4, markerCol);
                ctx.fill(lx + slotW / 2 - 1, sy + slotH + 1, lx + slotW / 2 + 1, sy + slotH + 2, markerCol);
            }
        }

        int textX = sx + count * (slotW + gap) + 6;
        int availW = x + w - textX - 7;
        if (availW > 24) {
            String topLbl = I18n.tr(
                    info.inRecommendedLane ? "metronav.hud.lane_status_ok" : "metronav.hud.lane_status_change",
                    info.currentLane + 1, count);
            NavTheme.drawText(ctx, font, NavTheme.truncate(font, topLbl, availW),
                    textX, y + 6, info.inRecommendedLane ? NavTheme.textGreen() : NavTheme.textAmber());
            NavTheme.drawText(ctx, font, NavTheme.truncate(font, info.hint, availW),
                    textX, y + 19, NavTheme.textPrimary());
        }
    }

    /** 几何绘制车道箭头组合（直行/左转/右转/直行+左/直行+右/掉头）。 */
    private static void drawLaneArrowGlyph(GuiGraphics ctx, int cx, int cy, int mask, int col) {
        boolean straight = (mask & RoadGraph.LaneInfo.ARROW_STRAIGHT) != 0;
        boolean left = (mask & RoadGraph.LaneInfo.ARROW_LEFT) != 0;
        boolean right = (mask & RoadGraph.LaneInfo.ARROW_RIGHT) != 0;
        boolean uturn = (mask & RoadGraph.LaneInfo.ARROW_UTURN) != 0;

        if (uturn) {
            ctx.fill(cx + 2, cy - 3, cx + 4, cy + 6, col);
            ctx.fill(cx - 3, cy - 5, cx + 4, cy - 3, col);
            ctx.fill(cx - 4, cy - 3, cx - 2, cy + 3, col);
            ctx.fill(cx - 6, cy + 1, cx, cy + 3, col);
            ctx.fill(cx - 5, cy + 3, cx - 1, cy + 4, col);
            ctx.fill(cx - 4, cy + 4, cx - 2, cy + 5, col);
            return;
        }
        // 主干竖线
        ctx.fill(cx - 1, cy - 1, cx + 1, cy + 7, col);
        if (straight || (!left && !right)) {
            ctx.fill(cx - 1, cy - 5, cx + 1, cy + 1, col);
            ctx.fill(cx - 3, cy - 3, cx + 3, cy - 1, col);
            ctx.fill(cx - 2, cy - 5, cx + 2, cy - 3, col);
            ctx.fill(cx - 1, cy - 6, cx + 1, cy - 5, col);
        }
        if (left) {
            ctx.fill(cx - 5, cy - 1, cx, cy + 1, col);
            ctx.fill(cx - 5, cy - 3, cx - 3, cy + 3, col);
            ctx.fill(cx - 6, cy - 2, cx - 5, cy + 2, col);
            ctx.fill(cx - 7, cy - 1, cx - 6, cy + 1, col);
        }
        if (right) {
            ctx.fill(cx, cy - 1, cx + 5, cy + 1, col);
            ctx.fill(cx + 3, cy - 3, cx + 5, cy + 3, col);
            ctx.fill(cx + 5, cy - 2, cx + 6, cy + 2, col);
            ctx.fill(cx + 6, cy - 1, cx + 7, cy + 1, col);
        }
    }

    private static void updateSpeed(double px, double pz) {
        long now = System.currentTimeMillis();
        if (!Double.isNaN(prevPlayerX) && prevSampleMs > 0L) {
            long dt = now - prevSampleMs;
            if (dt >= 100L && dt <= 2000L) {
                double dist = Math.hypot(px - prevPlayerX, pz - prevPlayerZ);
                double instMps = dist / (dt / 1000.0);
                // 瞬移 / 传送门跨图单帧位移过大时直接重置采样基准，避免 HUD 显示天文速度
                if (instMps > 120.0) {
                    smoothSpeedMps = 0.0;
                } else {
                    smoothSpeedMps = smoothSpeedMps * 0.65 + Math.min(80.0, instMps) * 0.35;
                    if (smoothSpeedMps < 0.05) smoothSpeedMps = 0.0;
                }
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

    private static String upcomingWalkTurn(NavigationSession session, double px, double pz,
                                           float playerYawDeg, int arrowIdx) {
        int cur = session.currentIndex();
        int count = session.waypointCount();
        if (cur < 0 || cur + 1 >= count) return "";
        NavigationSession.Waypoint wp1 = session.waypointAt(cur);
        NavigationSession.Waypoint wp2 = session.waypointAt(cur + 1);
        return computeWalkTurnCue(px, pz, playerYawDeg, arrowIdx, wp1, wp2);
    }

    /**
     * Computes the upcoming walk/drive turn cue while guaranteeing consistency with the HUD arrow:
     * only emits "ahead Xm turn left/right" when the arrow points straight ahead (idx 4),
     * wp1 is >= 5m away (above the 4m lookahead switch), the next leg segment is >= 4m (no micro-jog),
     * and the bend at wp1 is >= 40 degrees.
     */
    public static String computeWalkTurnCue(double px, double pz, float playerYawDeg, int arrowIdx,
                                            NavigationSession.Waypoint wp1, NavigationSession.Waypoint wp2) {
        if (wp1 == null || wp2 == null || wp1.isMetro() || wp2.isMetro()) return "";
        if (wp1.legIndex != wp2.legIndex) return "";
        // Arrow is not straight ahead: player must first turn toward wp1 per the arrow; never emit a conflicting cue.
        if (arrowIdx != 4) return "";
        double d1 = wp1.distanceTo(px, pz);
        if (d1 > 35.0 || d1 < 5.0) return "";
        double seg2 = Math.hypot(wp2.x - wp1.x, wp2.z - wp1.z);
        if (seg2 < 4.0) return "";
        double a1 = Math.atan2(-(wp1.x - px), wp1.z - pz);
        double rel1 = wrapDeg(Math.toDegrees(a1) - playerYawDeg);
        if (Math.abs(rel1) > 35.0) return "";
        double a2 = Math.atan2(-(wp2.x - wp1.x), wp2.z - wp1.z);
        double diff = Math.toDegrees(Math.atan2(Math.sin(a2 - a1), Math.cos(a2 - a1)));
        if (diff >= 40.0) {
            return I18n.tr("metronav.hud.turn_right_ahead", Math.round(d1));
        } else if (diff <= -40.0) {
            return I18n.tr("metronav.hud.turn_left_ahead", Math.round(d1));
        }
        return "";
    }

    /** Shared lookahead aim point so arrow direction, box distance, and turn text never disagree. */
    static NavigationSession.Waypoint computeWalkAim(NavigationSession session, NavigationSession.Waypoint target,
                                                     double px, double pz) {
        if (target == null) return null;
        double dist = Math.hypot(target.x - px, target.z - pz);
        if (dist < 4.0 && !target.isMetro() && session != null) {
            int cur = session.currentIndex();
            if (cur >= 0 && cur + 1 < session.waypointCount()) {
                NavigationSession.Waypoint nextWp = session.waypointAt(cur + 1);
                if (nextWp != null && !nextWp.isMetro() && nextWp.legIndex == target.legIndex) {
                    double ndist = Math.hypot(nextWp.x - px, nextWp.z - pz);
                    if (ndist >= 1.0) {
                        return nextWp;
                    }
                }
            }
        }
        return target;
    }

    private static double wrapDeg(double deg) {
        double d = deg % 360.0;
        if (d > 180.0) d -= 360.0;
        if (d <= -180.0) d += 360.0;
        return d;
    }

    /** Computes discrete 8-way arrow index (0=back..4=straight..5=front-right..3=front-left) from player yaw & target. */
    public static int computeRawArrowIndex(double px, double pz, float playerYawDeg, double tx, double tz) {
        double dx = tx - px;
        double dz = tz - pz;
        if (Math.hypot(dx, dz) < 0.75) return 4;
        double playerYawRad = Math.toRadians(playerYawDeg);
        double targetAngle = Math.atan2(-dx, dz);
        double relDeg = Math.toDegrees(Math.atan2(Math.sin(targetAngle - playerYawRad), Math.cos(targetAngle - playerYawRad)));
        int idx = ((int) Math.floor((relDeg + 180.0 + 22.5) / 45.0)) % 8;
        if (idx < 0) idx += 8;
        return idx;
    }

    private static int computeArrowIndex(Minecraft client, NavigationSession session, NavigationSession.Waypoint target) {
        double px = client.player.getX();
        double pz = client.player.getZ();
        return computeArrowIndex(client, session, target, computeWalkAim(session, target, px, pz));
    }

    private static int computeArrowIndex(Minecraft client, NavigationSession session,
                                         NavigationSession.Waypoint target, NavigationSession.Waypoint aim) {
        double px = client.player.getX();
        double pz = client.player.getZ();
        if (aim == null) aim = target;
        double dx = aim.x - px;
        double dz = aim.z - pz;
        double dist = Math.hypot(dx, dz);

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
