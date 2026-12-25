package com.metronav.nav;

import com.metronav.I18n;
import java.util.Locale;

public final class NavText {
    private NavText() {}

    /**
     * Strips formatting codes, line breaks, C0/C1 controls, zero-width and Bidi override
     * characters from untrusted network/scoreboard/chat text before rendering.
     */
    public static String sanitizeDisplayText(String raw, int maxLen) {
        if (raw == null || raw.isEmpty() || maxLen <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u00A7' && i + 1 < raw.length()) {
                i++;
                continue;
            }
            if (c == '\r' || c == '\n' || c == '\t') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') {
                    sb.append(' ');
                }
                continue;
            }
            if (c < 0x20 || (c >= 0x7F && c <= 0x9F)) {
                continue;
            }
            if ((c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069')
                    || c == '\u200B' || c == '\u200C' || c == '\u200D'
                    || c == '\u200E' || c == '\u200F' || c == '\uFEFF') {
                continue;
            }
            sb.append(c);
            if (sb.length() >= maxLen) {
                break;
            }
        }
        if (sb.length() > 0 && Character.isHighSurrogate(sb.charAt(sb.length() - 1))) {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString().trim();
    }

    /**
     * Normalizes a MTR route name for display:
     *  - drops the "||" suffix (the direction is queried separately from MTR data);
     *  - when the name contains "支线" (branch line), formats it as "X号线支线".
     */
    public static String lineName(String raw) {
        if (raw == null) {
            return "?";
        }
        String main = raw;
        String suffix = "";
        int idx = raw.indexOf("||");
        if (idx >= 0) {
            main = raw.substring(0, idx);
            suffix = raw.substring(idx + 2);
        }
        boolean branch = main.contains("支线") || suffix.contains("支线");
        if (branch) {
            int hx = main.indexOf("号线");
            String base = hx >= 0 ? main.substring(0, hx + 2) : main.replace("支线", "").trim();
            main = base + "支线";
        }
        boolean express = hasExpressKeyword(main) || hasExpressKeyword(suffix);
        if (express && !hasExpressKeyword(main)) {
            main = main + I18n.tr("metronav.common.express_tag");
        }
        return main;
    }

    private static boolean hasExpressKeyword(String s) {
        if (s == null || s.isEmpty()) return false;
        return s.contains("快车") || s.contains("快車") || s.contains("快速")
                || s.toLowerCase(Locale.ROOT).contains("express");
    }

    /** Appends an express tag when the route is an express service and the name lacks it. */
    public static String lineName(String raw, boolean express) {
        String n = lineName(raw);
        if (express && !hasExpressKeyword(n)) {
            n += I18n.tr("metronav.common.express_tag");
        }
        return n;
    }

    /** Strips any localized express suffix so a main line can match its express variant (R10). */
    public static String baseLineName(String displayName) {
        if (displayName == null) return "";
        String s = displayName.trim();
        String tag = I18n.tr("metronav.common.express_tag");
        if (tag != null && !tag.isEmpty() && s.endsWith(tag)) {
            s = s.substring(0, s.length() - tag.length()).trim();
        }
        for (String suf : new String[]{"快车", "快車", "快速", " Express", "Express", "急行"}) {
            if (s.endsWith(suf)) {
                s = s.substring(0, s.length() - suf.length()).trim();
            }
        }
        return s;
    }

    /** Formats a station name with the active locale's station suffix when missing. */
    public static String station(String name) {
        if (name == null || name.isEmpty()) {
            return I18n.tr("metronav.common.station_generic");
        }
        String lang = I18n.activeLang();
        if (I18n.LANG_ZH_CN.equals(lang) || I18n.LANG_ZH_TW.equals(lang)) {
            return name.endsWith("站") ? name : name + "站";
        }
        if (I18n.LANG_JA_JP.equals(lang)) {
            return (name.endsWith("駅") || name.endsWith("站")) ? name : name + "駅";
        }
        return (name.endsWith("Station") || name.endsWith("Stn") || name.endsWith("站")) ? name : name + " Station";
    }

    /** Distance label: meters below 1 km, two-decimal km above 1 km. */
    public static String distance(double blocks) {
        if (Double.isNaN(blocks) || blocks < 0) {
            return "--";
        }
        if (blocks >= 1000.0) {
            return I18n.tr("metronav.common.km", blocks / 1000.0);
        }
        return I18n.tr("metronav.common.m", Math.round(blocks));
    }

    /** Duration label: rounds sub-minute durations appropriately. */
    public static String duration(double seconds) {
        if (Double.isNaN(seconds) || seconds <= 0) {
            return I18n.tr("metronav.common.dur_lt1");
        }
        long total = Math.max(0L, Math.round(seconds));
        long h = total / 3600L;
        long m = (total % 3600L) / 60L;
        if (h > 0L) {
            return m > 0L ? I18n.tr("metronav.common.dur_hm", h, m) : I18n.tr("metronav.common.dur_h", h);
        }
        return I18n.tr("metronav.common.dur_m", Math.max(1L, m));
    }

    /**
     * Parses raw player coordinate inputs such as "1200 -450", "1200, 64, -450",
     * "(1200，-450)", "x=1200 z=-450", or reversed labeled "z=-450 x=1200" (R6).
     * Returns [x, yOrNaN, z] or null if the query is not a valid coordinate.
     */
    public static double[] parseCoordinates(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.length() < 3 || s.length() > 80) {
            return null;
        }
        s = s.replace('，', ',').replace('（', ' ').replace('）', ' ')
                .replace('(', ' ').replace(')', ' ')
                .replace('[', ' ').replace(']', ' ')
                .replace(';', ' ');

        // R6: If axis labels (x=/y=/z=/x:/y:/z:) appear, bind strictly by axis name regardless of order
        if (s.matches("(?i).*\\b[xyz]\\s*[=:].*")) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?i)\\b([xyz])\\s*[=:]\\s*([+-]?\\d+(?:\\.\\d+)?)")
                    .matcher(s);
            double x = Double.NaN;
            double y = Double.NaN;
            double z = Double.NaN;
            boolean hasX = false;
            boolean hasY = false;
            boolean hasZ = false;
            StringBuffer leftover = new StringBuffer();
            while (m.find()) {
                char axis = Character.toLowerCase(m.group(1).charAt(0));
                double val;
                try {
                    val = Double.parseDouble(m.group(2));
                } catch (NumberFormatException e) {
                    return null;
                }
                if (!Double.isFinite(val)) {
                    return null;
                }
                if (axis == 'x') {
                    if (hasX) return null; // duplicate axis
                    x = val;
                    hasX = true;
                } else if (axis == 'y') {
                    if (hasY) return null;
                    y = val;
                    hasY = true;
                } else if (axis == 'z') {
                    if (hasZ) return null;
                    z = val;
                    hasZ = true;
                }
                m.appendReplacement(leftover, " ");
            }
            m.appendTail(leftover);
            // Reject if any non-separator tokens remained (e.g. "x=100 z=abc" or stray numbers)
            if (!leftover.toString().replace(',', ' ').trim().isEmpty()) {
                return null;
            }
            if (!hasX || !hasZ) {
                return null;
            }
            if (Math.abs(x) > 30_000_000.0 || Math.abs(z) > 30_000_000.0) {
                return null;
            }
            if (hasY && (y < -2048.0 || y > 4096.0)) {
                return null;
            }
            return new double[]{x, y, z};
        }

        String[] parts = s.trim().split("[\\s,]+");
        if (parts.length != 2 && parts.length != 3) {
            return null;
        }
        double[] nums = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (!p.matches("[+-]?\\d+(?:\\.\\d+)?")) {
                return null;
            }
            try {
                nums[i] = Double.parseDouble(p);
            } catch (NumberFormatException e) {
                return null;
            }
            if (!Double.isFinite(nums[i])) {
                return null;
            }
        }
        double x = nums[0];
        double y = parts.length == 3 ? nums[1] : Double.NaN;
        double z = parts.length == 3 ? nums[2] : nums[1];
        if (Math.abs(x) > 30_000_000.0 || Math.abs(z) > 30_000_000.0) {
            return null;
        }
        if (!Double.isNaN(y) && (y < -2048.0 || y > 4096.0)) {
            return null;
        }
        return new double[]{x, y, z};
    }

    /**
     * Heuristic detector for coordinate-like inputs that failed {@link #parseCoordinates} (R7),
     * so search UI can display a clear validation hint instead of silent empty results.
     */
    public static boolean looksLikeCoordinateInput(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.length() < 2 || s.length() > 80) return false;
        if (s.matches("(?i).*\\b[xyz]\\s*[=:].*")) {
            return true;
        }
        // Pure coordinate characters (digits, signs, decimal, separators, brackets) containing at least
        // one separator or a very large number (>5 digits, unlike "1" or "12" for Line 1/12 search)
        String norm = s.replace('，', ',').replace('（', '(').replace('）', ')');
        if (norm.matches("[0-9+\\-.,;:()\\[\\]\\s]+")) {
            boolean hasDigit = false;
            boolean hasSep = false;
            int maxDigitRun = 0;
            int curRun = 0;
            for (int i = 0; i < norm.length(); i++) {
                char c = norm.charAt(i);
                if (c >= '0' && c <= '9') {
                    hasDigit = true;
                    curRun++;
                    if (curRun > maxDigitRun) maxDigitRun = curRun;
                } else {
                    curRun = 0;
                    if (c == ' ' || c == ',' || c == ';' || c == ':' || c == '(' || c == '[') {
                        hasSep = true;
                    }
                }
            }
            return hasDigit && (hasSep || maxDigitRun >= 6);
        }
        return false;
    }
}
