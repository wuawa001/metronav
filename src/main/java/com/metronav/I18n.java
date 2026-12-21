package com.metronav;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;

/**
 * Lightweight client-side localization manager for MetroNav.
 *
 * <p>Supports automatic detection from Minecraft's active language setting (falling back to the
 * JVM/OS locale) as well as instant in-game manual override via {@link MetroNavConfig#language}
 * without reloading resource packs.
 */
public final class I18n {
    public static final String LANG_AUTO = "auto";
    public static final String LANG_ZH_CN = "zh_cn";
    public static final String LANG_ZH_TW = "zh_tw";
    public static final String LANG_EN_US = "en_us";
    public static final String LANG_JA_JP = "ja_jp";

    public static final String[] CONFIG_CYCLE = {
            LANG_AUTO, LANG_ZH_CN, LANG_ZH_TW, LANG_EN_US, LANG_JA_JP
    };

    private static final Gson GSON = new Gson();
    private static final Type MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();
    private static final Map<String, Map<String, String>> CACHE = new ConcurrentHashMap<>();

    /** Optional hook for unit tests to simulate a Minecraft/OS language code. */
    private static volatile String testRawLocaleOverride = null;
    private static volatile String memoCfgRaw = null;
    private static volatile String memoMcRaw = null;
    private static volatile String memoActiveLang = LANG_ZH_CN;
    private static volatile Map<String, String> memoActiveTable = null;

    private I18n() {}

    public static String normalizeConfig(String raw) {
        if (raw == null) return LANG_AUTO;
        String s = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        switch (s) {
            case LANG_AUTO:
            case LANG_ZH_CN:
            case LANG_ZH_TW:
            case LANG_EN_US:
            case LANG_JA_JP:
                return s;
            case "zh_hk":
            case "zh_mo":
            case "zh_hant":
                return LANG_ZH_TW;
            case "zh":
            case "zh_hans":
                return LANG_ZH_CN;
            case "en":
            case "en_gb":
            case "en_au":
            case "en_ca":
                return LANG_EN_US;
            case "ja":
                return LANG_JA_JP;
            default:
                return LANG_AUTO;
        }
    }

    /** Maps any Minecraft language code or JVM locale tag to one of the 4 bundled locales. */
    public static String mapToSupported(String raw) {
        if (raw == null || raw.isEmpty()) return LANG_EN_US;
        String s = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (s.startsWith("zh")) {
            if (s.contains("tw") || s.contains("hk") || s.contains("mo") || s.contains("hant")) {
                return LANG_ZH_TW;
            }
            return LANG_ZH_CN;
        }
        if (s.startsWith("ja")) {
            return LANG_JA_JP;
        }
        return LANG_EN_US;
    }

    public static String configuredLang() {
        return normalizeConfig(MetroNavConfig.get().language);
    }

    public static String activeLang() {
        String cfgRaw = MetroNavConfig.get().language;
        String rawLoc = detectRawLocale();
        if (java.util.Objects.equals(cfgRaw, memoCfgRaw) && java.util.Objects.equals(rawLoc, memoMcRaw)) {
            return memoActiveLang;
        }
        String cfg = normalizeConfig(cfgRaw);
        String resolved = LANG_AUTO.equals(cfg) ? mapToSupported(rawLoc) : cfg;
        memoCfgRaw = cfgRaw;
        memoMcRaw = rawLoc;
        memoActiveLang = resolved;
        memoActiveTable = loadTable(resolved);
        return resolved;
    }

    public static boolean isManualOverride() {
        return !LANG_AUTO.equals(configuredLang());
    }

    public static boolean isZh() {
        String lang = activeLang();
        return LANG_ZH_CN.equals(lang) || LANG_ZH_TW.equals(lang);
    }

