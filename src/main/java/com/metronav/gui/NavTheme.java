package com.metronav.gui;

import com.metronav.I18n;
import com.metronav.MetroNavConfig;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

/**
 * Shared visual theme & glassmorphic drawing primitives for MetroNav v21
 * (Apple Maps / Amap inspired dual Dark/Light frosted-glass design system).
 * Pure geometric icons & crisp rounded cards — zero emoji glyphs.
 */
public final class NavTheme {
    // Legacy dark-palette constants kept for binary/source compatibility
    public static final int BG_APP_BAR = 0xE60B1220;
    public static final int BG_CARD = 0xD90F172A;
    public static final int BG_CARD_INNER = 0xCC1E293B;
    public static final int BG_CARD_HOVER = 0xEE1E293B;
    public static final int BG_GLASS_PILL = 0xD90B1220;
    public static final int BORDER_SUBTLE = 0xFF334155;
    public static final int BORDER_BRIGHT = 0xFF38BDF8;
    public static final int DIVIDER = 0x66475569;

    public static final int SIGN_GREEN = 0xFF10B981;
    public static final int SIGN_BLUE = 0xFF2563EB;
    public static final int SIGN_AMBER = 0xFFF59E0B;
    public static final int SIGN_RED = 0xFFEF4444;
    public static final int ACCENT_CYAN = 0xFF38BDF8;
    public static final int ACCENT_EMERALD = 0xFF10B981;

    public static final int TEXT_PRIMARY = 0xFFF8FAFC;
    public static final int TEXT_SECONDARY = 0xFFCBD5E1;
    public static final int TEXT_MUTED = 0xFF94A3B8;
    public static final int TEXT_GREEN = 0xFF34D399;
    public static final int TEXT_AMBER = 0xFFFBBF24;
    public static final int TEXT_DANGER = 0xFFF87171;

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private NavTheme() {}

    // -------------------------------------------------------------------------
    // Dynamic Dual-Theme State & Accessors (Dark Frosted Glass vs Light Frosted Glass)
    // -------------------------------------------------------------------------

    public static boolean isLight() {
        MetroNavConfig cfg = MetroNavConfig.get();
        return cfg != null && cfg.lightTheme;
    }

    public static void toggleTheme() {
        MetroNavConfig cfg = MetroNavConfig.get();
        if (cfg != null) {
            cfg.lightTheme = !cfg.lightTheme;
            MetroNavConfig.save();
        }
    }

    public static int bgGlassTop() {
        return isLight() ? 0xEEF8FAFC : 0xE2131E31;
    }

    public static int bgGlassBottom() {
        return isLight() ? 0xF2E9EFF6 : 0xEC0B1220;
    }

    public static int bgCard() {
        return isLight() ? 0xF0F4F7FB : 0xE60F172A;
    }

    public static int bgCardInner() {
        return isLight() ? 0xE6E4ECF5 : 0xCC18253A;
    }

    public static int bgCardHover() {
        return isLight() ? 0xF5DBEAFE : 0xEE1E324F;
    }

    public static int bgAppBar() {
        return isLight() ? 0xF2EFF4FA : 0xEA09101C;
    }

    public static int bgGlassPill() {
        return isLight() ? 0xEEF8FAFC : 0xDF0C1524;
    }

    public static int bgInput() {
        return isLight() ? 0xF7FFFFFF : 0xE60B1322;
    }

    public static int bgButton() {
        return isLight() ? 0xEEF8FAFC : 0xDC152236;
    }

    public static int bgButtonHover() {
        return isLight() ? 0xF6E0F2FE : 0xEE223756;
    }

    public static int borderSubtle() {
        return isLight() ? 0x99B6C4D8 : 0x6294A3B8;
    }

    public static int borderBright() {
        return isLight() ? 0xCC2563EB : 0x9938BDF8;
    }

    public static int specularTop() {
        return isLight() ? 0xCCFFFFFF : 0x2EFFFFFF;
    }

    public static int divider() {
        return isLight() ? 0x6694A3B8 : 0x3D94A3B8;
    }

    public static int shadowOuter() {
        return isLight() ? 0x1E0F172A : 0x32000000;
    }

    public static int shadowInner() {
        return isLight() ? 0x340F172A : 0x58000000;
    }

    public static int textPrimary() {
        return isLight() ? 0xFF0F172A : 0xFFF8FAFC;
    }

    public static int textSecondary() {
        return isLight() ? 0xFF334155 : 0xFFCBD5E1;
    }

    public static int textMuted() {
        return isLight() ? 0xFF64748B : 0xFF8AA0BC;
    }

