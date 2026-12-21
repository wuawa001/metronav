package com.metronav;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.storage.LevelResource;

import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Collision-resistant world + dimension identity key shared by track cache,
 * live train tracker, and dashboard sync (prevents cross-world cache pollution
 * across same-named singleplayer saves, LAN worlds, and world-swapped servers).
 */
public final class WorldIdentity {
    private static final Pattern NON_SAFE_PAT = Pattern.compile("[^a-z0-9._-]");
    private static volatile Object cachedLevelRef = null;
    private static volatile Object cachedDimRef = null;
    private static volatile int cachedSpawnX = Integer.MIN_VALUE;
    private static volatile int cachedSpawnZ = Integer.MIN_VALUE;
    private static volatile String cachedKey = "";

    private WorldIdentity() {}

    public static String computeWorldKey(Minecraft mc) {
        if (mc == null || mc.level == null) {
            return "";
        }
        Object lvl = mc.level;
        Object dimObj = null;
        try {
            dimObj = mc.level.dimension();
        } catch (Throwable ignored) {
        }
        int spX = 0, spY = 0, spZ = 0;
        boolean hasSpawn = false;
        try {
            BlockPos sp = mc.level.getSharedSpawnPos();
            if (sp != null) {
                spX = sp.getX();
                spY = sp.getY();
                spZ = sp.getZ();
                hasSpawn = true;
            }
        } catch (Throwable ignored) {
        }
        if (lvl == cachedLevelRef && dimObj == cachedDimRef && spX == cachedSpawnX && spZ == cachedSpawnZ && !cachedKey.isEmpty()) {
            return cachedKey;
        }
        String dim = "unknown";
        try {
            if (mc.level.dimension() != null && mc.level.dimension().location() != null) {
                dim = mc.level.dimension().location().toString();
            }
        } catch (Throwable ignored) {
        }
        String spawnStr = hasSpawn ? (spX + "," + spY + "," + spZ) : "0,0,0";

        try {
            IntegratedServer spServer = mc.getSingleplayerServer();
            if (spServer != null) {
                String levelName = "world";
                try {
                    if (spServer.getWorldData() != null && spServer.getWorldData().getLevelName() != null) {
                        levelName = spServer.getWorldData().getLevelName();
                    }
                } catch (Throwable ignored) {
                }
                String uniqueToken = levelName;
                try {
                    Path root = spServer.getWorldPath(LevelResource.ROOT);
                    if (root != null) {
                        uniqueToken = root.toAbsolutePath().normalize().toString();
                    }
                } catch (Throwable ignored) {
                }
                String out = computeWorldKeyFromParts(true, false, levelName, uniqueToken, spawnStr, dim);
                cachedLevelRef = lvl;
                cachedDimRef = dimObj;
                cachedSpawnX = spX;
                cachedSpawnZ = spZ;
                cachedKey = out;
                return out;
            }

            ServerData server = mc.getCurrentServer();
            boolean isLan = false;
            String host = "";
            if (server != null) {
                isLan = server.isLan();
                if (server.ip != null) {
                    host = server.ip.trim();
                }
            }
            String remoteAddr = "";
            try {
                ClientPacketListener conn = mc.getConnection();
                if (conn != null && conn.getConnection() != null) {
                    SocketAddress addr = conn.getConnection().getRemoteAddress();
                    if (addr != null) {
                        remoteAddr = addr.toString();
                    }
                }
            } catch (Throwable ignored) {
            }
            if (host.isEmpty()) {
                host = !remoteAddr.isEmpty() ? remoteAddr : "unknown_server";
            }
            String uniqueToken = host + "|" + remoteAddr + "|" + (isLan ? "lan" : "mp");
            String out = computeWorldKeyFromParts(false, isLan, host, uniqueToken, spawnStr, dim);
            cachedLevelRef = lvl;
            cachedDimRef = dimObj;
            cachedSpawnX = spX;
            cachedSpawnZ = spZ;
            cachedKey = out;
            return out;
        } catch (Throwable ignored) {
            return computeWorldKeyFromParts(false, false, "fallback", spawnStr, spawnStr, dim);
        }
    }

    /** Pure-Java deterministic formatter (unit-testable without live Minecraft). */
    public static String computeWorldKeyFromParts(
            boolean singleplayer,
            boolean lan,
            String nameOrHost,
            String uniqueToken,
            String spawnStr,
            String dim
    ) {
        String prefix = singleplayer ? "sp_" : (lan ? "lan_" : "mp_");
        String label = sanitizeShort(nameOrHost == null ? "" : nameOrHost);
        String d = (dim == null || dim.isEmpty()) ? "unknown" : dim.trim();
        String sp = (spawnStr == null || spawnStr.isEmpty()) ? "0,0,0" : spawnStr.trim();
        String tok = (uniqueToken == null ? "" : uniqueToken) + "|" + sp + "|" + d;
        String hash = Long.toHexString(fnv1a64(tok));
        return prefix + label + "_" + hash + "|" + d;
    }

    private static String sanitizeShort(String s) {
        String cleaned = NON_SAFE_PAT.matcher(s.trim().toLowerCase(Locale.ROOT)).replaceAll("_");
        while (cleaned.contains("__")) {
            cleaned = cleaned.replace("__", "_");
        }
        if (cleaned.isEmpty()) {
            cleaned = "world";
        }
        return cleaned.length() > 32 ? cleaned.substring(0, 32) : cleaned;
    }

    public static long fnv1a64(String s) {
        long h = 0xcbf29ce484222325L;
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                h ^= s.charAt(i);
                h *= 0x100000001b3L;
            }
        }
        return h;
    }
}
