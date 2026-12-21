package com.metronav.nav;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser & 5-minute receiver for MetroNav chat-shared coordinates
 * (supports all 4 MetroNav locales' [MetroNav] share messages across vanilla/Spigot/Mohist servers).
 */
public final class ChatShareTracker {
    public static final class SharedPin {
        public final String name;
        public final int x;
        public final int z;
        public final long receivedAtMs;

        public SharedPin(String name, int x, int z, long receivedAtMs) {
            this.name = name;
            this.x = x;
            this.z = z;
            this.receivedAtMs = receivedAtMs;
        }
    }

    private static final long TTL_MS = 5L * 60_000L;
    // Matches "[MetroNav] 目的地: 市政府 (480, 1152)" or "[MetroNav] Destination: City Hall (-120, 340)"
    private static final Pattern SHARE_PAT = Pattern.compile(
            "\\[MetroNav]\\s*(?:目的地|Destination|位置分享)\\s*[:：]\\s*(.+?)\\s*[（(]\\s*(-?\\d{1,7})\\s*[,，\\s]+\\s*(-?\\d{1,7})\\s*[)）]"
    );

    private static volatile SharedPin latest = null;
    private static volatile long dismissedAtMs = 0L;

    private ChatShareTracker() {}

    public static SharedPin parse(String rawText, long nowMs) {
        if (rawText == null || rawText.isEmpty() || !rawText.contains("[MetroNav]")) {
            return null;
        }
        String clean = rawText.replaceAll("§[0-9a-fA-Fk-oK-OrR]", "");
        Matcher m = SHARE_PAT.matcher(clean);
        if (!m.find()) {
            return null;
        }
        String name = m.group(1).trim();
        if (name.isEmpty()) return null;
        if (name.length() > 28) name = name.substring(0, 28).trim();
        try {
            int x = Integer.parseInt(m.group(2));
            int z = Integer.parseInt(m.group(3));
            if (Math.abs(x) > 30_000_000 || Math.abs(z) > 30_000_000) return null;
            return new SharedPin(name, x, z, nowMs);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static void onChatMessage(String rawText) {
        SharedPin pin = parse(rawText, System.currentTimeMillis());
        if (pin != null) {
            latest = pin;
        }
    }

    public static SharedPin current() {
        SharedPin p = latest;
        if (p == null) return null;
        if (p.receivedAtMs <= dismissedAtMs) return null;
        if (System.currentTimeMillis() - p.receivedAtMs > TTL_MS) {
            latest = null;
            return null;
        }
        return p;
    }

    public static void dismiss() {
        dismissedAtMs = System.currentTimeMillis();
        latest = null;
    }

    public static void clear() {
        latest = null;
        dismissedAtMs = 0L;
    }
}
