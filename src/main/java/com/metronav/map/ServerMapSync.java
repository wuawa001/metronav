package com.metronav.map;

import com.metronav.I18n;
import com.metronav.MtrBridge;
import com.metronav.MtrLiveTracker;
import com.metronav.nav.LiveTrainInfo;
import com.metronav.nav.NavText;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端地图缓存自动同步客户端（通过 Plugin Channel {@code metronav:map}）。
 * 新玩家进服后无需额外端口或手动下载，自动按距离由近到远流式拉取服务端 Xaero Level-0 (.xwmc) 底图，
 * 按 CRC32 永久缓存至 {@code config/metronav-server-maps/<server>/<dim>/<world>/cache_1/}，
 * 下次进服 0 流量秒开，且无需安装 Xaero's World Map 即可使用 2D/3D 底图与跨城避障导航。
 */
public final class ServerMapSync {
    public static final ResourceLocation CHANNEL = new ResourceLocation("metronav", "map");
    public static final byte PKT_MANIFEST = 0x01;
    public static final byte PKT_REGION = 0x02;
    public static final byte PKT_LIVE_CHUNK = 0x03;
    public static final byte PKT_TRACK_CURVES = 0x04;
    public static final byte PKT_LIVE_TRAINS = 0x05;
    public static final byte PKT_LIVE_MARKERS = 0x06;
    public static final byte MARKER_PLAYER = 1;
    public static final byte MARKER_VEHICLE = 2;
    public static final byte MARKER_EVENT = 3;

    public static final class LiveMarker {
        public final byte kind;
        public final int x;
        public final int z;
        public final int rgb;
        public final String label;

        public LiveMarker(byte kind, int x, int z, int rgb, String label) {
            this.kind = kind;
            this.x = x;
            this.z = z;
            this.rgb = rgb;
            this.label = label == null ? "" : label;
        }
    }

    private static final int MAX_IN_FLIGHT = 2;
    private static final long REGION_TIMEOUT_MS = 15000L;
    private static final int MAX_RETRIES = 4;
    private static final int MAX_FAILED_ROUNDS = 3;
    private static final long FAILED_ROUND_COOLDOWN_MS = 30000L;
    private static final int MAX_REGION_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CHUNKS = 256;
    private static final int LIVE_MAGIC = 0x4D4E4C56; // "MNLV"
    private static final int TRACK_BUNDLE_MAGIC = 0x4D4E5453; // "MNTS"
    private static final int MAX_TRACK_UNCOMPRESSED = 8 * 1024 * 1024;
    public static final long MAX_TOTAL_CACHE_BYTES = 256L * 1024L * 1024L;

    private static final ServerMapSync INSTANCE = new ServerMapSync();