    public static int textGreen() {
        return isLight() ? 0xFF059669 : 0xFF34D399;
    }

    public static int textAmber() {
        return isLight() ? 0xFFD97706 : 0xFFFBBF24;
    }

    public static int textDanger() {
        return isLight() ? 0xFFDC2626 : 0xFFF87171;
    }

    public static int textAccent() {
        return isLight() ? 0xFF0284C7 : 0xFF38BDF8;
    }

    public static int mapBackdrop() {
        return isLight() ? 0xFFE6EDF5 : 0xFF131D2B;
    }

    public static int gridColor() {
        return isLight() ? 0x2A64748B : 0x2293C5FD;
    }

    public static int screenBackdropTop() {
        return isLight() ? 0xD2E8F0F8 : 0xCC070D19;
    }

    public static int screenBackdropBottom() {
        return isLight() ? 0xDCDCE6F2 : 0xD80F172A;
    }

    // -------------------------------------------------------------------------
    // Color & Typography Utilities
    // -------------------------------------------------------------------------

    public static int opaque(int rgb) {
        return 0xFF000000 | (rgb & 0xFFFFFF);
    }

    public static int withAlpha(int rgb, int alpha) {
        return ((alpha & 0xFF) << 24) | (rgb & 0xFFFFFF);
    }

