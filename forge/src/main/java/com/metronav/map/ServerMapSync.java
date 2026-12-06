package com.metronav.map;

import com.metronav.I18n;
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

    private static final int MAX_IN_FLIGHT = 2;
    private static final long REGION_TIMEOUT_MS = 8000L;
    private static final int MAX_RETRIES = 3;
    private static final int MAX_REGION_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CHUNKS = 256;
    private static final int LIVE_MAGIC = 0x4D4E4C56; // "MNLV"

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

    private volatile Consumer<byte[]> sender;
    private volatile ReadyCallback readyCallback;
    private volatile LivePatchCallback livePatchCallback;

    private final Object lock = new Object();
    private final AtomicInteger epoch = new AtomicInteger(0);

    private String sessionKey = "";
    private Path sessionDimDir = null;
    private volatile Path activeCacheDir = null;
    private long joinTimeMs = 0L;
    private int manifestAttempts = 0;
    private long lastManifestReqMs = 0L;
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
        }
        if (shouldReqManifest) {
            sendBytes(new byte[]{PKT_MANIFEST});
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
            }
        } catch (Throwable ignored) {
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
        if (tries <= MAX_RETRIES) {
            synchronized (this.lock) {
                this.pendingDownload.add(entry);
            }
        }
    }

    void pumpRequests(long now) {
        // 1. 清理超时在途请求并重新排队
        for (Iterator<Map.Entry<Long, InFlightState>> it = this.inFlight.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, InFlightState> e = it.next();
            if (now - e.getValue().lastActivityMs > REGION_TIMEOUT_MS) {
                it.remove();
                requeueIfAllowed(e.getValue().entry);
            }
        }

        // 2. 始终挑距离玩家当前位置最近的待同步区域，最多保持 MAX_IN_FLIGHT 个并发
        List<ManifestEntry> toSend = new ArrayList<>();
        int pRx = this.playerRx;
        int pRz = this.playerRz;
        synchronized (this.lock) {
            while (this.inFlight.size() + toSend.size() < MAX_IN_FLIGHT && !this.pendingDownload.isEmpty()) {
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
        this.manifestReceived = false;
        this.pendingWorldName = null;
        this.pendingTotalParts = 0;
        this.receivedParts.clear();
        this.pendingManifest.clear();
        this.pendingDownload.clear();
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

    private static long regionKey(int rx, int rz) {
        return (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
    }
}