    public static ServerMapSync get() {
        return INSTANCE;
    }

    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "metronav-mapsync");
        t.setDaemon(true);
        return t;
    });

    @FunctionalInterface
    public interface ReadyCallback {
        void onRegionReady(int rx, int rz, Path file);
    }

    @FunctionalInterface
    public interface LivePatchCallback {
        void onLiveChunkPatch(int cx, int cz, int[] abgr, short[] heights);
    }

    @FunctionalInterface
    public interface TrackCurvesCallback {
        void onTrackCurvesReady(Map<String, List<double[]>> hopCurves, int bundleCrc);
    }

    @FunctionalInterface
    public interface LiveTrainsCallback {
        void onLiveTrainsReady(List<LiveTrainInfo> trains);
    }

    private volatile Consumer<byte[]> sender;
    private volatile ReadyCallback readyCallback;
    private volatile LivePatchCallback livePatchCallback;
    private volatile TrackCurvesCallback trackCurvesCallback;
    private volatile LiveTrainsCallback liveTrainsCallback;

    private final Object lock = new Object();
    private final AtomicInteger epoch = new AtomicInteger(0);

    private String sessionKey = "";
    private Path sessionDimDir = null;
    private volatile Path activeCacheDir = null;
    private long joinTimeMs = 0L;
    private int manifestAttempts = 0;
    private long lastManifestReqMs = 0L;
    private int trackReqAttempts = 0;
    private long lastTrackReqMs = 0L;
    private boolean trackBundleReceived = false;
    private volatile Map<String, List<double[]>> lastAppliedTrackHops = null;
    private volatile int lastAppliedTrackCrc = 0;
    private long lastTrackSelfHealMs = 0L;
    private int trackAsmCrc = 0;
    private int trackAsmTotal = 0;
    private byte[][] trackAsmChunks = null;
    private int trackAsmCount = 0;
    private volatile long lastLiveTrainsHeartbeatMs = 0L;
    private volatile java.util.List<LiveMarker> liveMarkers = java.util.Collections.emptyList();
    private volatile long liveMarkersUpdatedMs = 0L;
    private long lastPumpMs = 0L;
    private boolean manifestReceived = false;

    private int playerRx = 0;
    private int playerRz = 0;

    // 清单分片重组
    private String pendingWorldName = null;
    private int pendingTotalParts = 0;
    private final Set<Integer> receivedParts = new HashSet<>();
    private final Map<Long, ManifestEntry> pendingManifest = new HashMap<>();

    // 同步队列与在途状态
    private final List<ManifestEntry> pendingDownload = new ArrayList<>();
    private final List<ManifestEntry> failedRegions = new ArrayList<>();
    private int failedRound = 0;
    private long nextFailedRoundMs = 0L;
    private final Map<Long, InFlightState> inFlight = new ConcurrentHashMap<>();
    private final Map<Long, Integer> retries = new ConcurrentHashMap<>();
    private volatile int totalRegions = 0;
    private final AtomicInteger syncedRegions = new AtomicInteger(0);

    // 实时增量区块缓存（chunkKey -> LivePatch）
    private final Map<Long, LivePatch> livePatches = new ConcurrentHashMap<>();
    private volatile Path activeLiveFile = null;
    private volatile boolean liveDirtyDisk = false;
    private long lastLiveSaveMs = 0L;

    static final class LivePatch {
        final int cx;
        final int cz;
        final long updatedAtMs;
        final int[] abgr;
        final short[] heights;
        final byte[] compressed;

        LivePatch(int cx, int cz, long updatedAtMs, int[] abgr, short[] heights, byte[] compressed) {
            this.cx = cx;
            this.cz = cz;
            this.updatedAtMs = updatedAtMs;
            this.abgr = abgr;
            this.heights = heights;
            this.compressed = compressed;
        }
    }

    static final class ManifestEntry {
        final int rx;
        final int rz;
        final int size;
        final int crc32;

        ManifestEntry(int rx, int rz, int size, int crc32) {
            this.rx = rx;
            this.rz = rz;
            this.size = size;
            this.crc32 = crc32;
        }
    }

    static final class InFlightState {
        final ManifestEntry entry;
        final long startMs;
        volatile long lastActivityMs;
        int totalChunks = -1;
        int expectedCrc = 0;
        byte[][] chunks = null;
        int receivedCount = 0;

        InFlightState(ManifestEntry entry, long now) {
            this.entry = entry;
            this.startMs = now;
            this.lastActivityMs = now;
        }
    }

    private ServerMapSync() {
    }

    public static void setSender(Consumer<byte[]> packetSender) {
        INSTANCE.sender = packetSender;
    }

    /** 测试或自定义回调钩子；默认通知 MapCache.onServerRegionReady。 */
    void setReadyCallback(ReadyCallback cb) {
        this.readyCallback = cb;
    }

    void setLivePatchCallback(LivePatchCallback cb) {
        this.livePatchCallback = cb;
    }

    void setTrackCurvesCallback(TrackCurvesCallback cb) {
        this.trackCurvesCallback = cb;
    }

    void setLiveTrainsCallback(LiveTrainsCallback cb) {
        this.liveTrainsCallback = cb;
    }

    /** Sends a 1-byte subscription heartbeat at most every 1.5s while MapScreen is open (0 B/s when closed). */
    public void heartbeatLiveTrains() {
        if (this.sessionKey.isEmpty() || this.sender == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - this.lastLiveTrainsHeartbeatMs < 1500L) {
            return;
        }
        this.lastLiveTrainsHeartbeatMs = now;
        sendBytes(new byte[]{PKT_LIVE_TRAINS});
    }

    public boolean isRegionPending(int rx, int rz) {
        long rk = regionKey(rx, rz);
        if (this.inFlight.containsKey(rk)) return true;
        synchronized (this.lock) {
            for (ManifestEntry e : this.pendingDownload) {
                if (e.rx == rx && e.rz == rz) return true;
            }
        }
        return false;
    }

    /** 将本世界已同步的实时区块增量叠加到刚解码好的 512x512 区域像素与高度表中，保证不会被后到的底图覆盖。 */
    public boolean overlayLivePatchesOnRegion(int rx, int rz, int[] pixels512) {
        if (pixels512 == null || pixels512.length < 262144 || this.livePatches.isEmpty()) {
            return false;
        }
        boolean any = false;
        for (LivePatch p : this.livePatches.values()) {
            if ((p.cx >> 5) != rx || (p.cz >> 5) != rz) continue;
            int gx0 = (p.cx & 31) << 4;
            int gz0 = (p.cz & 31) << 4;
            for (int lz = 0; lz < 16; lz++) {
                int dstRow = ((gz0 + lz) << 9) | gx0;
                int srcRow = lz << 4;
                System.arraycopy(p.abgr, srcRow, pixels512, dstRow, 16);
            }
            XaeroRegionReader.patchChunkHeight(p.cx, p.cz, p.heights);
            any = true;
        }
        return any;
    }

    /** 供测试直接初始化会话目录，绕过 Minecraft 单例。 */
    void startManualSession(Path dimDir, int startRx, int startRz) {
        synchronized (this.lock) {
            resetLocked();
            this.sessionKey = "manual";
            this.sessionDimDir = dimDir;
            this.activeCacheDir = resolveCachedWorldDir(dimDir);
            this.joinTimeMs = System.currentTimeMillis();
            this.playerRx = startRx;
            this.playerRz = startRz;
        }
    }

    /** 手动刷新入口：重拉失败/停滞底图区域并补拉缺失轨道曲线。 */
    public void requestManualResync() {
        boolean sendManifest = false;
        Path trackDir = null;
        synchronized (this.lock) {
            if (this.sessionKey.isEmpty()) {
                return;
            }
            if (!this.failedRegions.isEmpty()) {
                this.pendingDownload.addAll(this.failedRegions);
                this.failedRegions.clear();
            }
            for (InFlightState st : this.inFlight.values()) {
                st.lastActivityMs = 0L;
            }
            this.retries.clear();
            this.failedRound = 0;
            this.nextFailedRoundMs = 0L;
            if (!this.manifestReceived) {
                this.manifestAttempts = 0;
                this.lastManifestReqMs = 0L;
                sendManifest = true;
            }
            this.trackBundleReceived = false;
            this.trackReqAttempts = 0;
            this.lastTrackReqMs = 0L;
            trackDir = this.sessionDimDir;
        }
        if (sendManifest) {
            sendBytes(new byte[]{PKT_MANIFEST});
        }
        requestTrackCurves(trackDir);
        pumpRequests(System.currentTimeMillis());
    }

    public int getTotalRegions() {
        return this.totalRegions;
    }

    public int getSyncedRegions() {
        return this.syncedRegions.get();
    }

    /** 同步进行中时返回简洁状态提示；空闲或已完成时返回 null。 */
    public String getSyncHint() {
        int tot = this.totalRegions;
        int done = this.syncedRegions.get();
        if (tot > 0 && done < tot && (!this.pendingDownload.isEmpty() || !this.inFlight.isEmpty())) {
            return I18n.tr("metronav.sync.hint", done, tot);
        }
        return null;
    }

    /** 返回当前服务器+维度的本地服务端地图缓存目录（若已有至少 1 个 .xwmc 文件）。 */
    public Path getActiveCacheDir(Minecraft client) {
        Path dir = this.activeCacheDir;
        if (dir != null && Files.isDirectory(dir, new LinkOption[0])) {
            return dir;
        }
        if (client == null || client.level == null || client.getSingleplayerServer() != null) {
            return null;
        }
        ServerData srv = client.getCurrentServer();
        if (srv == null || srv.ip == null || srv.ip.isEmpty()) {
            return null;
        }
        Path dimDir = resolveDimDir(client, srv.ip);
        return resolveCachedWorldDir(dimDir);
    }

    public void tick(Minecraft client) {
        if (client == null || client.level == null || client.player == null || client.getSingleplayerServer() != null) {
            if (!this.sessionKey.isEmpty()) {
                synchronized (this.lock) {
                    resetLocked();
                }
            }
            return;
        }
        ServerData srv = client.getCurrentServer();
        if (srv == null || srv.ip == null || srv.ip.isEmpty()) {
            return;
        }

        this.playerRx = Math.floorDiv((int) Math.floor(client.player.getX()), 512);
        this.playerRz = Math.floorDiv((int) Math.floor(client.player.getZ()), 512);

        String dimStr = client.level.dimension() != null
                ? client.level.dimension().location().toString()
                : "overworld";
        String key = srv.ip.trim() + "|" + dimStr + "@" + System.identityHashCode(client.level);
        long now = System.currentTimeMillis();

        boolean shouldReqManifest = false;
        boolean shouldReqTracks = false;
        Path trackDimDir = null;
        synchronized (this.lock) {
            if (!key.equals(this.sessionKey)) {
                resetLocked();
                this.sessionKey = key;
                this.sessionDimDir = resolveDimDir(client, srv.ip);
                this.activeCacheDir = resolveCachedWorldDir(this.sessionDimDir);
                this.joinTimeMs = now;
            }
            if (!this.manifestReceived && this.manifestAttempts < 3) {
                long delay = this.manifestAttempts == 0 ? 500L
                        : (this.manifestAttempts == 1 ? 2500L : 6000L);
                if (now - this.joinTimeMs >= delay && now - this.lastManifestReqMs >= 1500L) {
                    this.manifestAttempts++;
                    this.lastManifestReqMs = now;
                    shouldReqManifest = true;
                }
            }
            if (!this.trackBundleReceived && this.trackReqAttempts < 6) {
                long tDelay = switch (this.trackReqAttempts) {
                    case 0 -> 1200L;
                    case 1 -> 4500L;
                    case 2 -> 9000L;
                    case 3 -> 20000L;
                    case 4 -> 40000L;
                    default -> 75000L;
                };
                if (now - this.joinTimeMs >= tDelay && now - this.lastTrackReqMs >= 2000L) {
                    this.trackReqAttempts++;
                    this.lastTrackReqMs = now;
                    shouldReqTracks = true;
                    trackDimDir = this.sessionDimDir;
                }
            } else if (this.trackBundleReceived && now - this.lastTrackSelfHealMs >= 3000L) {
                this.lastTrackSelfHealMs = now;
                if (MtrBridge.available() && MtrBridge.cachedTrackHopCount() == 0) {
                    Map<String, List<double[]>> cachedHops = this.lastAppliedTrackHops;
                    int cachedCrc = this.lastAppliedTrackCrc;
                    if (cachedHops != null && !cachedHops.isEmpty()) {
                        MtrBridge.importServerTrackCurves(cachedHops, cachedCrc);
                    } else {
                        this.trackBundleReceived = false;
                        this.trackReqAttempts = 0;
                        this.lastTrackReqMs = now;
                        shouldReqTracks = true;
                        trackDimDir = this.sessionDimDir;
                    }
                }
            }
        }
        if (shouldReqManifest) {
            sendBytes(new byte[]{PKT_MANIFEST});
        }
        if (shouldReqTracks) {
            requestTrackCurves(trackDimDir);
        }
        if (now - this.lastPumpMs >= 100L) {
            this.lastPumpMs = now;
            pumpRequests(now);
        }
        if (this.liveDirtyDisk && now - this.lastLiveSaveMs >= 5000L) {
            this.lastLiveSaveMs = now;
            this.liveDirtyDisk = false;
            Path lf = this.activeLiveFile;
            int curEp = this.epoch.get();
            if (lf != null) {
                IO_EXEC.submit(() -> saveLiveFile(curEp, lf));
            }
        }
    }

    public void onPacketReceived(byte[] payload) {
        if (payload == null || payload.length < 1) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            byte type = in.readByte();
            if (type == PKT_MANIFEST) {
                handleManifestPart(in);
            } else if (type == PKT_REGION) {
                handleRegionChunk(in);
            } else if (type == PKT_LIVE_CHUNK) {
                handleLiveChunkPacket(in);
            } else if (type == PKT_TRACK_CURVES) {
                handleTrackCurvesChunk(in);
            } else if (type == PKT_LIVE_TRAINS) {
                handleLiveTrainsPacket(payload);
            } else if (type == PKT_LIVE_MARKERS) {
                handleLiveMarkersPacket(payload);
            }
        } catch (Throwable ignored) {
        }
    }

    public List<LiveMarker> liveMarkers() {
        if (System.currentTimeMillis() - this.liveMarkersUpdatedMs > 8000L) {
            return java.util.Collections.emptyList();
        }
        return this.liveMarkers;
    }

    private void handleLiveMarkersPacket(byte[] payload) {
        List<LiveMarker> decoded = decodeLiveMarkersPacket(payload);
        if (decoded != null) {
            this.liveMarkers = decoded;
            this.liveMarkersUpdatedMs = System.currentTimeMillis();
        }
    }

    public static List<LiveMarker> decodeLiveMarkersPacket(byte[] payload) {
        if (payload == null || payload.length < 4) return null;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            byte type = in.readByte();
            if (type != PKT_LIVE_MARKERS) return null;
            int ver = in.readUnsignedByte();
            if (ver != 1) return null;
            int count = in.readUnsignedShort();
            if (count > 128) return null;
            if (count == 0) return java.util.Collections.emptyList();
            List<LiveMarker> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte kind = in.readByte();
                int x = in.readInt();
                int z = in.readInt();
                int rgb = in.readInt() & 0xFFFFFF;
                String lbl = NavText.sanitizeDisplayText(in.readUTF(), 32);
                out.add(new LiveMarker(kind, x, z, rgb, lbl));
            }
            return java.util.Collections.unmodifiableList(out);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void handleManifestPart(DataInputStream in) throws Exception {
        String worldName = sanitizeSegment(in.readUTF());
        int partIdx = in.readUnsignedShort();
        int totalParts = in.readUnsignedShort();
        int count = in.readUnsignedShort();
        if (totalParts < 1 || totalParts > 64 || partIdx >= totalParts || count > 4096) {
            return;
        }

        List<ManifestEntry> batch = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int rx = in.readShort();
            int rz = in.readShort();
            int size = in.readInt();
            int crc32 = in.readInt();
            if (size >= 16 && size <= MAX_REGION_BYTES) {
                batch.add(new ManifestEntry(rx, rz, size, crc32));
            }
        }

        List<ManifestEntry> completeList = null;
        Path dimDir;
        int curEpoch;
        synchronized (this.lock) {
            if (this.sessionDimDir == null) {
                return;
            }
            if (!worldName.equals(this.pendingWorldName) || totalParts != this.pendingTotalParts) {
                this.pendingWorldName = worldName;
                this.pendingTotalParts = totalParts;
                this.receivedParts.clear();
                this.pendingManifest.clear();
            }
            for (ManifestEntry e : batch) {
                this.pendingManifest.put(regionKey(e.rx, e.rz), e);
            }
            this.receivedParts.add(partIdx);
            if (this.receivedParts.size() < totalParts) {
                return;
            }
            this.manifestReceived = true;
            completeList = new ArrayList<>(this.pendingManifest.values());
            this.pendingManifest.clear();
            this.receivedParts.clear();
            dimDir = this.sessionDimDir;
            curEpoch = this.epoch.get();
        }

        final List<ManifestEntry> entries = completeList;
        final String wName = worldName;
        IO_EXEC.submit(() -> reconcileManifest(curEpoch, dimDir, wName, entries));
    }

    private void reconcileManifest(int expectedEpoch, Path dimDir, String worldName, List<ManifestEntry> entries) {
        if (this.epoch.get() != expectedEpoch) {
            return;
        }
        Path cacheDir = dimDir.resolve(worldName).resolve("cache_1");
        try {
            Files.createDirectories(cacheDir);
            Files.writeString(dimDir.resolve("last_world.txt"), worldName, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return;
        }

        this.activeCacheDir = cacheDir;
        Path serverRoot = dimDir.getParent();
        Path cacheRoot = serverRoot != null ? serverRoot.getParent() : null;
        if (cacheRoot != null && "metronav-server-maps".equals(String.valueOf(cacheRoot.getFileName()))) {
            pruneCacheRootIfNeeded(cacheRoot, MAX_TOTAL_CACHE_BYTES, dimDir.resolve(worldName));
        }
        Path liveFile = dimDir.resolve(worldName).resolve("live.mnd");
        this.activeLiveFile = liveFile;
        long maxLiveTs = loadLocalLiveFile(liveFile);
        this.totalRegions = entries.size();
        this.syncedRegions.set(0);

        List<ManifestEntry> missing = new ArrayList<>();
        List<Path> alreadyValid = new ArrayList<>();
        List<ManifestEntry> alreadyEntries = new ArrayList<>();
        for (ManifestEntry e : entries) {
            if (this.epoch.get() != expectedEpoch) {
                return;
            }
            Path f = cacheDir.resolve(e.rx + "_" + e.rz + ".xwmc");
            if (isValidCachedFile(f, e.size, e.crc32)) {
                this.syncedRegions.incrementAndGet();
                alreadyValid.add(f);
                alreadyEntries.add(e);
            } else {
                missing.add(e);
            }
        }

        synchronized (this.lock) {
            if (this.epoch.get() != expectedEpoch) {
                return;
            }
            this.pendingDownload.clear();
            this.inFlight.clear();
            this.retries.clear();
            this.pendingDownload.addAll(missing);
        }

        System.out.println("[MetroNav] Server map manifest (" + worldName + "): total=" + entries.size()
                + " cached=" + alreadyValid.size() + " toDownload=" + missing.size());

        // 通知已命中本地缓存的区域（保证无 Xaero 玩家或首次切换时立即加载）
        for (int i = 0; i < alreadyEntries.size(); i++) {
            ManifestEntry e = alreadyEntries.get(i);
            notifyReady(e.rx, e.rz, alreadyValid.get(i));
        }
        // 将本地已持久化的实时增量叠加到已就绪区域，并向服务端请求离线期间的新变更
        for (LivePatch lp : this.livePatches.values()) {
            notifyLivePatch(lp.cx, lp.cz, lp.abgr, lp.heights);
        }
        requestLivePatchesSince(maxLiveTs);

        pumpRequests(System.currentTimeMillis());
    }

    private void requestLivePatchesSince(long sinceTs) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(9);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(PKT_LIVE_CHUNK);
            out.writeLong(sinceTs);
            out.flush();
            sendBytes(baos.toByteArray());
        } catch (Throwable ignored) {
        }
    }

    private void handleLiveChunkPacket(DataInputStream in) throws Exception {
        int cx = in.readInt();
        int cz = in.readInt();
        long updatedAtMs = in.readLong();
        int compLen = in.readUnsignedShort();
        if (compLen <= 0 || compLen > 4096) {
            return;
        }
        byte[] comp = new byte[compLen];
        in.readFully(comp);

        int[] abgr = new int[256];
        short[] heights = new short[256];
        if (!decompressChunkPatch(comp, abgr, heights)) {
            return;
        }

        long ck = regionKey(cx, cz);
        LivePatch prev = this.livePatches.get(ck);
        if (prev != null && prev.updatedAtMs > updatedAtMs) {
            return;
        }
        this.livePatches.put(ck, new LivePatch(cx, cz, updatedAtMs, abgr, heights, comp));
        this.liveDirtyDisk = true;
        notifyLivePatch(cx, cz, abgr, heights);
    }

    private static boolean decompressChunkPatch(byte[] compressed, int[] outAbgr, short[] outHeights) {
        Inflater inf = new Inflater();
        byte[] raw = new byte[256 * 6];
        try {
            inf.setInput(compressed);
            int off = 0;
            while (off < raw.length && !inf.finished()) {
                int n = inf.inflate(raw, off, raw.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off != raw.length) {
                return false;
            }
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            for (int i = 0; i < 256; i++) {
                outAbgr[i] = in.readInt();
                outHeights[i] = in.readShort();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            inf.end();
        }
    }

    private long loadLocalLiveFile(Path file) {
        this.livePatches.clear();
        long maxTs = 0L;
        if (file == null || !Files.isRegularFile(file, new LinkOption[0])) {
            return 0L;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            int magic = in.readInt();
            int ver = in.readUnsignedShort();
            int count = in.readInt();
            if (magic != LIVE_MAGIC || ver != 1 || count < 0 || count > 20000) {
                return 0L;
            }
            for (int i = 0; i < count; i++) {
                int cx = in.readInt();
                int cz = in.readInt();
                long ts = in.readLong();
                int len = in.readUnsignedShort();
                if (len <= 0 || len > 4096) break;
                byte[] comp = new byte[len];
                in.readFully(comp);
                int[] abgr = new int[256];
                short[] heights = new short[256];
                if (decompressChunkPatch(comp, abgr, heights)) {
                    this.livePatches.put(regionKey(cx, cz), new LivePatch(cx, cz, ts, abgr, heights, comp));
                    if (ts > maxTs) maxTs = ts;
                }
            }
        } catch (Throwable ignored) {
        }
        return maxTs;
    }

    private void saveLiveFile(int expectedEpoch, Path target) {
        if (this.epoch.get() != expectedEpoch || target == null) return;
        try {
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            List<LivePatch> snap = new ArrayList<>(this.livePatches.values());
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16 + snap.size() * 640);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(LIVE_MAGIC);
            out.writeShort(1);
            out.writeInt(snap.size());
            for (LivePatch p : snap) {
                out.writeInt(p.cx);
                out.writeInt(p.cz);
                out.writeLong(p.updatedAtMs);
                out.writeShort(p.compressed.length);
                out.write(p.compressed);
            }
            out.flush();
            Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
            Files.write(tmp, baos.toByteArray());
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable ignored) {
        }
    }

    private void requestTrackCurves(Path dimDir) {
        int knownCrc = 0;
        try {
            // 仅当本地轨道缓存已完整匹配记录条数（或旧格式 >=20 条）时才上报已知 CRC，避免 1 条局部轨道误导服务端跳过全部 150 条曲线
            int localHops = MtrBridge.cachedTrackHopCount();
            if (dimDir != null && localHops > 0) {
                Path marker = dimDir.resolve("track_curves.crc");
                if (Files.isRegularFile(marker, new LinkOption[0])) {
                    String raw = Files.readString(marker, StandardCharsets.UTF_8).trim();
                    if (!raw.isEmpty()) {
                        int colon = raw.indexOf(':');
                        String hexPart = colon > 0 ? raw.substring(0, colon) : raw;
                        int expectedCount = 20;
                        if (colon > 0 && colon + 1 < raw.length()) {
                            expectedCount = Math.max(1, Integer.parseInt(raw.substring(colon + 1).trim()));
                        }
                        if (localHops >= expectedCount) {
                            knownCrc = (int) Long.parseLong(hexPart.trim(), 16);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            knownCrc = 0;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(5);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(PKT_TRACK_CURVES);
            out.writeInt(knownCrc);
            out.flush();
            sendBytes(baos.toByteArray());
        } catch (Throwable ignored) {
        }
    }

    private void handleTrackCurvesChunk(DataInputStream in) throws Exception {
        int crc32 = in.readInt();
        int chunkIdx = in.readUnsignedShort();
        int totalChunks = in.readUnsignedShort();
        int dataLen = in.readUnsignedShort();
        if (totalChunks < 1 || totalChunks > MAX_CHUNKS || chunkIdx >= totalChunks || dataLen <= 0 || dataLen > 24000) {
            return;
        }
        byte[] slice = new byte[dataLen];
        in.readFully(slice);

        byte[] assembled = null;
        int curEpoch;
        Path dimDir;
        synchronized (this.lock) {
            curEpoch = this.epoch.get();
            dimDir = this.sessionDimDir;
            if (this.trackAsmChunks == null || this.trackAsmCrc != crc32 || this.trackAsmTotal != totalChunks) {
                this.trackAsmCrc = crc32;
                this.trackAsmTotal = totalChunks;
                this.trackAsmChunks = new byte[totalChunks][];
                this.trackAsmCount = 0;
            }
            if (this.trackAsmChunks[chunkIdx] == null) {
                this.trackAsmChunks[chunkIdx] = slice;
                this.trackAsmCount++;
            }
            if (this.trackAsmCount == this.trackAsmTotal) {
                int totalLen = 0;
                for (byte[] ch : this.trackAsmChunks) {
                    if (ch == null) return;
                    totalLen += ch.length;
                }
                if (totalLen > 0 && totalLen <= MAX_REGION_BYTES) {
                    assembled = new byte[totalLen];
                    int pos = 0;
                    for (byte[] ch : this.trackAsmChunks) {
                        System.arraycopy(ch, 0, assembled, pos, ch.length);
                        pos += ch.length;
                    }
                }
                this.trackAsmChunks = null;
                this.trackAsmCount = 0;
                this.trackAsmTotal = 0;
            }
        }

        if (assembled != null) {
            final byte[] compBytes = assembled;
            final int expectedCrc = crc32;
            final int fEpoch = curEpoch;
            final Path fDimDir = dimDir;
            IO_EXEC.submit(() -> applyServerTrackBundle(fEpoch, fDimDir, expectedCrc, compBytes));
        }
    }

    private void applyServerTrackBundle(int expectedEpoch, Path dimDir, int expectedCrc, byte[] compressed) {
        if (this.epoch.get() != expectedEpoch || compressed == null || compressed.length == 0) {
            return;
        }
        CRC32 crc = new CRC32();
        crc.update(compressed);
        if ((int) crc.getValue() != expectedCrc) {
            return;
        }
        Map<String, List<double[]>> hops = decodeTrackCurvesBundle(compressed);
        if (hops == null || hops.isEmpty() || this.epoch.get() != expectedEpoch) {
            return;
        }
        TrackCurvesCallback cb = this.trackCurvesCallback;
        int imported = 0;
        if (cb != null) {
            cb.onTrackCurvesReady(hops, expectedCrc);
            imported = hops.size();
        } else {
            try {
                imported = MtrBridge.importServerTrackCurves(hops, expectedCrc);
            } catch (Throwable ignored) {
                imported = 0;
            }
        }
        if (imported <= 0 || this.epoch.get() != expectedEpoch) {
            return;
        }
        synchronized (this.lock) {
            if (this.epoch.get() != expectedEpoch) {
                return;
            }
            this.trackBundleReceived = true;
            this.lastAppliedTrackHops = hops;
            this.lastAppliedTrackCrc = expectedCrc;
        }
        if (dimDir != null) {
            try {
                Files.createDirectories(dimDir);
                Files.writeString(dimDir.resolve("track_curves.crc"),
                        Integer.toHexString(expectedCrc) + ":" + imported, StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
            }
        }
    }

    static Map<String, List<double[]>> decodeTrackCurvesBundle(byte[] compressed) {
        Inflater inf = new Inflater();
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        try {
            inf.setInput(compressed);
            while (!inf.finished() && rawOut.size() < MAX_TRACK_UNCOMPRESSED) {
                int n = inf.inflate(buf);
                if (n <= 0) break;
                rawOut.write(buf, 0, n);
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            inf.end();
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(rawOut.toByteArray()))) {
            int magic = in.readInt();
            int ver = in.readUnsignedShort();
            int count = in.readInt();
            if (magic != TRACK_BUNDLE_MAGIC || ver != 1 || count < 0 || count > 8000) {
                return null;
            }
            Map<String, List<double[]>> map = new HashMap<>(count * 2 + 1);
            for (int i = 0; i < count; i++) {
                long pA = in.readLong();
                long pB = in.readLong();
                int pc = in.readUnsignedShort();
                if (pc < 2 || pc > 2048) return null;
                List<double[]> pts = new ArrayList<>(pc);
                boolean valid = true;
                for (int k = 0; k < pc; k++) {
                    double x = in.readDouble();
                    double y = in.readDouble();
                    double z = in.readDouble();
                    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                        valid = false;
                    }
                    pts.add(new double[]{x, y, z});
                }
                if (valid && pA != 0L && pB != 0L && pA != pB) {
                    map.put(pA + "->" + pB, pts);
                }
            }
            return map;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void handleLiveTrainsPacket(byte[] payload) {
        if (payload == null || payload.length < 3) return;
        byte flag = payload[1];
        byte[] raw;
        if (flag == 1) {
            Inflater inf = new Inflater();
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[1024];
            try {
                inf.setInput(payload, 2, payload.length - 2);
                while (!inf.finished() && out.size() < 256 * 1024) {
                    int n = inf.inflate(buf);
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                }
                raw = out.toByteArray();
            } catch (Throwable ignored) {
                return;
            } finally {
                inf.end();
            }
        } else {
            raw = new byte[payload.length - 2];
            System.arraycopy(payload, 2, raw, 0, raw.length);
        }

        long now = System.currentTimeMillis();
        List<LiveTrainInfo> parsed;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            int ver = in.readUnsignedShort();
            int count = in.readUnsignedShort();
            if (ver != 1 || count < 0 || count > 512) return;
            parsed = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                long id = in.readLong();
                double x = in.readDouble();
                double z = in.readDouble();
                double speedMps = in.readFloat();
                float rawDist = in.readFloat();
                double distToStop = rawDist >= 0.0f ? rawDist : Double.NaN;
                int color = in.readInt();
                long routeId = in.readLong();
                int flags = in.readUnsignedByte();
                boolean doorsOpen = (flags & 1) != 0;
                boolean manual = (flags & 2) != 0;
                boolean closeToDepot = (flags & 4) != 0;
                int carCount = in.readUnsignedShort();
                int passengers = in.readUnsignedShort();
                long deviationMs = in.readInt();
                String routeName = NavText.sanitizeDisplayText(in.readUTF(), 48);
                String dest = NavText.sanitizeDisplayText(LiveTrainInfo.cleanDisplayName(in.readUTF()), 48);
                String curSt = NavText.sanitizeDisplayText(LiveTrainInfo.cleanDisplayName(in.readUTF()), 48);
                String nextSt = NavText.sanitizeDisplayText(LiveTrainInfo.cleanDisplayName(in.readUTF()), 48);
                LiveTrainInfo.Status status = LiveTrainInfo.classifyStatus(
                        speedMps, doorsOpen, manual, closeToDepot, distToStop);
                parsed.add(new LiveTrainInfo(
                        id, x, z, 0.0, 0.0, 0.0, 0.0, now,
                        color, routeId, routeName, dest,
                        curSt, nextSt, speedMps, speedMps * 3.6,
                        status, doorsOpen, manual, false,
                        carCount, passengers, deviationMs, distToStop
                ));
            }
        } catch (Throwable ignored) {
            return;
        }

        LiveTrainsCallback cb = this.liveTrainsCallback;
        if (cb != null) {
            cb.onLiveTrainsReady(parsed);
            return;
        }
        try {
            MtrLiveTracker.onServerLiveTrainsSnapshot(parsed);
        } catch (Throwable ignored) {
        }
    }

    private void notifyLivePatch(int cx, int cz, int[] abgr, short[] heights) {
        LivePatchCallback cb = this.livePatchCallback;
        if (cb != null) {
            cb.onLiveChunkPatch(cx, cz, abgr, heights);
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                mc.execute(() -> MapCache.get().applyLiveChunkPatch(mc, cx, cz, abgr, heights));
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleRegionChunk(DataInputStream in) throws Exception {
        int rx = in.readShort();
        int rz = in.readShort();
        int crc32 = in.readInt();
        int chunkIdx = in.readUnsignedShort();
        int totalChunks = in.readUnsignedShort();
        int dataLen = in.readUnsignedShort();
        if (totalChunks < 1 || totalChunks > MAX_CHUNKS || chunkIdx >= totalChunks || dataLen > 24000) {
            return;
        }
        byte[] slice = new byte[dataLen];
        in.readFully(slice);

        long rKey = regionKey(rx, rz);
        InFlightState st = this.inFlight.get(rKey);
        if (st == null) {
            return;
        }

        byte[] assembled = null;
        int curEpoch = this.epoch.get();
        Path cacheDir = this.activeCacheDir;
        synchronized (st) {
            st.lastActivityMs = System.currentTimeMillis();
            if (st.chunks == null || st.totalChunks != totalChunks || st.expectedCrc != crc32) {
                st.totalChunks = totalChunks;
                st.expectedCrc = crc32;
                st.chunks = new byte[totalChunks][];
                st.receivedCount = 0;
            }
            if (st.chunks[chunkIdx] == null) {
                st.chunks[chunkIdx] = slice;
                st.receivedCount++;
            }
            if (st.receivedCount == st.totalChunks) {
                int totalLen = 0;
                for (byte[] ch : st.chunks) {
                    if (ch == null) return;
                    totalLen += ch.length;
                }
                if (totalLen < 16 || totalLen > MAX_REGION_BYTES) {
                    this.inFlight.remove(rKey);
                    requeueIfAllowed(st.entry);
                    pumpRequests(System.currentTimeMillis());
                    return;
                }
                assembled = new byte[totalLen];
                int pos = 0;
                for (byte[] ch : st.chunks) {
                    System.arraycopy(ch, 0, assembled, pos, ch.length);
                    pos += ch.length;
                }
            }
        }

        if (assembled != null && cacheDir != null) {
            this.inFlight.remove(rKey);
            final byte[] finalBytes = assembled;
            final int expectedCrc = crc32;
            final ManifestEntry entry = st.entry;
            IO_EXEC.submit(() -> saveAssembledRegion(curEpoch, cacheDir, entry, expectedCrc, finalBytes));
            pumpRequests(System.currentTimeMillis());
        }
    }

    private void saveAssembledRegion(int expectedEpoch, Path cacheDir, ManifestEntry entry, int expectedCrc, byte[] data) {
        if (this.epoch.get() != expectedEpoch) {
            return;
        }
        CRC32 crc = new CRC32();
        crc.update(data);
        if ((entry.size > 0 && data.length != entry.size) || (int) crc.getValue() != expectedCrc) {
            // 长度或 CRC32 校验失败则重新排队（最多重试 MAX_RETRIES 次）
            requeueIfAllowed(entry);
            return;
        }
        try {
            Files.createDirectories(cacheDir);
            Path target = cacheDir.resolve(entry.rx + "_" + entry.rz + ".xwmc");
            Path tmp = cacheDir.resolve(entry.rx + "_" + entry.rz + ".xwmc.tmp");
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            this.syncedRegions.incrementAndGet();
            notifyReady(entry.rx, entry.rz, target);
        } catch (Throwable t) {
            requeueIfAllowed(entry);
        }
    }

    private void requeueIfAllowed(ManifestEntry entry) {
        long rKey = regionKey(entry.rx, entry.rz);
        int tries = this.retries.merge(rKey, 1, Integer::sum);
        synchronized (this.lock) {
            if (tries <= MAX_RETRIES) {
                this.pendingDownload.add(entry);
            } else {
                this.failedRegions.add(entry);
            }
        }
    }

    void pumpRequests(long now) {
        // 1. 对超时在途请求保留已收分片并原地重发，超出重试次数才转入冷却队列等待下一轮续传
        List<ManifestEntry> toSend = new ArrayList<>();
        for (Iterator<Map.Entry<Long, InFlightState>> it = this.inFlight.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, InFlightState> e = it.next();
            InFlightState st = e.getValue();
            if (now - st.lastActivityMs > REGION_TIMEOUT_MS) {
                long rKey = e.getKey();
                int tries = this.retries.merge(rKey, 1, Integer::sum);
                if (tries <= MAX_RETRIES) {
                    st.lastActivityMs = now;
                    toSend.add(st.entry);
                } else {
                    it.remove();
                    synchronized (this.lock) {
                        this.failedRegions.add(st.entry);
                    }
                }
            }
        }

        // 2. 若本轮已空且存在失败区域，冷却后自动发起下一轮续传（最多 MAX_FAILED_ROUNDS 轮）
        int pRx = this.playerRx;
        int pRz = this.playerRz;
        synchronized (this.lock) {
            if (this.pendingDownload.isEmpty() && this.inFlight.isEmpty()
                    && !this.failedRegions.isEmpty() && this.failedRound < MAX_FAILED_ROUNDS) {
                if (this.nextFailedRoundMs == 0L) {
                    this.nextFailedRoundMs = now + FAILED_ROUND_COOLDOWN_MS;
                } else if (now >= this.nextFailedRoundMs) {
                    this.failedRound++;
                    this.nextFailedRoundMs = 0L;
                    this.retries.clear();
                    this.pendingDownload.addAll(this.failedRegions);
                    this.failedRegions.clear();
                }
            }

            // 3. 始终挑距离玩家当前位置最近的待同步区域，最多保持 MAX_IN_FLIGHT 个并发
            while (this.inFlight.size() < MAX_IN_FLIGHT && !this.pendingDownload.isEmpty()) {
                int bestIdx = 0;
                long bestDist = Long.MAX_VALUE;
                for (int i = 0; i < this.pendingDownload.size(); i++) {
                    ManifestEntry cand = this.pendingDownload.get(i);
                    long dx = cand.rx - pRx;
                    long dz = cand.rz - pRz;
                    long d2 = dx * dx + dz * dz;
                    if (d2 < bestDist) {
                        bestDist = d2;
                        bestIdx = i;
                    }
                }
                ManifestEntry picked = this.pendingDownload.remove(bestIdx);
                long rKey = regionKey(picked.rx, picked.rz);
                this.inFlight.put(rKey, new InFlightState(picked, now));
                toSend.add(picked);
            }
        }

        for (ManifestEntry e : toSend) {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(5);
                DataOutputStream out = new DataOutputStream(baos);
                out.writeByte(PKT_REGION);
                out.writeShort(e.rx);
                out.writeShort(e.rz);
                out.flush();
                sendBytes(baos.toByteArray());
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyReady(int rx, int rz, Path file) {
        ReadyCallback cb = this.readyCallback;
        if (cb != null) {
            cb.onRegionReady(rx, rz, file);
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                mc.execute(() -> MapCache.get().onServerRegionReady(mc, rx, rz, file));
            }
        } catch (Throwable ignored) {
        }
    }

    private void sendBytes(byte[] bytes) {
        Consumer<byte[]> s = this.sender;
        if (s != null && bytes != null && bytes.length > 0) {
            try {
                s.accept(bytes);
            } catch (Throwable ignored) {
            }
        }
    }

    private void resetLocked() {
        this.epoch.incrementAndGet();
        this.sessionKey = "";
        this.sessionDimDir = null;
        this.activeCacheDir = null;
        this.joinTimeMs = 0L;
        this.manifestAttempts = 0;
        this.lastManifestReqMs = 0L;
        this.trackReqAttempts = 0;
        this.lastTrackReqMs = 0L;
        this.trackBundleReceived = false;
        this.lastAppliedTrackHops = null;
        this.lastAppliedTrackCrc = 0;
        this.lastTrackSelfHealMs = 0L;
        this.trackAsmCrc = 0;
        this.trackAsmTotal = 0;
        this.trackAsmChunks = null;
        this.trackAsmCount = 0;
        this.lastLiveTrainsHeartbeatMs = 0L;
        this.liveMarkers = java.util.Collections.emptyList();
        this.liveMarkersUpdatedMs = 0L;
        this.manifestReceived = false;
        this.pendingWorldName = null;
        this.pendingTotalParts = 0;
        this.receivedParts.clear();
        this.pendingManifest.clear();
        this.pendingDownload.clear();
        this.failedRegions.clear();
        this.failedRound = 0;
        this.nextFailedRoundMs = 0L;
        this.inFlight.clear();
        this.retries.clear();
        this.totalRegions = 0;
        this.syncedRegions.set(0);
        this.livePatches.clear();
        this.activeLiveFile = null;
        this.liveDirtyDisk = false;
    }

    private static boolean isValidCachedFile(Path f, int expectedSize, int expectedCrc) {
        try {
            if (!Files.isRegularFile(f, new LinkOption[0])) return false;
            if (Files.size(f) != expectedSize) return false;
            byte[] data = Files.readAllBytes(f);
            CRC32 crc = new CRC32();
            crc.update(data);
            return (int) crc.getValue() == expectedCrc;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Path resolveDimDir(Minecraft client, String serverIp) {
        Path gameDir = null;
        try {
            if (client != null && client.gameDirectory != null) {
                gameDir = client.gameDirectory.toPath();
            }
        } catch (Throwable ignored) {
        }
        if (gameDir == null) {
            gameDir = Paths.get(System.getProperty("user.dir", "."));
        }
        String dim = (client != null && client.level != null && client.level.dimension() != null)
                ? client.level.dimension().location().getPath()
                : "overworld";
        return gameDir.resolve("config")
                .resolve("metronav-server-maps")
                .resolve(sanitizeSegment(serverIp))
                .resolve(sanitizeSegment(dim));
    }

    private static Path resolveCachedWorldDir(Path dimDir) {
        if (dimDir == null || !Files.isDirectory(dimDir, new LinkOption[0])) {
            return null;
        }
        try {
            Path marker = dimDir.resolve("last_world.txt");
            if (Files.isRegularFile(marker, new LinkOption[0])) {
                String w = sanitizeSegment(Files.readString(marker, StandardCharsets.UTF_8).trim());
                Path c = dimDir.resolve(w).resolve("cache_1");
                if (Files.isDirectory(c, new LinkOption[0])) {
                    return c;
                }
            }
        } catch (Throwable ignored) {
        }
        Path def = dimDir.resolve("world").resolve("cache_1");
        return Files.isDirectory(def, new LinkOption[0]) ? def : null;
    }

    private static String sanitizeSegment(String raw) {
        if (raw == null || raw.isEmpty()) return "default";
        String s = raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        while (s.contains("..")) {
            s = s.replace("..", "_");
        }
        if (s.isEmpty() || ".".equals(s)) return "default";
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    public static int pruneCacheRootIfNeeded(Path cacheRoot, long maxTotalBytes) {
        return pruneCacheRootIfNeeded(cacheRoot, maxTotalBytes, null);
    }

    /**
     * Enforces a global disk quota under {@code cacheRoot} by evicting oldest non-protected files first
     * down to 85% of {@code maxTotalBytes} when the quota is exceeded.
     */
    public static int pruneCacheRootIfNeeded(Path cacheRoot, long maxTotalBytes, Path protectedPath) {
        if (cacheRoot == null || maxTotalBytes <= 0L || !Files.isDirectory(cacheRoot, new LinkOption[0])) {
            return 0;
        }
        Path normProtected = protectedPath != null ? protectedPath.toAbsolutePath().normalize() : null;
        List<Path> files = new ArrayList<>();
        long total = 0L;
        try (java.util.stream.Stream<Path> walk = Files.walk(cacheRoot, 6)) {
            for (Iterator<Path> it = walk.iterator(); it.hasNext(); ) {
                Path p = it.next();
                if (!Files.isRegularFile(p, new LinkOption[0])) continue;
                try {
                    long sz = Files.size(p);
                    total += sz;
                    files.add(p);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
            return 0;
        }
        if (total <= maxTotalBytes || files.isEmpty()) {
            return 0;
        }
        long target = (maxTotalBytes * 85L) / 100L;
        Map<Path, Long> mtimes = new HashMap<>(files.size() * 2 + 1);
        for (Path p : files) {
            long mt = 0L;
            try {
                mt = Files.getLastModifiedTime(p, new LinkOption[0]).toMillis();
            } catch (Throwable ignored) {
            }
            mtimes.put(p, mt);
        }
        files.sort(java.util.Comparator.comparingLong(p -> mtimes.getOrDefault(p, 0L)));
        int deleted = 0;
        for (Path p : files) {
            if (total <= target) break;
            if (normProtected != null && p.toAbsolutePath().normalize().startsWith(normProtected)) {
                continue;
            }
            try {
                long sz = Files.size(p);
                if (Files.deleteIfExists(p)) {
                    total -= sz;
                    deleted++;
                }
            } catch (Throwable ignored) {
            }
        }
        return deleted;
    }

    private static long regionKey(int rx, int rz) {
        return (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
    }
}