    public static int darken(int argb, float factor) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.max(0, Math.min(255, Math.round(((argb >>> 16) & 0xFF) * factor)));
        int g = Math.max(0, Math.min(255, Math.round(((argb >>> 8) & 0xFF) * factor)));
        int b = Math.max(0, Math.min(255, Math.round((argb & 0xFF) * factor)));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    public static int lighten(int argb, float amount) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, Math.round(((argb >>> 16) & 0xFF) + (255 - ((argb >>> 16) & 0xFF)) * amount));
        int g = Math.min(255, Math.round(((argb >>> 8) & 0xFF) + (255 - ((argb >>> 8) & 0xFF)) * amount));
        int b = Math.min(255, Math.round((argb & 0xFF) + (255 - (argb & 0xFF)) * amount));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Returns crisp black or white text color depending on background luminance. */
    public static int idealTextColor(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
        return lum > 164.0 ? 0xFF0F172A : 0xFFFFFFFF;
    }

    /** Theme-aware string renderer: clean ink without muddy drop shadow in Light Mode. */
    public static void drawText(GuiGraphics ctx, Font font, String text, int x, int y, int color) {
        if (text == null || text.isEmpty()) return;
        ctx.drawString(font, text, x, y, color, !isLight());
    }

    public static void drawCenteredText(GuiGraphics ctx, Font font, String text, int cx, int y, int color) {
        if (text == null || text.isEmpty()) return;
        int w = font.width(text);
        ctx.drawString(font, text, cx - w / 2, y, color, !isLight());
    }

    public static void drawTextOnColor(GuiGraphics ctx, Font font, String text, int x, int y, int bgRgb) {
        if (text == null || text.isEmpty()) return;
        int fg = idealTextColor(bgRgb);
        ctx.drawString(font, text, x, y, fg, fg == 0xFFFFFFFF);
    }

    public static String truncate(Font font, String s, int maxWidth) {
        if (s == null) return "";
        if (maxWidth <= 8) return "";
        if (font.width(s) <= maxWidth) return s;
        String ellipsis = "...";
        int avail = Math.max(0, maxWidth - font.width(ellipsis));
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (font.width(s.substring(0, mid)) <= avail) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return s.substring(0, lo) + ellipsis;
    }

    // -------------------------------------------------------------------------
    // Glassmorphism Surfaces & Rounded Cards
    // -------------------------------------------------------------------------

    /** Draws a soft 2-step rounded drop shadow behind floating surfaces. */
    public static void drawDropShadow(GuiGraphics ctx, int x, int y, int w, int h) {
        if (w < 6 || h < 6) return;
        int outer = shadowOuter();
        int inner = shadowInner();
        ctx.fill(x + 3, y + h, x + w - 1, y + h + 3, outer);
        ctx.fill(x + 2, y + h, x + w - 2, y + h + 2, inner);
        ctx.fill(x + w, y + 3, x + w + 2, y + h - 1, outer);
    }

    /** Draws a crisp Apple Maps / Amap style frosted-glass floating panel with vertical sheen and specular highlight. */
    public static void drawGlassPanel(GuiGraphics ctx, int x, int y, int w, int h) {
        drawGlassPanel(ctx, x, y, w, h, borderSubtle(), 0);
    }

    public static void drawGlassPanel(GuiGraphics ctx, int x, int y, int w, int h, int borderColor, int accentTopRgb) {
        if (w < 6 || h < 6) return;
        drawDropShadow(ctx, x, y, w, h);

        int topCol = bgGlassTop();
        int botCol = bgGlassBottom();
        // Rounded silhouette (3px corner bevel)
        ctx.fill(x + 3, y, x + w - 3, y + 1, topCol);
        ctx.fill(x + 2, y + 1, x + w - 2, y + 2, topCol);
        ctx.fill(x + 1, y + 2, x + w - 1, y + 3, topCol);
        if (h > 6) {
            ctx.fillGradient(x, y + 3, x + w, y + h - 3, topCol, botCol);
        } else {
            ctx.fill(x, y + 2, x + w, y + h - 2, topCol);
        }
        ctx.fill(x + 1, y + h - 3, x + w - 1, y + h - 2, botCol);
        ctx.fill(x + 2, y + h - 2, x + w - 2, y + h - 1, botCol);
        ctx.fill(x + 3, y + h - 1, x + w - 3, y + h, botCol);

        // Top specular glass highlight
        ctx.fill(x + 3, y + 1, x + w - 3, y + 2, specularTop());

        // Crisp 1px rounded border
        if (borderColor != 0) {
            ctx.fill(x + 3, y, x + w - 3, y + 1, borderColor);
            ctx.fill(x + 3, y + h - 1, x + w - 3, y + h, borderColor);
            ctx.fill(x, y + 3, x + 1, y + h - 3, borderColor);
            ctx.fill(x + w - 1, y + 3, x + w, y + h - 3, borderColor);
            // Corner steps
            ctx.fill(x + 1, y + 1, x + 3, y + 2, borderColor);
            ctx.fill(x + 1, y + 2, x + 2, y + 3, borderColor);
            ctx.fill(x + w - 3, y + 1, x + w - 1, y + 2, borderColor);
            ctx.fill(x + w - 2, y + 2, x + w - 1, y + 3, borderColor);
            ctx.fill(x + 1, y + h - 2, x + 3, y + h - 1, borderColor);
            ctx.fill(x + 1, y + h - 3, x + 2, y + h - 2, borderColor);
            ctx.fill(x + w - 3, y + h - 2, x + w - 1, y + h - 1, borderColor);
            ctx.fill(x + w - 2, y + h - 3, x + w - 1, y + h - 2, borderColor);
        }

        // Optional vibrant top accent bar
        if (accentTopRgb != 0 && h >= 10) {
            int ac = opaque(accentTopRgb);
            ctx.fill(x + 3, y + 1, x + w - 3, y + 3, ac);
            ctx.fill(x + 2, y + 2, x + w - 2, y + 3, ac);
        }
    }

    /** Draws a solid rounded card (used for inner cards, pills, and backwards compatibility). */
    public static void drawRoundedCard(GuiGraphics ctx, int x, int y, int w, int h, int bgColor, int borderColor) {
        if (w < 4 || h < 4) return;
        ctx.fill(x + 2, y, x + w - 2, y + h, bgColor);
        ctx.fill(x + 1, y + 1, x + w - 1, y + h - 1, bgColor);
        ctx.fill(x, y + 2, x + w, y + h - 2, bgColor);
        if (borderColor != 0) {
            ctx.fill(x + 2, y, x + w - 2, y + 1, borderColor);
            ctx.fill(x + 2, y + h - 1, x + w - 2, y + h, borderColor);
            ctx.fill(x, y + 2, x + 1, y + h - 2, borderColor);
            ctx.fill(x + w - 1, y + 2, x + w, y + h - 2, borderColor);
            ctx.fill(x + 1, y + 1, x + 2, y + 2, borderColor);
            ctx.fill(x + w - 2, y + 1, x + w - 1, y + 2, borderColor);
            ctx.fill(x + 1, y + h - 2, x + 2, y + h - 1, borderColor);
            ctx.fill(x + w - 2, y + h - 2, x + w - 1, y + h - 1, borderColor);
        }
    }

    /** Draws a solid rounded rectangle without border. */
    public static void fillRoundedRect(GuiGraphics ctx, int x, int y, int w, int h, int color) {
        if (w < 4 || h < 4) {
            ctx.fill(x, y, x + w, y + h, color);
            return;
        }
        ctx.fill(x + 2, y, x + w - 2, y + h, color);
        ctx.fill(x + 1, y + 1, x + w - 1, y + h - 1, color);
        ctx.fill(x, y + 2, x + w, y + h - 2, color);
    }

    /** Draws a glossy vertical gradient rounded rectangle (for maneuver tiles & active buttons). */
    public static void fillGlossyRoundedRect(GuiGraphics ctx, int x, int y, int w, int h, int rgbColor) {
        if (w < 4 || h < 4) return;
        int base = opaque(rgbColor);
        int top = lighten(base, 0.14f);
        int bot = darken(base, 0.84f);
        ctx.fill(x + 2, y, x + w - 2, y + 1, top);
        ctx.fill(x + 1, y + 1, x + w - 1, y + 2, top);
        ctx.fillGradient(x, y + 2, x + w, y + h - 2, top, bot);
        ctx.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, bot);
        ctx.fill(x + 2, y + h - 1, x + w - 2, y + h, bot);
        // Subtle specular top lip
        ctx.fill(x + 2, y + 1, x + w - 2, y + 2, withAlpha(0xFFFFFF, 85));
    }

    /** Draws a sleek interactive glassmorphic pill button (replaces vanilla gray buttons). */
    public static void drawGlassButton(
            GuiGraphics ctx, Font font, int x, int y, int w, int h,
            String label, boolean hovered, boolean active, int accentRgb
    ) {
        if (active) {
            int ac = accentRgb != 0 ? accentRgb : SIGN_BLUE;
            fillGlossyRoundedRect(ctx, x, y, w, h, hovered ? lighten(opaque(ac), 0.12f) : ac);
            int bc = lighten(opaque(ac), 0.35f);
            ctx.fill(x + 2, y, x + w - 2, y + 1, bc);
            ctx.fill(x + 2, y + h - 1, x + w - 2, y + h, darken(opaque(ac), 0.72f));
            if (label != null && !label.isEmpty()) {
                int tw = font.width(label);
                drawTextOnColor(ctx, font, label, x + (w - tw) / 2, y + (h - 8) / 2, ac);
            }
        } else {
            int bg = hovered ? bgButtonHover() : bgButton();
            int bc = hovered ? borderBright() : borderSubtle();
            drawRoundedCard(ctx, x, y, w, h, bg, bc);
            ctx.fill(x + 2, y + 1, x + w - 2, y + 2, specularTop());
            if (label != null && !label.isEmpty()) {
                int tw = font.width(label);
                drawText(ctx, font, label, x + (w - tw) / 2, y + (h - 8) / 2,
                        hovered ? textPrimary() : textSecondary());
            }
        }
    }

    /** Draws a rounded line pill badge and returns its total pixel width. */
    public static int drawPillBadge(GuiGraphics ctx, Font font, String text, int x, int y, int rgbColor) {
        return drawPillBadge(ctx, font, text, x, y, rgbColor, false, 255);
    }

    public static int drawPillBadge(
            GuiGraphics ctx, Font font, String text, int x, int y, int rgbColor,
            boolean highlighted, int alpha
    ) {
        if (text == null) text = "";
        int tw = font.width(text);
        int pw = tw + 10;
        int ph = 12;
        int bg = withAlpha(rgbColor, alpha);
        if (highlighted) {
            // Outer glow ring for active leg / active line
            fillRoundedRect(ctx, x - 1, y - 1, pw + 2, ph + 2, isLight() ? 0xFF0F172A : 0xFFFFFFFF);
        }
        fillRoundedRect(ctx, x, y, pw, ph, bg);
        if (alpha >= 200) {
            ctx.fill(x + 2, y + 1, x + pw - 2, y + 2, withAlpha(0xFFFFFF, 55));
        }
        int fg = idealTextColor(rgbColor);
        if (alpha < 180) {
            fg = withAlpha(fg, Math.max(130, alpha));
        }
        ctx.drawString(font, text, x + 5, y + 2, fg, fg == 0xFFFFFFFF && alpha >= 200);
        return pw;
    }

    /** Draws a sleek rounded progress bar with glossy fill and glowing thumb indicator. */
    public static void drawProgressBar(GuiGraphics ctx, int x, int y, int w, int h, double progress, int accentRgb) {
        if (w < 4 || h < 2) return;
        double p = Math.max(0.0, Math.min(1.0, progress));
        int trackCol = isLight() ? 0xFFCBD5E1 : 0xFF1E293B;
        if (h >= 4) {
            fillRoundedRect(ctx, x, y, w, h, trackCol);
        } else {
            ctx.fill(x, y, x + w, y + h, trackCol);
        }
        int fillW = (int) Math.round(w * p);
        if (fillW > 0) {
            int col = opaque(accentRgb == 0 ? ACCENT_EMERALD : accentRgb);
            int topCol = lighten(col, 0.2f);
            if (fillW >= 4 && h >= 4) {
                fillRoundedRect(ctx, x, y, fillW, h, col);
                ctx.fill(x + 2, y, x + fillW - 2, y + 1, topCol);
            } else {
                ctx.fill(x, y, x + fillW, y + h, col);
            }
            // Subtle progress head dot
            int dotX = Math.max(x + 1, Math.min(x + w - 2, x + fillW - 1));
            int midY = y + h / 2;
            ctx.fill(dotX - 1, midY - 2, dotX + 2, midY + 2, withAlpha(0xFFFFFF, 210));
        }
    }

    // -------------------------------------------------------------------------
    // Crisp Pure-Geometric UI Icons (Zero Emojis)
    // -------------------------------------------------------------------------

    /** Magnifying glass search icon centered at (cx, cy). */
    public static void drawIconMagnifier(GuiGraphics ctx, int cx, int cy, int col) {
        // Circle ring (radius 3)
        ctx.fill(cx - 2, cy - 4, cx + 1, cy - 3, col);
        ctx.fill(cx - 2, cy + 1, cx + 1, cy + 2, col);
        ctx.fill(cx - 4, cy - 2, cx - 3, cy + 1, col);
        ctx.fill(cx + 1, cy - 2, cx + 2, cy + 1, col);
        ctx.fill(cx - 3, cy - 3, cx - 2, cy - 2, col);
        ctx.fill(cx, cy - 3, cx + 1, cy - 2, col);
        ctx.fill(cx - 3, cy, cx - 2, cy + 1, col);
        ctx.fill(cx, cy, cx + 1, cy + 1, col);
        // Handle diagonal
        ctx.fill(cx + 1, cy + 1, cx + 3, cy + 3, col);
        ctx.fill(cx + 2, cy + 2, cx + 4, cy + 4, col);
        ctx.fill(cx + 3, cy + 3, cx + 5, cy + 5, col);
    }

    public static void drawIconPlus(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 4, cy - 1, cx + 5, cy + 1, col);
        ctx.fill(cx - 1, cy - 4, cx + 1, cy + 5, col);
    }

    public static void drawIconMinus(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 4, cy - 1, cx + 5, cy + 1, col);
    }

    /** GPS crosshair target icon centered at (cx, cy). */
    public static void drawIconLocate(GuiGraphics ctx, int cx, int cy, int col) {
        // Outer ring
        ctx.fill(cx - 2, cy - 4, cx + 3, cy - 3, col);
        ctx.fill(cx - 2, cy + 4, cx + 3, cy + 5, col);
        ctx.fill(cx - 4, cy - 2, cx - 3, cy + 3, col);
        ctx.fill(cx + 4, cy - 2, cx + 5, cy + 3, col);
        ctx.fill(cx - 3, cy - 3, cx - 2, cy - 2, col);
        ctx.fill(cx + 3, cy - 3, cx + 4, cy - 2, col);
        ctx.fill(cx - 3, cy + 3, cx - 2, cy + 4, col);
        ctx.fill(cx + 3, cy + 3, cx + 4, cy + 4, col);
        // 4 ticks
        ctx.fill(cx, cy - 6, cx + 1, cy - 4, col);
        ctx.fill(cx, cy + 5, cx + 1, cy + 7, col);
        ctx.fill(cx - 6, cy, cx - 4, cy + 1, col);
        ctx.fill(cx + 5, cy, cx + 7, cy + 1, col);
        // Center dot
        ctx.fill(cx - 1, cy - 1, cx + 2, cy + 2, col);
    }

    /** Fit-overview 4 corner brackets icon centered at (cx, cy). */
    public static void drawIconOverview(GuiGraphics ctx, int cx, int cy, int col) {
        // Top-left
        ctx.fill(cx - 5, cy - 5, cx - 1, cy - 4, col);
        ctx.fill(cx - 5, cy - 5, cx - 4, cy - 1, col);
        // Top-right
        ctx.fill(cx + 2, cy - 5, cx + 6, cy - 4, col);
        ctx.fill(cx + 5, cy - 5, cx + 6, cy - 1, col);
        // Bottom-left
        ctx.fill(cx - 5, cy + 5, cx - 1, cy + 6, col);
        ctx.fill(cx - 5, cy + 2, cx - 4, cy + 6, col);
        // Bottom-right
        ctx.fill(cx + 2, cy + 5, cx + 6, cy + 6, col);
        ctx.fill(cx + 5, cy + 2, cx + 6, cy + 6, col);
        // Inner square
        ctx.fill(cx - 1, cy - 1, cx + 2, cy + 2, col);
    }

    /** Sun (when dark -> switch to light) or Crescent Moon (when light -> switch to dark). */
    public static void drawIconTheme(GuiGraphics ctx, int cx, int cy, boolean currentlyLight, int col) {
        if (!currentlyLight) {
            // Sun icon
            ctx.fill(cx - 2, cy - 2, cx + 3, cy + 3, col);
            ctx.fill(cx, cy - 5, cx + 1, cy - 3, col);
            ctx.fill(cx, cy + 4, cx + 1, cy + 6, col);
            ctx.fill(cx - 5, cy, cx - 3, cy + 1, col);
            ctx.fill(cx + 4, cy, cx + 6, cy + 1, col);
            ctx.fill(cx - 4, cy - 4, cx - 3, cy - 3, col);
            ctx.fill(cx + 4, cy - 4, cx + 5, cy - 3, col);
            ctx.fill(cx - 4, cy + 4, cx - 3, cy + 5, col);
            ctx.fill(cx + 4, cy + 4, cx + 5, cy + 5, col);
        } else {
            // Crescent moon icon
            ctx.fill(cx - 2, cy - 4, cx + 2, cy - 3, col);
            ctx.fill(cx - 4, cy - 3, cx, cy - 2, col);
            ctx.fill(cx - 4, cy - 2, cx - 1, cy + 2, col);
            ctx.fill(cx - 4, cy + 2, cx + 1, cy + 3, col);
            ctx.fill(cx - 2, cy + 3, cx + 3, cy + 4, col);
            ctx.fill(cx + 1, cy + 2, cx + 3, cy + 3, col);
        }
    }

    /** Stacked layers / line filter icon. */
    public static void drawIconLayers(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 4, cy - 3, cx + 5, cy - 2, col);
        ctx.fill(cx - 3, cy, cx + 4, cy + 1, col);
        ctx.fill(cx - 2, cy + 3, cx + 3, cy + 4, col);
    }

    /** List / directory bars icon. */
    public static void drawIconList(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 4, cy - 3, cx - 3, cy - 2, col);
        ctx.fill(cx - 1, cy - 3, cx + 5, cy - 2, col);
        ctx.fill(cx - 4, cy, cx - 3, cy + 1, col);
        ctx.fill(cx - 1, cy, cx + 5, cy + 1, col);
        ctx.fill(cx - 4, cy + 3, cx - 3, cy + 4, col);
        ctx.fill(cx - 1, cy + 3, cx + 5, cy + 4, col);
    }

    /** Waypoint pin icon for segment mode. */
    public static void drawIconPin(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 2, cy - 4, cx + 3, cy - 3, col);
        ctx.fill(cx - 3, cy - 3, cx + 4, cy, col);
        ctx.fill(cx - 2, cy, cx + 3, cy + 2, col);
        ctx.fill(cx - 1, cy + 2, cx + 2, cy + 3, col);
        ctx.fill(cx, cy + 3, cx + 1, cy + 5, col);
    }

    /** Refresh icon. */
    public static void drawIconRefresh(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 3, cy - 4, cx + 3, cy - 3, col);
        ctx.fill(cx + 3, cy - 3, cx + 4, cy, col);
        ctx.fill(cx + 2, cy - 2, cx + 5, cy - 1, col);
        ctx.fill(cx - 3, cy + 3, cx + 3, cy + 4, col);
        ctx.fill(cx - 4, cy, cx - 3, cy + 3, col);
        ctx.fill(cx - 5, cy + 1, cx - 2, cy + 2, col);
    }

    /** Crisp 3-slider settings icon. */
    public static void drawIconSettings(GuiGraphics ctx, int cx, int cy, int col) {
        ctx.fill(cx - 4, cy - 3, cx + 5, cy - 2, col);
        ctx.fill(cx - 2, cy - 4, cx, cy - 1, col);
        ctx.fill(cx - 4, cy, cx + 5, cy + 1, col);
        ctx.fill(cx + 1, cy - 1, cx + 3, cy + 2, col);
        ctx.fill(cx - 4, cy + 3, cx + 5, cy + 4, col);
        ctx.fill(cx - 3, cy + 2, cx - 1, cy + 5, col);
    }

    /** Crisp X close icon. */
    public static void drawIconClose(GuiGraphics ctx, int cx, int cy, int col) {
        for (int i = -3; i <= 3; i++) {
            ctx.fill(cx + i, cy + i, cx + i + 2, cy + i + 1, col);
            ctx.fill(cx + i, cy - i, cx + i + 2, cy - i + 1, col);
        }
    }

    // -------------------------------------------------------------------------
    // Maneuver Arrow / Train / Arrived Icons (Bolder v21 Vector Geometry)
    // -------------------------------------------------------------------------

    /**
     * Draws a crisp geometric turn-by-turn arrow or icon centered at (cx, cy).
     * iconIndex: 0=U-Turn, 1=Back-Left, 2=Left, 3=Slight-Left, 4=Straight,
     * 5=Slight-Right, 6=Right, 7=Back-Right, 8=Train/Metro, 9=Arrived Checkmark.
     */
    public static void drawManeuverIcon(GuiGraphics ctx, int cx, int cy, int iconIndex, int color) {
        switch (iconIndex) {
            case 4: // Straight Up (bold)
                ctx.fill(cx - 2, cy - 3, cx + 2, cy + 9, color);
                for (int r = 0; r < 6; r++) {
                    ctx.fill(cx - r - 1, cy - 8 + r, cx + r + 1, cy - 7 + r, color);
                }
                break;
            case 2: // Turn Left
                ctx.fill(cx - 3, cy - 2, cx + 7, cy + 2, color);
                ctx.fill(cx + 3, cy + 1, cx + 7, cy + 9, color);
                for (int r = 0; r < 6; r++) {
                    ctx.fill(cx - 8 + r, cy - r - 1, cx - 7 + r, cy + r + 1, color);
                }
                break;
            case 6: // Turn Right
                ctx.fill(cx - 7, cy - 2, cx + 3, cy + 2, color);
                ctx.fill(cx - 7, cy + 1, cx - 3, cy + 9, color);
                for (int r = 0; r < 6; r++) {
                    ctx.fill(cx + 7 - r, cy - r - 1, cx + 8 - r, cy + r + 1, color);
                }
                break;
            case 3: // Slight Left
                ctx.fill(cx + 1, cy + 2, cx + 4, cy + 9, color);
                for (int i = 0; i < 8; i++) {
                    ctx.fill(cx + 2 - i, cy + 2 - i, cx + 5 - i, cy + 4 - i, color);
                }
                ctx.fill(cx - 7, cy - 7, cx - 1, cy - 5, color);
                ctx.fill(cx - 7, cy - 7, cx - 5, cy - 1, color);
                break;
            case 5: // Slight Right
                ctx.fill(cx - 4, cy + 2, cx - 1, cy + 9, color);
                for (int i = 0; i < 8; i++) {
                    ctx.fill(cx - 5 + i, cy + 2 - i, cx - 2 + i, cy + 4 - i, color);
                }
                ctx.fill(cx + 1, cy - 7, cx + 7, cy - 5, color);
                ctx.fill(cx + 5, cy - 7, cx + 7, cy - 1, color);
                break;
            case 0: // U-Turn
                ctx.fill(cx + 3, cy - 5, cx + 6, cy + 9, color);
                ctx.fill(cx - 5, cy - 7, cx + 6, cy - 4, color);
                ctx.fill(cx - 6, cy - 5, cx - 3, cy + 4, color);
                for (int r = 0; r < 5; r++) {
                    ctx.fill(cx - 5 - r, cy + 4 - r, cx - 4 + r, cy + 5 - r, color);
                }
                break;
            case 1: // Sharp Back-Left
                ctx.fill(cx + 2, cy - 7, cx + 5, cy + 2, color);
                for (int i = 0; i < 7; i++) {
                    ctx.fill(cx + 3 - i, cy - 1 + i, cx + 6 - i, cy + 1 + i, color);
                }
                ctx.fill(cx - 6, cy + 5, cx, cy + 7, color);
                ctx.fill(cx - 6, cy + 1, cx - 4, cy + 7, color);
                break;
            case 7: // Sharp Back-Right
                ctx.fill(cx - 5, cy - 7, cx - 2, cy + 2, color);
                for (int i = 0; i < 7; i++) {
                    ctx.fill(cx - 6 + i, cy - 1 + i, cx - 3 + i, cy + 1 + i, color);
                }
                ctx.fill(cx, cy + 5, cx + 6, cy + 7, color);
                ctx.fill(cx + 4, cy + 1, cx + 6, cy + 7, color);
                break;
            case 8: // Crisp Metro Train Silhouette
                ctx.fill(cx - 6, cy - 7, cx + 6, cy + 4, color);
                ctx.fill(cx - 5, cy - 8, cx + 5, cy - 7, color);
                int cutout = (color == 0xFFFFFFFF) ? 0xCC0F172A : 0xDDF8FAFC;
                ctx.fill(cx - 4, cy - 5, cx + 4, cy - 1, cutout);
                ctx.fill(cx - 4, cy + 1, cx - 2, cy + 3, cutout);
                ctx.fill(cx + 2, cy + 1, cx + 4, cy + 3, cutout);
                // Rails
                ctx.fill(cx - 5, cy + 5, cx - 3, cy + 8, color);
                ctx.fill(cx + 3, cy + 5, cx + 5, cy + 8, color);
                ctx.fill(cx - 7, cy + 7, cx + 7, cy + 8, color);
                break;
            case 9: // Arrived Checkmark
            default:
                for (int i = 0; i < 4; i++) {
                    ctx.fill(cx - 6 + i, cy + i, cx - 4 + i, cy + 3 + i, color);
                }
                for (int i = 0; i < 9; i++) {
                    ctx.fill(cx - 3 + i, cy + 4 - i, cx - 1 + i, cy + 6 - i, color);
                }
                break;
        }
    }

    // -------------------------------------------------------------------------
    // Compass Rose & Scale Bar (Theme-Aware Frosted Glass)
    // -------------------------------------------------------------------------

    public static void drawCompassWidget(GuiGraphics ctx, Font font, int cx, int cy, int radius, float playerYawDeg) {
        int size = radius * 2;
        int x0 = cx - radius;
        int y0 = cy - radius;
        drawGlassPanel(ctx, x0, y0, size, size, borderSubtle(), 0);
        ctx.drawString(font, "N", cx - 2, y0 + 2, 0xFFEF4444, !isLight());

        double yawRad = Math.toRadians(playerYawDeg);
        double vx = -Math.sin(yawRad);
        double vz = Math.cos(yawRad);
        int tipX = cx + (int) Math.round(vx * (radius - 6));
        int tipY = cy + (int) Math.round(vz * (radius - 6));
        int tailX = cx - (int) Math.round(vx * (radius - 9));
        int tailY = cy - (int) Math.round(vz * (radius - 9));

        drawSmallLine(ctx, cx, cy, tailX, tailY, textMuted());
        drawSmallLine(ctx, cx, cy, tipX, tipY, textAccent());
        ctx.fill(tipX - 1, tipY - 1, tipX + 2, tipY + 2, 0xFFEF4444);
        ctx.fill(cx - 1, cy - 1, cx + 2, cy + 2, textPrimary());
    }

    private static void drawSmallLine(GuiGraphics ctx, int x0, int y0, int x1, int y1, int color) {
        int steps = Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0));
        if (steps <= 0) {
            ctx.fill(x0, y0, x0 + 1, y0 + 1, color);
            return;
        }
        for (int i = 0; i <= steps; i++) {
            int px = x0 + (x1 - x0) * i / steps;
            int py = y0 + (y1 - y0) * i / steps;
            ctx.fill(px, py, px + 2, py + 2, color);
        }
    }

    public static void drawScaleBar(GuiGraphics ctx, Font font, int rightX, int bottomY, double zoom) {
        if (zoom <= 1.0e-5) return;
        double targetBlocks = 64.0 / zoom;
        int[] steps = {10, 20, 50, 100, 200, 500, 1000, 2000, 5000};
        int chosen = steps[steps.length - 1];
        for (int s : steps) {
            if (s >= targetBlocks * 0.72) {
                chosen = s;
                break;
            }
        }
        int barW = Math.max(24, Math.min(110, (int) Math.round(chosen * zoom)));
        String label = chosen >= 1000 ? (chosen / 1000) + " km" : chosen + " m";
        int lw = font.width(label);
        int boxW = Math.max(barW, lw) + 12;
        int boxH = 20;
        int x0 = rightX - boxW;
        int y0 = bottomY - boxH;
        drawGlassPanel(ctx, x0, y0, boxW, boxH, borderSubtle(), 0);
        int bx = x0 + (boxW - barW) / 2;
        int by = y0 + 14;
        int fg = textPrimary();
        ctx.fill(bx, by, bx + barW, by + 2, fg);
        ctx.fill(bx, by - 3, bx + 1, by + 2, fg);
        ctx.fill(bx + barW - 1, by - 3, bx + barW, by + 2, fg);
        drawCenteredText(ctx, font, label, x0 + boxW / 2, y0 + 3, fg);
    }

    public static String formatEtaClock(double remainingSeconds) {
        try {
            long sec = Math.max(0L, Math.round(remainingSeconds));
            return LocalTime.now().plusSeconds(sec).format(HH_MM);
        } catch (Throwable t) {
            return "--:--";
        }
    }

    public static String cardinalHeading(float yawDeg) {
        double norm = ((yawDeg % 360.0) + 360.0) % 360.0;
        int idx = ((int) Math.floor((norm + 22.5) / 45.0)) % 8;
        return I18n.tr("metronav.dir." + idx);
    }
}