    public static String detectRawLocale() {
        String override = testRawLocaleOverride;
        if (override != null) {
            return override;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                if (mc.getLanguageManager() != null) {
                    String sel = mc.getLanguageManager().getSelected();
                    if (sel != null && !sel.isEmpty()) {
                        return sel;
                    }
                }
                if (mc.options != null && mc.options.languageCode != null && !mc.options.languageCode.isEmpty()) {
                    return mc.options.languageCode;
                }
            }
        } catch (Throwable ignored) {
        }
        Locale def = Locale.getDefault();
        if (def == null) return LANG_EN_US;
        StringBuilder sb = new StringBuilder(def.getLanguage());
        if (!def.getScript().isEmpty()) {
            sb.append('_').append(def.getScript());
        }
        if (!def.getCountry().isEmpty()) {
            sb.append('_').append(def.getCountry());
        }
        return sb.toString();
    }

    /** Cycles auto -> zh_cn -> zh_tw -> en_us -> ja_jp -> auto and persists to metronav.json. */
    public static String cycleLanguage() {
        String cur = configuredLang();
        int idx = 0;
        for (int i = 0; i < CONFIG_CYCLE.length; i++) {
            if (CONFIG_CYCLE[i].equals(cur)) {
                idx = (i + 1) % CONFIG_CYCLE.length;
                break;
            }
        }
        String next = CONFIG_CYCLE[idx];
        MetroNavConfig.get().language = next;
        MetroNavConfig.save();
        return next;
    }

    /** Compact 1-2 character badge for narrow 24px dock buttons. */
    public static String shortBadge() {
        String active = activeLang();
        switch (active) {
            case LANG_ZH_CN: return "简";
            case LANG_ZH_TW: return "繁";
            case LANG_JA_JP: return "日";
            default: return "EN";
        }
    }

    /** Compact button text for NavScreen top bar (reflects Auto vs pinned language). */
    public static String buttonLabel() {
        String cfg = configuredLang();
        switch (cfg) {
            case LANG_AUTO: return tr("metronav.lang.auto_short");
            case LANG_ZH_CN: return "简体";
            case LANG_ZH_TW: return "繁體";
            case LANG_JA_JP: return "日本語";
            default: return "EN";
        }
    }

    public static String nativeName(String langCode) {
        switch (langCode) {
            case LANG_ZH_CN: return "简体中文";
            case LANG_ZH_TW: return "繁體中文";
            case LANG_JA_JP: return "日本語";
            default: return "English";
        }
    }

    public static String currentModeDisplay() {
        String cfg = configuredLang();
        if (LANG_AUTO.equals(cfg)) {
            return tr("metronav.lang.auto_name", nativeName(activeLang()));
        }
        return nativeName(cfg);
    }

    public static String tr(String key) {
        if (key == null) return "";
        String lang = activeLang();
        Map<String, String> table = memoActiveTable != null ? memoActiveTable : loadTable(lang);
        String val = table.get(key);
        if (val != null) return val;
        if (!LANG_EN_US.equals(lang)) {
            val = loadTable(LANG_EN_US).get(key);
            if (val != null) return val;
        }
        return key;
    }

    public static String tr(String key, Object... args) {
        String fmt = tr(key);
        if (args == null || args.length == 0) {
            return fmt;
        }
        try {
            return String.format(Locale.ROOT, fmt, args);
        } catch (Throwable ignored) {
            return fmt;
        }
    }

    private static Map<String, String> loadTable(String lang) {
        return CACHE.computeIfAbsent(lang, code -> {
            String res = "/assets/metronav/lang/" + code + ".json";
            try (InputStream is = I18n.class.getResourceAsStream(res)) {
                if (is == null) {
                    return Collections.emptyMap();
                }
                try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                    Map<String, String> parsed = GSON.fromJson(reader, MAP_TYPE);
                    return parsed != null ? Collections.unmodifiableMap(parsed) : Collections.emptyMap();
                }
            } catch (Throwable ignored) {
                return Collections.emptyMap();
            }
        });
    }

    public static void setTestRawLocaleOverride(String rawLocale) {
        testRawLocaleOverride = rawLocale;
    }
}
