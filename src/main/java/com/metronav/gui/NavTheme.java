package com.metronav.gui;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Clean, Bright Real-World Navigation App Theme & Geometric Drawing Toolkit.
 * Zero emojis; all icons (arrows, train, compass, scale bar) are drawn with geometric rectangles.
 */
public final class NavTheme {
    // Bright, translucent frosted navigation glass palette (ARGB)
    public static final int BG_APP_BAR       = 0xD81E3A5F;
    public static final int BG_CARD          = 0xCC1E344E;
    public static final int BG_CARD_INNER    = 0xCC274466;
    public static final int BG_CARD_HOVER    = 0xE625456B;
    public static final int BG_GLASS_PILL    = 0xCC1E344E;
    public static final int SHADOW_COLOR     = 0x38000000;

    // Crisp bright borders & dividers
    public static final int BORDER_SUBTLE    = 0xAA60A5FA;
    public static final int BORDER_BRIGHT    = 0xFF38BDF8;
    public static final int DIVIDER          = 0x5593C5FD;

    // Real-world Highway & Transit Sign Colors
    public static final int SIGN_GREEN       = 0xFF059669;
    public static final int SIGN_GREEN_DARK  = 0xFF047857;
    public static final int SIGN_BLUE        = 0xFF2563EB;
    public static final int SIGN_AMBER       = 0xFFD97706;
    public static final int SIGN_RED         = 0xFFDC2626;

    // Accents
    public static final int ACCENT_CYAN      = 0xFF00E5FF;
    public static final int ACCENT_BLUE      = 0xFF38BDF8;
    public static final int ACCENT_EMERALD   = 0xFF34D399;
    public static final int ACCENT_AMBER     = 0xFFFBBF24;
    public static final int ACCENT_RED       = 0xFFF87171;
    public static final int WALK_COLOR       = 0xFF00E5FF;

    // High-brightness typography colors
    public static final int TEXT_PRIMARY     = 0xFFFFFFFF;
    public static final int TEXT_SECONDARY   = 0xFFE2E8F0;
    public static final int TEXT_MUTED       = 0xFFCBD5E1;
    public static final int TEXT_GREEN       = 0xFF4ADE80;
    public static final int TEXT_AMBER       = 0xFFFDE047;
    public static final int TEXT_DANGER      = 0xFFFCA5A5;

    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final String[] CARDINALS = {"南 S", "西南 SW", "西 W", "西北 NW", "北 N", "东北 NE", "东 E", "东南 SE"};

    private NavTheme() {}

    public static int opaque(int rgb) {
        return 0xFF000000 | (rgb & 0xFFFFFF);
    }

    public static int withAlpha(int rgb, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    public static int idealTextColor(int bgRgb) {
        int r = (bgRgb >>> 16) & 0xFF;
        int g = (bgRgb >>> 8) & 0xFF;
        int b = bgRgb & 0xFF;
        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
        return lum > 175.0 ? 0xFF0F172A : 0xFFFFFFFF;
    }

    /**
     * Draws a rounded navigation card with subtle drop shadow and crisp border.
     */
    public static void drawRoundedCard(GuiGraphics ctx, int x, int y, int w, int h, int bgColor, int borderColor) {
        if (w <= 4 || h <= 4) return;
        ctx.fill(x + 2, y + 2, x + w + 1, y + h + 2, SHADOW_COLOR);
        if ((borderColor >>> 24) != 0) {
            fillRoundedRect(ctx, x, y, w, h, borderColor);
            fillRoundedRect(ctx, x + 1, y + 1, w - 2, h - 2, bgColor);
        } else {
            fillRoundedRect(ctx, x, y, w, h, bgColor);
        }
    }

    /**
     * Fills a 2px corner-beveled rounded rectangle.
     */
    public static void fillRoundedRect(GuiGraphics ctx, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) return;
        if (w < 6 || h < 6) {
            ctx.fill(x, y, x + w, y + h, color);
            return;
        }
        ctx.fill(x + 2, y, x + w - 2, y + h, color);
        ctx.fill(x, y + 2, x + 2, y + h - 2, color);
        ctx.fill(x + w - 2, y + 2, x + w, y + h - 2, color);
        ctx.fill(x + 1, y + 1, x + 2, y + 2, color);
        ctx.fill(x + w - 2, y + 1, x + w - 1, y + 2, color);
        ctx.fill(x + 1, y + h - 2, x + 2, y + h - 1, color);
        ctx.fill(x + w - 2, y + h - 2, x + w - 1, y + h - 1, color);
    }

