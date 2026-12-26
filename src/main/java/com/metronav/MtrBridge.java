package com.metronav;

import com.metronav.nav.RailwayIndex;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.mtr.core.data.ClientData;
import org.mtr.core.data.TransportMode;
import org.mtr.mod.client.MinecraftClientData;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

public final class MtrBridge {
    private MtrBridge() {}

    private static long lastRequestTime = 0;
    private static long lastReflectWarnTime = 0;
    private static boolean expectingDashboardClose = false;
    private static Screen returnScreenAfterSync = null;
    private static String lastWorldKey = "";
    private static final AtomicInteger DATA_GENERATION = new AtomicInteger(0);
    private static int harvestTick = 0;
    private static boolean wasInLevel = false;

    public static boolean available() {
        try {
            return FabricLoader.getInstance().isModLoaded("mtr");
        } catch (Throwable t) {
            return false;
        }
    }

    /** Monotonic counter incremented when dashboard sync completes or new rail geometry is learned. */
    public static int dataGeneration() {
        return DATA_GENERATION.get();
    }

    /** Thread-safe trigger called by background geometry workers when new curves or snapshots arrive. */
    public static void bumpDataGeneration() {
        DATA_GENERATION.incrementAndGet();
    }

    /** Returns count of cached curved hops currently in memory (0 if MTR absent). */
    public static int cachedTrackHopCount() {
        if (!available()) {
            return 0;
        }
        try {
            return MtrTrackGeometry.cachedHopCount();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Imports authoritative server-pushed MTR track curves without leaking org.mtr.* into callers. */
    public static int importServerTrackCurves(java.util.Map<String, java.util.List<double[]>> curves, int bundleCrc) {
        if (!available() || curves == null || curves.isEmpty()) {
            return 0;
        }
        try {
            return MtrTrackGeometry.importServerCurves(Minecraft.getInstance(), curves, bundleCrc);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Lightweight O(1) data fingerprint to let UI screens skip unnecessary RailwayIndex rebuilds. */
    public static long dataFingerprint() {
        if (!available()) {
            return 0L;
        }
        int gen = DATA_GENERATION.get();
        try {
            long fp = MtrTrackGeometry.fastFingerprint(Minecraft.getInstance());
            return (fp * 31L) ^ ((long) gen << 32);
        } catch (Throwable t) {
            return gen;
        }
    }

    /**
     * Builds the unified RailwayIndex merging integrated singleplayer Simulator (when available),
     * dashboardInstance, clientInstance (including simplifiedRoutes), and real curved track geometry.
     */
    public static RailwayIndex buildRailwayIndex() {
        if (!available()) {
            return new RailwayIndex();
        }
        try {
            return MtrTrackGeometry.buildFullIndex(Minecraft.getInstance());
        } catch (Throwable t) {
            return RailwayIndex.build(getClientData());
        }
    }

    /**
     * Returns the richest single ClientData instance (kept for legacy/compatibility callers).
     */
    public static ClientData getClientData() {
        if (!available()) {
            return null;
        }
        try {
            MinecraftClientData inst = MinecraftClientData.getInstance();
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            long instRoutes = inst.routes.size();
            long dashRoutes = dash.routes.size();
            if (dashRoutes > instRoutes && dashRoutes > 0) {
                return dash;
            }
            if (instRoutes > 0) {
                return inst;
            }
            long instSimp = inst.simplifiedRoutes != null ? inst.simplifiedRoutes.size() : 0;
            if (instSimp > 0) {
                return inst;
            }
            long instStations = inst.stations.size();
            long dashStations = dash.stations.size();
            return dashStations > instStations ? dash : inst;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void requestFullData() {
        requestFullData(false);
    }

    /**
     * Requests full railway data (stations + platforms + ROUTES) from the server
     * using MTR's dashboard packet on multiplayer servers. In singleplayer, direct
     * Simulator reading is already complete so no dashboard screen flash is needed.
     */
    public static void requestFullData(boolean force) {
        if (!available()) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.level == null) {
                return;
            }
            if (MtrTrackGeometry.hasIntegratedSimulator(mc)) {
                if (force) {
                    MtrTrackGeometry.requestSimRefresh();
                    DATA_GENERATION.incrementAndGet();
                }
                return;
            }
            String wk = WorldIdentity.computeWorldKey(mc);
            boolean worldChanged = !wk.equals(lastWorldKey);
            if (worldChanged) {
                lastWorldKey = wk;
                lastRequestTime = 0L;
            }
            long now = System.currentTimeMillis();
            long minInterval = force ? 3000L : 10000L;
            if (now - lastRequestTime < minInterval) {
                return;
            }
            MinecraftClientData dash = MinecraftClientData.getDashboardInstance();
            if (!force && !worldChanged && dash.routes.size() > 0 && dash.stations.size() > 0) {
                return;
            }
            lastRequestTime = now;
            if (mc.screen != null && !mc.screen.getClass().getName().contains("DashboardScreen")) {
                returnScreenAfterSync = mc.screen;
            } else {
                returnScreenAfterSync = null;
            }

            Class<?> packetClass = Class.forName("org.mtr.mod.packet.PacketOpenDashboardScreen");
            Constructor<?> ctor = packetClass.getDeclaredConstructor(String.class, TransportMode.class);
            ctor.setAccessible(true);
            Object packet = ctor.newInstance("{}", TransportMode.TRAIN);

            Class<?> initClientClass = Class.forName("org.mtr.mod.InitClient");
            Field field = initClientClass.getDeclaredField("REGISTRY_CLIENT");
            field.setAccessible(true);
            Object registry = field.get(null);
            Method send = registry.getClass().getMethod("sendPacketToServer",
                    Class.forName("org.mtr.mapping.registry.PacketHandler"));
            send.invoke(registry, packet);
            expectingDashboardClose = true;
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastReflectWarnTime > 60000L) {
                lastReflectWarnTime = now;
                System.out.println("[MetroNav] MTR dashboard sync reflection failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
    }

    /**
     * Closes MTR's auto-opened dashboard screen (restoring the player's MapScreen/NavScreen),
     * flushes/resets track & live-train caches on disconnect (G14/T2), and periodically harvests
     * bounded client rail batches on a background worker (G7).
     */
    public static void tick(Minecraft mc) {
        if (!available() || mc == null) {
            return;
        }
        if (mc.level == null) {
            if (wasInLevel) {
                wasInLevel = false;
                lastWorldKey = "";
                expectingDashboardClose = false;
                returnScreenAfterSync = null;
                try {
                    MtrTrackGeometry.onWorldUnload(mc);
                } catch (Throwable ignored) {
                }
                try {
                    MtrLiveTracker.onWorldUnload();
                } catch (Throwable ignored) {
                }
            }
            return;
        }
        wasInLevel = true;
        if (expectingDashboardClose) {
            if (mc.screen != null && mc.screen.getClass().getName().contains("DashboardScreen")) {
                Screen restore = returnScreenAfterSync;
                returnScreenAfterSync = null;
                expectingDashboardClose = false;
                DATA_GENERATION.incrementAndGet();
                mc.setScreen(restore);
                return;
            }
            if (System.currentTimeMillis() - lastRequestTime > 5000L) {
                expectingDashboardClose = false;
                returnScreenAfterSync = null;
            }
        }
        harvestTick++;
        if (harvestTick % 20 == 0 && MtrTrackGeometry.needsWarmIndex(mc)) {
            try {
                MtrTrackGeometry.buildFullIndex(mc);
            } catch (Throwable ignored) {
            }
        }
        if (harvestTick % 40 == 0) {
            try {
                if (MtrTrackGeometry.harvestClientData(mc)) {
                    DATA_GENERATION.incrementAndGet();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
