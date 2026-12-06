package com.metronav.nav;

import com.metronav.I18n;
import java.util.Locale;

public final class NavText {
    private NavText() {}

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
        return main;
    }

    /** Appends an express tag when the route is an express service and the name lacks it. */
    public static String lineName(String raw, boolean express) {
        String n = lineName(raw);
        if (express && !n.contains("快车") && !n.contains("快車") && !n.contains("快速")
                && !n.toLowerCase(Locale.ROOT).contains("express")) {
            n += I18n.tr("metronav.common.express_tag");
        }
        return n;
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
}