    /**
     * Draws a colored metro line or mode pill badge and returns its width.
     */
    public static int drawPillBadge(GuiGraphics ctx, Font font, String text, int x, int y, int rgbColor) {
        if (text == null || text.isEmpty()) return 0;
        int tw = font.width(text);
        int pw = tw + 10;
        int ph = 12;
        int fill = opaque(rgbColor == 0 ? 0x2563EB : rgbColor);
        ctx.fill(x + 1, y, x + pw - 1, y + ph, fill);
        ctx.fill(x, y + 1, x + pw, y + ph - 1, fill);
        ctx.fill(x + 1, y, x + pw - 1, y + 1, withAlpha(0xFFFFFF, 70));
        int textColor = idealTextColor(fill);
        boolean dropShadow = (textColor == 0xFFFFFFFF);
        ctx.drawString(font, text, x + 5, y + 2, textColor, dropShadow);
        return pw;
    }

    /**
     * Draws a navigation progress bar with a bright position indicator.
     */
    public static void drawProgressBar(GuiGraphics ctx, int x, int y, int w, int h, double progress, int accentRgb) {
        double p = Math.max(0.0, Math.min(1.0, progress));
        int trackColor = 0xFF16283E;
        int fillColor = opaque(accentRgb == 0 ? ACCENT_EMERALD : accentRgb);
        ctx.fill(x, y, x + w, y + h, trackColor);
        int fw = (int) Math.round(w * p);
        if (fw > 0) {
            ctx.fill(x, y, x + fw, y + h, fillColor);
            ctx.fill(x, y, x + fw, y + 1, withAlpha(0xFFFFFF, 100));
        }
        int px = x + Math.max(2, Math.min(w - 2, fw));
        ctx.fill(px - 2, y - 1, px + 2, y + h + 1, 0xFFFFFFFF);
    }

