package com.metronav.map;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.Minecraft;

public final class XaeroMapSource {
    private static final int[] EMPTY_MARKER = new int[0];
    private static final int[] UPLOADED_MARKER = new int[1];
    private static final int MAX_QUEUED_REGIONS = 128;
    private static final ExecutorService SHARED_EXEC = new ThreadPoolExecutor(
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())),
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())),
            30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(256),
            r -> {
                Thread t = new Thread(r, "metronav-xaero");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy()
    );
    private static final ExecutorService DETECT_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "metronav-detect");
        t.setDaemon(true);
        return t;
    });

    private final List<Path> mapDirs;
    private final List<Path> cacheDirs;
    private volatile Path serverCacheDir;
    private final List<long[]> allRegions = new CopyOnWriteArrayList<>();
    private final Set<Long> regionKeySet = ConcurrentHashMap.newKeySet();
    private final Set<Long> localFullRegions = ConcurrentHashMap.newKeySet();
    private final Map<Long, int[]> cache = new ConcurrentHashMap<>();
    private final Set<Long> queued = Collections.synchronizedSet(new HashSet<>());
    private volatile boolean loadedAll = false;
    private volatile boolean disposed = false;

    private XaeroMapSource(List<Path> mapDirs, List<Path> cacheDirs, Path serverCacheDir, List<long[]> regions, int centerRx, int centerRz) {
        this.mapDirs = new CopyOnWriteArrayList<>(mapDirs);
        this.cacheDirs = new CopyOnWriteArrayList<>(cacheDirs);
        this.serverCacheDir = serverCacheDir;
        for (long[] r : regions) {
            if (this.regionKeySet.add(key((int) r[0], (int) r[1]))) {
                this.allRegions.add(r);
            }
        }
        preloadLocalRadius(centerRx, centerRz, 1);
    }

    public static void runAsync(Runnable task) {
        if (task != null) DETECT_EXEC.submit(task);
    }

    /** Marks this source obsolete on world/dimension switch so pending decode jobs exit immediately. */
    public void dispose() {
        this.disposed = true;
        this.cache.clear();
        this.queued.clear();
    }

    public boolean hasRegion(int rx, int rz) {
        return this.regionKeySet.contains(key(rx, rz));
    }

    /** 玩家未安装 Xaero 或尚未探索任何区块时，首个服务端底图区域就绪后即时创建底图源。 */
    public static XaeroMapSource forServerRegion(Path serverDir, int rx, int rz) {
        if (serverDir == null || !Files.isDirectory(serverDir, new LinkOption[0])) {
            return null;
        }
        List<long[]> regions = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        enumerateRegions(serverDir, "*_*.xwmc", regions, seen);
        if (seen.add(key(rx, rz))) {
            regions.add(new long[]{rx, rz});
        }
        return new XaeroMapSource(Collections.emptyList(), Collections.emptyList(), serverDir, regions, rx, rz);
    }

    /** 服务端同步完成某个区域后接入底图；若本地已有完整 Xaero 区域则跳过，否则重新解码并通知 MapCache 刷新纹理。 */
    public boolean addServerRegion(int rx, int rz, Path file) {
        if (file == null) {
            return false;
        }
        Path dir = file.getParent();
        if (dir != null) {
            this.serverCacheDir = dir;
        }
        long k = key(rx, rz);
        boolean isNew = this.regionKeySet.add(k);
        if (isNew) {
            this.allRegions.add(new long[]{rx, rz});
        }
        if (!isNew && this.localFullRegions.contains(k)) {
            return false;
        }
        this.cache.remove(k);
        this.queued.remove(k);
        enqueue(rx, rz);
        return true;
    }

    public int regionCount() {
        return this.allRegions.size();
    }

    public List<long[]> getAllRegions() {
        return this.allRegions;
    }

    public static XaeroMapSource detect(Minecraft client) {
        try {
            Path serverDir = ServerMapSync.get().getActiveCacheDir(client);
            if (serverDir != null && countIn(serverDir, "*_*.xwmc") <= 0L) {
                serverDir = null;
            }
            Path root = FabricLoader.getInstance().isModLoaded("xaeroworldmap")
                    ? xaeroRoot(gameDirectory(client))
                    : null;
            if (root == null && serverDir == null) {
                return null;
            }
            String dimFolder = dimensionFolder(
                    client.level == null ? null : client.level.dimension().location()
            );
            List<Path> mapDirs = new ArrayList<>();
            List<Path> cacheDirs = new ArrayList<>();

            if (root != null) {
                // 1. Prefer Xaero's own live active dimension/multiworld directory first!
                //    This works accurately on singleplayer, LAN, IP:port servers, BungeeCord/Velocity,
                //    and Multiverse servers without ever mixing regions from different sub-worlds.
                Path activeDir = XaeroLiveBridge.getActiveDimensionDir();
                if (activeDir != null && Files.isDirectory(activeDir, new LinkOption[0])) {
                    mapDirs = allDirsWith(activeDir, "*_*.zip");
                    cacheDirs = allCacheDirs(activeDir);
                }

                Path subworld = null;
                if (mapDirs.isEmpty() && cacheDirs.isEmpty()) {
                    if (client.getSingleplayerServer() != null) {
                        subworld = resolveSafe(root, client.getSingleplayerServer().getWorldData().getLevelName());
                    } else if (client.getCurrentServer() != null) {
                        subworld = resolveMultiplayerSubworld(root, client.getCurrentServer().ip);
                    }
                    if (subworld == null || !Files.isDirectory(subworld, new LinkOption[0])) {
                        subworld = bestSubworld(root, client.getSingleplayerServer() != null ? null : "Multiplayer_");
                    }
                }
                if (subworld != null && mapDirs.isEmpty() && cacheDirs.isEmpty()) {
                    Path dimDir = subworld.resolve(dimFolder);
                    if (!Files.isDirectory(dimDir, new LinkOption[0]) && "null".equals(dimFolder)) {
                        Path alt = subworld.resolve("dim%0");
                        if (Files.isDirectory(alt, new LinkOption[0])) {
                            dimDir = alt;
                        }
                    }
                    if (!Files.isDirectory(dimDir, new LinkOption[0])) {
                        dimDir = subworld.resolve("null");
                    }
                    if (Files.isDirectory(dimDir, new LinkOption[0])) {
                        mapDirs = allDirsWith(dimDir, "*_*.zip");
                        cacheDirs = allCacheDirs(dimDir);
                    }
                    // For overworld, Xaero may store .zip under null/ and .xwmc under dim%0/ or cm$converted/
                    // (or vice versa). If either list is empty, search within subworld (excluding Nether/End).
                    if ("null".equals(dimFolder) && (mapDirs.isEmpty() || cacheDirs.isEmpty())) {
                        if (mapDirs.isEmpty()) {
                            for (Path d : allDirsWith(subworld, "*_*.zip")) {
                                String ds = d.toString();
                                if (!ds.contains("DIM-1") && !ds.contains("DIM1") && !ds.contains("dim%-1") && !ds.contains("dim%1")) {
                                    mapDirs.add(d);
                                }
                            }
                        }
                        if (cacheDirs.isEmpty()) {
                            for (Path d : allCacheDirs(subworld)) {
                                String ds = d.toString();
                                if (!ds.contains("DIM-1") && !ds.contains("DIM1") && !ds.contains("dim%-1") && !ds.contains("dim%1")) {
                                    cacheDirs.add(d);
                                }
                            }
                        }
                    }
                }
                if (mapDirs.isEmpty() && cacheDirs.isEmpty()) {
                    mapDirs = allDirsWith(root, "*_*.zip");
                    cacheDirs = allCacheDirs(root);
                }
            }
            if (mapDirs.isEmpty() && cacheDirs.isEmpty() && serverDir == null) {
                return null;
            }

            // Keep all verified Level-0 cacheDirs (excluding caves and positive-numbered branch folders 1/, 2/, 3/)
            // so regions cached across sibling Level-0 folders are all loaded without ever mixing zoomed-out mipmaps.
            if (!cacheDirs.isEmpty()) {
                List<Path> verifiedCaches = new ArrayList<>();
                for (Path c : cacheDirs) {
                    if (isVerifiedLevel0CacheDir(c)) {
                        verifiedCaches.add(c);
                    }
                }
                if (!verifiedCaches.isEmpty()) {
                    cacheDirs = verifiedCaches;
                } else {
                    cacheDirs = Collections.singletonList(cacheDirs.get(0));
                }
            }

            List<long[]> regions = new ArrayList<>();
            Set<Long> seen = new HashSet<>();
            for (Path d : mapDirs) {
                enumerateRegions(d, "*_*.zip", regions, seen);
            }
            for (Path d : cacheDirs) {
                enumerateRegions(d, "*_*.xwmc", regions, seen);
                enumerateRegions(d, "*_*.xwmc.outdated", regions, seen);
            }
            if (serverDir != null) {
                enumerateRegions(serverDir, "*_*.xwmc", regions, seen);
            }
            if (regions.isEmpty()) {
                return null;
            }

            int centerRx = 0;
            int centerRz = 0;
            if (client != null && client.player != null) {
                centerRx = Math.floorDiv((int) Math.floor(client.player.getX()), 512);
                centerRz = Math.floorDiv((int) Math.floor(client.player.getZ()), 512);
            }
            System.out.println("[MetroNav] Map detected: mapDirs=" + mapDirs + " cacheDirs=" + cacheDirs
                    + " serverDir=" + serverDir + " regions=" + regions.size());
            return new XaeroMapSource(mapDirs, cacheDirs, serverDir, regions, centerRx, centerRz);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Preloads only a small radius around the player on join to avoid eager ~1 GB full-world decoding. */
    private void preloadLocalRadius(int centerRx, int centerRz, int radius) {
        this.loadedAll = true;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int rx = centerRx + dx;
                int rz = centerRz + dz;
                if (this.regionKeySet.contains(key(rx, rz))) {
                    enqueue(rx, rz);
                }
            }
        }
    }

    public void request(int rx, int rz) {
        long k = key(rx, rz);
        if (!this.regionKeySet.contains(k) || this.cache.containsKey(k)) {
            return;
        }
        enqueue(rx, rz);
    }

    public int[] pollReady(int rx, int rz) {
        int[] px = this.cache.get(key(rx, rz));
        if (px != null && px.length == 262144) {
            return px;
        }
        return null;
    }

    public void markUploaded(int rx, int rz) {
        this.cache.put(key(rx, rz), UPLOADED_MARKER);
    }

    public void evictUploaded(int rx, int rz) {
        this.cache.remove(key(rx, rz));
    }

    public boolean isConfirmedEmpty(int rx, int rz) {
        int[] px = this.cache.get(key(rx, rz));
        return px != null && px.length == 0;
    }

    private void enqueue(int rx, int rz) {
        if (this.disposed) {
            return;
        }
        long k = key(rx, rz);
        if (this.cache.containsKey(k) || this.queued.size() >= MAX_QUEUED_REGIONS || !this.queued.add(k)) {
            return;
        }
        List<Path> mDirs = this.mapDirs;
        List<Path> cDirs = this.cacheDirs;
        try {
            SHARED_EXEC.execute(() -> {
                if (this.disposed) {
                    this.queued.remove(k);
                    return;
                }
                try {
                Path bestXwmc = null;
                long bestXwmcTime = Long.MIN_VALUE;
                Path bestOutdated = null;
                long bestOutdatedTime = Long.MIN_VALUE;
                for (Path cDir : cDirs) {
                    Path f = cDir.resolve(rx + "_" + rz + ".xwmc");
                    if (Files.isRegularFile(f, new LinkOption[0])) {
                        long mt = lastModifiedSafe(f);
                        if (mt >= bestXwmcTime) {
                            bestXwmcTime = mt;
                            bestXwmc = f;
                        }
                    }
                    Path fo = cDir.resolve(rx + "_" + rz + ".xwmc.outdated");
                    if (Files.isRegularFile(fo, new LinkOption[0])) {
                        long mt = lastModifiedSafe(fo);
                        if (mt >= bestOutdatedTime) {
                            bestOutdatedTime = mt;
                            bestOutdated = fo;
                        }
                    }
                }
                Path bestZip = null;
                long bestZipTime = Long.MIN_VALUE;
                for (Path mDir : mDirs) {
                    Path f = mDir.resolve(rx + "_" + rz + ".zip");
                    if (Files.isRegularFile(f, new LinkOption[0])) {
                        long mt = lastModifiedSafe(f);
                        if (mt >= bestZipTime) {
                            bestZipTime = mt;
                            bestZip = f;
                        }
                    }
                }

                Path srvDir = this.serverCacheDir;
                Path serverFile = srvDir != null ? srvDir.resolve(rx + "_" + rz + ".xwmc") : null;
                if (serverFile != null && !Files.isRegularFile(serverFile, new LinkOption[0])) {
                    serverFile = null;
                }

                int[] pixels = null;
                // Prefer Level-0 .xwmc (cache_1), then .xwmc.outdated (still valid pre-rendered full-color cache
                // that Xaero marks outdated while rebuilding), merge server-synced .xwmc when local Xaero is absent
                // or only partially explored, and fall back to .zip only when needed.
                if (bestXwmc != null) {
                    pixels = XaeroRegionReader.readCacheRegion(bestXwmc);
                }
                if (pixels == null && bestOutdated != null) {
                    pixels = XaeroRegionReader.readCacheRegion(bestOutdated);
                }
                if (pixels != null) {
                    if (!hasMissingSubtile(pixels)) {
                        this.localFullRegions.add(k);
                    } else if (serverFile != null) {
                        int[] serverPx = XaeroRegionReader.readCacheRegion(serverFile);
                        if (serverPx != null) {
                            for (int i = 0; i < 262144; i++) {
                                if (pixels[i] != 0) {
                                    serverPx[i] = pixels[i];
                                }
                            }
                            pixels = serverPx;
                        }
                    }
                } else if (serverFile != null) {
                    pixels = XaeroRegionReader.readCacheRegion(serverFile);
                }

                if (pixels == null && bestZip != null) {
                    pixels = XaeroRegionReader.readRegion(bestZip);
                } else if (pixels != null && bestZip != null && hasMissingSubtile(pixels)) {
                    int[] zipPx = XaeroRegionReader.readRegion(bestZip);
                    if (zipPx != null) {
                        for (int i = 0; i < 262144; i++) {
                            if (pixels[i] == 0 && zipPx[i] != 0) {
                                pixels[i] = zipPx[i];
                            }
                        }
                    }
                }
                if (pixels != null && ServerMapSync.get().overlayLivePatchesOnRegion(rx, rz, pixels)) {
                    short[] h = XaeroRegionReader.getRegionHeights(rx, rz);
                    if (h != null) {
                        Map3DMesh.ingest(rx, rz, h, pixels);
                    }
                }
                if (!this.disposed) {
                    this.cache.put(k, pixels != null ? pixels : EMPTY_MARKER);
                }
            } catch (Throwable t) {
                if (!this.disposed) {
                    this.cache.put(k, EMPTY_MARKER);
                }
                } finally {
                    this.queued.remove(k);
                }
            });
        } catch (RejectedExecutionException rejected) {
            this.queued.remove(k);
        }
    }

    private static boolean hasMissingSubtile(int[] pixels) {
        for (int ty = 0; ty < 8; ty++) {
            for (int tx = 0; tx < 8; tx++) {
                int cIdx = (ty * 64 + 32) * 512 + (tx * 64 + 32);
                if (pixels[cIdx] == 0 && pixels[(ty * 64) * 512 + (tx * 64)] == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long lastModifiedSafe(Path f) {
        try {
            return Files.getLastModifiedTime(f, new LinkOption[0]).toMillis();
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static long key(int rx, int rz) {
        return ((long) rx << 32) ^ ((long) rz & 0xFFFFFFFFL);
    }

    private static boolean isBranchOrCaveDir(Path root, Path dir) {
        if (dir == null) {
            return false;
        }
        try {
            Path rel = root.relativize(dir);
            for (Path part : rel) {
                String s = part.toString().toLowerCase();
                if (s.isEmpty()) continue;
                if (s.contains("caves") || s.equals("cave")) {
                    return true;
                }
                // Xaero stores zoomed-out branch mipmaps in positive numbered folders (1, 2, 3...)
                // while Level-0 may sit in cm$converted or 0.
                if (s.matches("[1-9]\\d*")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        String name = dir.getFileName() != null ? dir.getFileName().toString().toLowerCase() : "";
        return name.contains("caves") || name.equals("cave") || name.matches("[1-9]\\d*");
    }

    private static boolean isVerifiedLevel0CacheDir(Path dir) {
        if (dir == null || !Files.isDirectory(dir, new LinkOption[0])) {
            return false;
        }
        for (String glob : new String[]{"*_*.xwmc", "*_*.xwmc.outdated"}) {
            int checked = 0;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
                for (Path f : ds) {
                    if (!Files.isRegularFile(f, new LinkOption[0])) {
                        continue;
                    }
                    if (XaeroRegionReader.readCacheRegion(f) != null) {
                        return true;
                    }
                    if (++checked >= 3) {
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static Path resolveSafe(Path root, String child) {
        if (root == null || child == null || child.isEmpty()) {
            return null;
        }
        try {
            Path p = root.resolve(child);
            return Files.isDirectory(p, new LinkOption[0]) ? p : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Path resolveMultiplayerSubworld(Path root, String serverIp) {
        if (root == null || serverIp == null || serverIp.isEmpty()) {
            return null;
        }
        String raw = serverIp.trim();
        String hostOnly = raw;
        int colon = raw.lastIndexOf(':');
        if (colon > 0 && raw.indexOf(':') == colon) {
            hostOnly = raw.substring(0, colon);
        }
        String[] candidates = new String[]{
                "Multiplayer_" + raw.replace(':', '\u00A7'),
                "Multiplayer_" + raw.replace(':', '_'),
                "Multiplayer_" + hostOnly,
                "Multiplayer_" + raw.replaceAll("[:\\\\/*?\"<>|]", "_")
        };
        for (String c : candidates) {
            Path hit = resolveSafe(root, c);
            if (hit != null) {
                return hit;
            }
        }
        String lowerHost = hostOnly.toLowerCase();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path p : ds) {
                if (!Files.isDirectory(p, new LinkOption[0])) continue;
                String name = p.getFileName().toString().toLowerCase();
                if (name.startsWith("multiplayer_") && name.contains(lowerHost)) {
                    return p;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Path bestSubworld(Path root, String prefix) {
        Path best = null;
        long bestCount = -1L;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path p : ds) {
                if (!Files.isDirectory(p, new LinkOption[0])) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (prefix != null && !name.startsWith(prefix)) {
                    continue;
                }
                long c = countRecursive(p, "xwmc") + countRecursive(p, "xwmc.outdated") + countRecursive(p, "zip");
                if (c > bestCount) {
                    bestCount = c;
                    best = p;
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    private static long countRecursive(Path dir, String ext) {
        try (Stream<Path> s = Files.walk(dir, 6)) {
            return s.filter(p -> Files.isRegularFile(p, new LinkOption[0]))
                    .filter(p -> !isBranchOrCaveDir(dir, p.getParent()))
                    .filter(p -> p.getFileName().toString().endsWith("." + ext))
                    .count();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static List<Path> allCacheDirs(Path root) {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root, 6)) {
            s.filter(p -> Files.isDirectory(p, new LinkOption[0]))
                    .filter(p -> !isBranchOrCaveDir(root, p))
                    .forEach(p -> {
                        if (countIn(p, "*_*.xwmc") + countIn(p, "*_*.xwmc.outdated") > 0L) {
                            out.add(p);
                        }
                    });
        } catch (Throwable ignored) {
        }
        out.sort((a, b) -> Long.compare(
                countIn(b, "*_*.xwmc") + countIn(b, "*_*.xwmc.outdated"),
                countIn(a, "*_*.xwmc") + countIn(a, "*_*.xwmc.outdated")
        ));
        return out;
    }

    private static List<Path> allDirsWith(Path root, String glob) {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root, 6)) {
            s.filter(p -> Files.isDirectory(p, new LinkOption[0]))
                    .filter(p -> !isBranchOrCaveDir(root, p))
                    .forEach(p -> {
                        if (countIn(p, glob) > 0L) {
                            out.add(p);
                        }
                    });
        } catch (Throwable ignored) {
        }
        out.sort((a, b) -> Long.compare(countIn(b, glob), countIn(a, glob)));
        return out;
    }

    private static long countIn(Path dir, String glob) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            long c = 0L;
            for (Path ignored : ds) {
                c++;
            }
            return c;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void enumerateRegions(Path dir, String glob, List<long[]> out, Set<Long> seen) {
        if (dir == null) {
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path f : ds) {
                String name = f.getFileName().toString();
                int u = name.indexOf('_');
                int dot = name.indexOf('.', u + 1);
                if (u <= 0 || dot <= u) {
                    continue;
                }
                try {
                    int rx = Integer.parseInt(name.substring(0, u));
                    int rz = Integer.parseInt(name.substring(u + 1, dot));
                    if (seen.add(key(rx, rz))) {
                        out.add(new long[]{rx, rz});
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Path gameDirectory(Minecraft client) {
        List<Path> candidates = new ArrayList<>();
        try {
            candidates.add(Paths.get(System.getProperty("user.dir")));
        } catch (Throwable ignored) {
        }
        try {
            candidates.add(FabricLoader.getInstance().getGameDir());
        } catch (Throwable ignored) {
        }
        try {
            Path cfg = FabricLoader.getInstance().getConfigDir();
            if (cfg != null && cfg.getParent() != null) {
                candidates.add(cfg.getParent());
            }
        } catch (Throwable ignored) {
        }
        for (Path p : candidates) {
            if (p == null) {
                continue;
            }
            if (Files.isDirectory(p.resolve("XaeroWorldMap"), new LinkOption[0])
                    || Files.isDirectory(p.resolve("xaero"), new LinkOption[0])
                    || Files.isDirectory(p.resolve("mods"), new LinkOption[0])) {
                return p;
            }
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private static Path xaeroRoot(Path gameDir) {
        if (gameDir == null) {
            return null;
        }
        String[] rels = new String[]{
                "XaeroWorldMap",
                "xaero/world-map",
                "xaero/worldmap",
                "xaero",
                "config/xaero/world-map"
        };
        for (String r : rels) {
            Path p = gameDir.resolve(r);
            if (Files.isDirectory(p, new LinkOption[0])) {
                return p;
            }
        }
        return null;
    }

    private static String dimensionFolder(ResourceLocation dimId) {
        if (dimId == null) {
            return "null";
        }
        String s = dimId.toString();
        if ("minecraft:overworld".equals(s)) {
            return "null";
        }
        if ("minecraft:the_nether".equals(s)) {
            return "DIM-1";
        }
        if ("minecraft:the_end".equals(s)) {
            return "DIM1";
        }
        return s.replace(':', '$');
    }
}