    /**
     * Draws pure geometric maneuver icons inside the sign box (no emojis/unicode symbols).
     */
    public static void drawManeuverIcon(GuiGraphics ctx, int cx, int cy, int dirIndex, int color) {
        int c = opaque(color);
        switch (dirIndex) {
            case 4: // Straight Ahead
                ctx.fill(cx - 2, cy - 5, cx + 2, cy + 8, c);
                for (int i = 0; i < 6; i++) {
                    ctx.fill(cx - i - 1, cy - 8 + i, cx + i + 1, cy - 7 + i, c);
                }
                break;
            case 2: // Turn Left
                ctx.fill(cx + 1, cy - 1, cx + 5, cy + 8, c);
                ctx.fill(cx - 5, cy - 3, cx + 5, cy + 1, c);
                for (int i = 0; i < 5; i++) {
                    ctx.fill(cx - 8 + i, cy - 1 - i, cx - 7 + i, cy + 1 + i, c);
                }
                break;
            case 6: // Turn Right
                ctx.fill(cx - 5, cy - 1, cx - 1, cy + 8, c);
                ctx.fill(cx - 5, cy - 3, cx + 5, cy + 1, c);
                for (int i = 0; i < 5; i++) {
                    ctx.fill(cx + 7 - i, cy - 1 - i, cx + 8 - i, cy + 1 + i, c);
                }
                break;
            case 3: // Slight Left
                ctx.fill(cx, cy + 1, cx + 4, cy + 8, c);
                for (int i = 0; i < 6; i++) {
                    ctx.fill(cx - 4 + i, cy - 4 + i, cx - 1 + i, cy - 1 + i, c);
                }
                ctx.fill(cx - 6, cy - 6, cx, cy - 4, c);
                ctx.fill(cx - 6, cy - 6, cx - 4, cy, c);
                break;
            case 5: // Slight Right
                ctx.fill(cx - 4, cy + 1, cx, cy + 8, c);
                for (int i = 0; i < 6; i++) {
                    ctx.fill(cx + 1 - i, cy - 4 + i, cx + 4 - i, cy - 1 + i, c);
                }
                ctx.fill(cx, cy - 6, cx + 6, cy - 4, c);
                ctx.fill(cx + 4, cy - 6, cx + 6, cy, c);
                break;
            case 0: // U-Turn / Alight Down
                ctx.fill(cx - 2, cy - 8, cx + 2, cy + 5, c);
                for (int i = 0; i < 6; i++) {
                    ctx.fill(cx - (5 - i) - 1, cy + 3 + i, cx + (5 - i) + 1, cy + 4 + i, c);
                }
                break;
            case 1: // Sharp Left
                ctx.fill(cx + 1, cy - 7, cx + 5, cy, c);
                for (int i = 0; i < 6; i++) {
                    ctx.fill(cx - 4 + i, cy + 4 - i, cx - 1 + i, cy + 7 - i, c);
                }
                ctx.fill(cx - 6, cy + 4, cx, cy + 6, c);
                ctx.fill(cx - 6, cy, cx - 4, cy + 6, c);
                break;
            case 7: // Sharp Right
                ctx.fill(cx - 5, cy - 7, cx - 1, cy, c);
                for (int i = 0; i < 6; i++) {
                    ctx.fill(cx + 1 - i, cy + 4 - i, cx + 4 - i, cy + 7 - i, c);
                }
                ctx.fill(cx, cy + 4, cx + 6, cy + 6, c);
                ctx.fill(cx + 4, cy, cx + 6, cy + 6, c);
                break;
            case 8: // Metro Train Front Icon
                ctx.fill(cx - 6, cy - 7, cx + 6, cy + 5, c);
                ctx.fill(cx - 5, cy - 8, cx + 5, cy - 7, c);
                ctx.fill(cx - 4, cy - 5, cx + 4, cy - 1, 0xFF1E3A5F);
                ctx.fill(cx - 4, cy + 1, cx - 2, cy + 3, 0xFFFDE047);
                ctx.fill(cx + 2, cy + 1, cx + 4, cy + 3, 0xFFFDE047);
                ctx.fill(cx - 7, cy + 6, cx + 7, cy + 7, c);
                ctx.fill(cx - 5, cy + 5, cx - 3, cy + 8, c);
                ctx.fill(cx + 3, cy + 5, cx + 5, cy + 8, c);
                break;
            case 9: // Arrived Checkmark
                for (int i = 0; i < 4; i++) {
                    ctx.fill(cx - 6 + i, cy + i, cx - 3 + i, cy + 2 + i, c);
                }
                for (int i = 0; i < 7; i++) {
                    ctx.fill(cx - 2 + i, cy + 3 - i, cx + 1 + i, cy + 5 - i, c);
                }
                break;
            case 10: // Off-Route Exclamation
                ctx.fill(cx - 2, cy - 7, cx + 2, cy + 2, c);
                ctx.fill(cx - 2, cy + 4, cx + 2, cy + 7, c);
                break;
            default:
                ctx.fill(cx - 3, cy - 3, cx + 3, cy + 3, c);
                break;
        }
    }

    /**
     * Draws a compass rose widget showing North and current player heading.
     */
    public static void drawCompassWidget(GuiGraphics ctx, Font font, int cx, int cy, int r, float playerYaw) {
        drawRoundedCard(ctx, cx - r, cy - r, r * 2, r * 2, BG_CARD, BORDER_SUBTLE);
        ctx.fill(cx, cy - r + 4, cx + 1, cy + r - 4, 0x4493C5FD);
        ctx.fill(cx - r + 4, cy, cx + r - 4, cy + 1, 0x4493C5FD);
        ctx.fill(cx - 1, cy - r + 7, cx + 2, cy, 0xFFEF4444);
        ctx.fill(cx - 1, cy, cx + 2, cy + r - 7, 0xFFE2E8F0);
        ctx.drawCenteredString(font, "N", cx + 1, cy - r + 2, 0xFFFCA5A5);

        double rad = Math.toRadians(playerYaw);
        double dx = -Math.sin(rad);
        double dz = Math.cos(rad);
        int hx = cx + (int) Math.round(dx * (r - 5));
        int hy = cy + (int) Math.round(dz * (r - 5));
        ctx.fill(hx - 2, hy - 2, hx + 2, hy + 2, ACCENT_CYAN);
    }

    /**
     * Draws a dynamic map scale bar based on zoom (pixels per meter).
     */
    public static void drawScaleBar(GuiGraphics ctx, Font font, int rightX, int bottomY, double zoom) {
        int[] steps = {10, 20, 50, 100, 200, 500, 1000, 2000, 5000};
        int chosenMeters = 100;
        for (int s : steps) {
            double px = s * zoom;
            if (px >= 36 && px <= 96) {
                chosenMeters = s;
                break;
            }
            if (px < 36) {
                chosenMeters = s;
            }
        }
        int barPx = Math.max(28, Math.min(100, (int) Math.round(chosenMeters * zoom)));
        String label = chosenMeters >= 1000 ? (chosenMeters / 1000) + " km" : chosenMeters + " m";
        String zoomStr = String.format(Locale.ROOT, "%.2fx", zoom);
        String fullText = label + " | " + zoomStr;
        int tw = font.width(fullText);
        int cardW = Math.max(barPx, tw) + 14;
        int cardH = 22;
        int x0 = rightX - cardW;
        int y0 = bottomY - cardH;

        drawRoundedCard(ctx, x0, y0, cardW, cardH, BG_GLASS_PILL, BORDER_SUBTLE);
        ctx.drawString(font, fullText, x0 + 7, y0 + 4, TEXT_PRIMARY);

        int bx0 = x0 + 7;
        int bx1 = bx0 + barPx;
        int by = y0 + 17;
        ctx.fill(bx0, by, bx1, by + 2, TEXT_PRIMARY);
        ctx.fill(bx0, by - 3, bx0 + 2, by + 2, TEXT_PRIMARY);
        ctx.fill(bx1 - 2, by - 3, bx1, by + 2, TEXT_PRIMARY);
    }

    public static String formatEtaClock(double remainingSeconds) {
        if (Double.isNaN(remainingSeconds) || remainingSeconds < 0) return "--:--";
        try {
            LocalTime eta = LocalTime.now().plusSeconds(Math.max(0L, Math.round(remainingSeconds)));
            return eta.format(CLOCK_FMT);
        } catch (Throwable t) {
            return "--:--";
        }
    }

    public static String cardinalHeading(float yaw) {
        double norm = ((yaw % 360.0) + 360.0) % 360.0;
        int idx = (int) Math.floor((norm + 22.5) / 45.0) % 8;
        return CARDINALS[idx];
    }

    public static String truncate(Font font, String text, int maxWidth) {
        if (text == null) return "";
        if (font.width(text) <= maxWidth) return text;
        String ellipsis = "...";
        int ew = font.width(ellipsis);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (font.width(sb.toString() + c) + ew > maxWidth) {
                break;
            }
            sb.append(c);
        }
        return sb.toString() + ellipsis;
    }
}
