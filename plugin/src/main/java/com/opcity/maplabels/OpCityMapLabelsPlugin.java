package com.opcity.maplabels;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

/**
 * MetroNav 管理员地图地名标注、全服 Xaero 底图分发与建筑变更实时增量同步插件（兼容 Mohist/Spigot/Paper 1.20.x）。
 *
 * 1. 通过玩家 Scoreboard 隐形队伍 (mn_p_*) 实时同步地名。
 * 2. 通过内置 Plugin Channel (metronav:map) 自动流式分发 maps/<world>/*.xwmc 全城底图。
 * 3. 监听地表方块变更（节流 2.5s + 每 0.5s 最多采 2 个轻量 ChunkSnapshot + 异步压缩持久化），
 *    以 ~0.6 KB 的 0x03 区块补丁实时广播至全服玩家，并同步持久化供后续进服新玩家叠加。
 */
public final class OpCityMapLabelsPlugin extends JavaPlugin
        implements Listener, CommandExecutor, TabCompleter, PluginMessageListener {
    private static final String PREFIX = ChatColor.translateAlternateColorCodes('&', "&8[&b&l地图地名&8] &7");
    private static final String TEAM_PREFIX = "mn_p_";
    private static final String META_TEAM = "mn_p_meta";
    private static final String[] COLOR_NAMES = {"区域", "商圈", "公园", "市政", "社区"};

    public static final String MAP_CHANNEL = "metronav:map";
    public static final byte PKT_MANIFEST = 0x01;
    public static final byte PKT_REGION = 0x02;
    public static final byte PKT_LIVE_CHUNK = 0x03;
    public static final byte PKT_TRACK_CURVES = 0x04;
    public static final byte PKT_LIVE_TRAINS = 0x05;
    public static final byte PKT_LIVE_MARKERS = 0x06;
    static final int LIVE_MARKERS_VERSION = 1;
    public static final byte MARKER_PLAYER = 1;
    public static final byte MARKER_VEHICLE = 2;
    public static final byte MARKER_EVENT = 3;

    private static final int MANIFEST_BATCH = 1400;
    private static final int DEFAULT_CHUNK_SIZE = 8192;
    private static final int MIN_CHUNK_SIZE = 4096;
    private static final int MAX_CHUNK_SIZE = 20000;
    private static final int CLIENT_MAX_CHUNKS = 256;
    private static final int MAX_REGION_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CONTROL_QUEUE_PER_PLAYER = 256;
    private static final int MAX_ACTIVE_REGIONS_PER_PLAYER = 3;
    private static final int MAX_IN_FLIGHT_PER_PLAYER = 3;
    private static final long MANIFEST_COOLDOWN_MS = 2000L;
    private static final long LIVE_SYNC_COOLDOWN_MS = 3000L;
    private static final long MAX_LIVE_FILE_BYTES = 32L * 1024L * 1024L;
    private static final double SLOW_RATE_FACTOR = 0.35;
    private static final int MIN_BASELINE_PING_MS = 15;
    private static final int MAX_BASELINE_PING_MS = 400;
    private static final int DEFAULT_BASELINE_PING_MS = 60;
    private static final int PAUSE_DROP_STALE_TICKS = 160; // 连续暂停 8 秒后客户端已超时丢弃在途区域
    private static final int IDLE_RAISE_BASELINE_TICKS = 300; // 空闲满 15 秒（一个 KeepAlive 周期）才允许基线上调
    private static final long LIVE_TRAINS_SUB_TTL_MS = 3500L;

    // 可通过 config.yml 配置并由 /maplabel reload 热更新的流控参数
    private volatile boolean mapSyncEnabled = true;
    private volatile Set<String> mapSyncExcludedWorlds = Set.of("survival", "survival_nether", "survival_the_end");
    private volatile boolean trackSyncEnabled = true;
    private volatile boolean liveTrainsSyncEnabled = true;
    private volatile boolean liveMarkersSyncEnabled = true;
    private volatile Set<String> liveMarkersExcludedWorlds = Set.of("survival", "survival_nether", "survival_the_end");
    private volatile int trackRefreshCheckSeconds = 60;
    private volatile int joinDelaySeconds = 6;
    private volatile int maxBytesPerSecPlayer = 40 * 1024;
    private volatile int maxBytesPerSecGlobal = 100 * 1024;
    private volatile int regionChunkBytes = DEFAULT_CHUNK_SIZE;
    private volatile boolean pingThrottleEnabled = true;
    private volatile int slowPingMs = 150;
    private volatile int slowPingDeltaMs = 70;
    private volatile int pausePingMs = 280;
    private volatile int pausePingDeltaMs = 140;

    // 实时区块增量采样限流常量（硬保证主线程 < 0.3ms/tick）
    private static final long LIVE_DEBOUNCE_MS = 2500L;
    private static final int LIVE_SNAPSHOTS_PER_HALF_SEC = 2;
    private static final int MAX_LIVE_CHUNKS_PER_WORLD = 4096;
    private static final int LIVE_MAGIC = 0x4D4E4C56; // "MNLV"

    private final Map<String, Map<String, Place>> byWorld = new ConcurrentHashMap<>();
    private final Object ioLock = new Object();
    private final java.util.concurrent.atomic.AtomicLong labelsSaveSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private long labelsWrittenSeq = 0L;
    private final Object liveIoLock = new Object();
    private File dataFile;

    // 静态 .xwmc 底图索引与每玩家令牌桶/交错流控状态
    private File mapsRoot;
    private volatile Map<String, Map<Long, RegionEntry>> mapCatalog = Collections.emptyMap();
    private volatile Map<String, MtrServerTrackExtractor.TrackBundle> trackBundlesByDim = Collections.emptyMap();
    private final Object trackScanLock = new Object();
    private final Map<UUID, PlayerSendState> sendStates = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Long>> readingInFlight = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastManifestReqMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastLiveReqMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastTrackReqMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> liveSyncWatermarkMs = new ConcurrentHashMap<>();
    private final Set<UUID> liveSyncInFlight = ConcurrentHashMap.newKeySet();
    private final Set<UUID> hiddenFromMap = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean liveTrainsSampling = new java.util.concurrent.atomic.AtomicBoolean(false);
    private double globalByteBudget = 0.0;
    private int flushCursor = 0;
    private long lastTrackCheckMs = 0L;

    // 实时增量区块状态
    private File liveRoot;
    private final Map<String, Map<Long, LiveChunkEntry>> liveByWorld = new ConcurrentHashMap<>();
    private final Map<String, Map<Long, Long>> dirtyChunksByWorld = new ConcurrentHashMap<>();
    private final Set<String> liveDirtyDiskWorlds = ConcurrentHashMap.newKeySet();

    // Mohist/NMS MapColor 一次性缓存反射
    private static final Object NMS_INIT_LOCK = new Object();
    private static final Map<String, Integer> BLOCK_COLOR_CACHE = new ConcurrentHashMap<>();
    private static volatile boolean nmsReflectChecked = false;
    private static volatile Method craftGetStateMethod = null;
    private static volatile Field nmsMapColorField = null;
    private static volatile Field nmsMapColorColField = null;

    public static final class Place {
        public final String id;
        public int x;
        public int z;
        public int color;
        public String name;

        public Place(String id, int x, int z, int color, String name) {
            this.id = id;
            this.x = x;
            this.z = z;
            this.color = Math.max(0, Math.min(4, color));
            this.name = name;
        }

        public String payload() {
            return this.x + "|" + this.z + "|" + this.color + "|" + this.name;
        }
    }

    public static final class RegionEntry {
        public final int rx;
        public final int rz;
        public final File file;
        public final int size;
        public final int crc32;

        public RegionEntry(int rx, int rz, File file, int size, int crc32) {
            this.rx = rx;
            this.rz = rz;
            this.file = file;
            this.size = size;
            this.crc32 = crc32;
        }
    }

    public static final class LiveChunkEntry {
        public final int cx;
        public final int cz;
        public final long updatedAtMs;
        public final byte[] compressed;

        public LiveChunkEntry(int cx, int cz, long updatedAtMs, byte[] compressed) {
            this.cx = cx;
            this.cz = cz;
            this.updatedAtMs = updatedAtMs;
            this.compressed = compressed;
        }
    }

    static final class RegionStream {
        final long regionKey;
        final List<byte[]> chunks;
        volatile int nextIdx;

        RegionStream(long regionKey, List<byte[]> chunks) {
            this.regionKey = regionKey;
            this.chunks = chunks;
        }
    }

    static final class PlayerSendState {
        final Queue<byte[]> controlQueue = new ConcurrentLinkedQueue<>();
        final Queue<RegionStream> regionStreams = new ConcurrentLinkedQueue<>();
        final Set<Long> queuedRegionKeys = ConcurrentHashMap.newKeySet();
        final AtomicInteger worldEpoch = new AtomicInteger(0);
        volatile long warmupUntilMs;
        volatile boolean manifestDeferred;
        volatile boolean trackSyncClient;
        volatile int lastSentTrackCrc;
        volatile long liveTrainsSubUntilMs;
        volatile byte[] pendingLiveTrainsPkt;
        volatile byte[] lastSentLiveTrainsPkt;
        volatile byte[] pendingLiveMarkersPkt;
        volatile byte[] lastSentLiveMarkersPkt;
        double byteBudget;
        int baselinePingMs = -1;
        int lastSampledPingMs = 0;
        int pausedTicks;
        int idleTicks;
        boolean preferRegionNext;

        PlayerSendState(long warmupUntilMs) {
            this.warmupUntilMs = warmupUntilMs;
        }

        boolean isIdle() {
            return this.controlQueue.isEmpty() && this.regionStreams.isEmpty()
                    && this.pendingLiveTrainsPkt == null && this.pendingLiveMarkersPkt == null;
        }

        void clearQueues() {
            this.controlQueue.clear();
            this.regionStreams.clear();
            this.queuedRegionKeys.clear();
            this.pendingLiveTrainsPkt = null;
            this.lastSentLiveTrainsPkt = null;
            this.pendingLiveMarkersPkt = null;
            this.lastSentLiveMarkersPkt = null;
            this.pausedTicks = 0;
            this.preferRegionNext = false;
        }
    }

    @Override
    public void onEnable() {
        this.saveDefaultConfig();
        this.loadSyncConfig();

        this.dataFile = new File(this.getDataFolder(), "labels.yml");
        this.mapsRoot = new File(this.getDataFolder(), "maps");
        this.liveRoot = new File(this.getDataFolder(), "live");
        if (!this.mapsRoot.exists()) this.mapsRoot.mkdirs();
        if (!this.liveRoot.exists()) this.liveRoot.mkdirs();

        this.loadLabels();
        this.loadAllLiveChunks();

        PluginCommand cmd = this.getCommand("maplabel");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getMessenger().registerOutgoingPluginChannel(this, MAP_CHANNEL);
        Bukkit.getMessenger().registerIncomingPluginChannel(this, MAP_CHANNEL, this);

        // 计分板防覆盖轻检
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                Scoreboard sb = p.getScoreboard();
                if (sb != null && sb.getTeam(META_TEAM) == null) {
                    this.syncPlayer(p);
                }
            }
        }, 100L, 200L);

        // 每 tick 限速冲刷底图与实时增量发送队列
        Bukkit.getScheduler().runTaskTimer(this, this::flushMapQueues, 1L, 1L);

        // 每 0.5 秒最多对 2 个节流到期的脏区块取轻量 ChunkSnapshot 并异步采样广播（初始延迟 22/23/30 模 10 互不重合）
        Bukkit.getScheduler().runTaskTimer(this, this::processDirtyChunksTick, 22L, 10L);

        // 每 10 秒异步落盘有变动的实时增量文件
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::saveDirtyLiveWorlds, 200L, 200L);

        // 开服 3 秒后首次异步提取 MTR 4 全城真实轨道曲线（避开 MTR 存档初始化阶段）
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> this.refreshTrackBundlesAsync(true, null), 60L);

        // 定期轻量检查 MTR 车厂/线路指纹变动，变更时自动重提并静默推送在线客户端
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            int sec = this.trackRefreshCheckSeconds;
            if (!this.trackSyncEnabled || sec <= 0) return;
            long now = System.currentTimeMillis();
            if (now - this.lastTrackCheckMs < sec * 1000L) return;
            this.lastTrackCheckMs = now;
            this.refreshTrackBundlesAsync(false, null);
        }, 400L, 200L);

        // 按需实时列车遥测（每 400ms 仅在有玩家打开地图订阅时采样，无人看图 0 开销、0 流量）
        Bukkit.getScheduler().runTaskTimer(this, this::tickLiveTrainsBroadcast, 23L, 8L);

        // 按需实时标点（每 1s 仅在有玩家打开地图时推送同世界在线玩家、本人载具与市政事件，< 0.3 KB/s）
        Bukkit.getScheduler().runTaskTimer(this, this::tickLiveMarkersBroadcast, 30L, 20L);

        for (Player p : Bukkit.getOnlinePlayers()) {
            this.syncPlayer(p);
        }
        this.scanMapsAsync(null);
        this.getLogger().info("opPNciTYMapLabels v" + this.getDescription().getVersion()
                + " 已启用，共加载 " + this.totalCount() + " 个地名，" + this.totalLiveChunkCount() + " 个实时增量区块 | "
                + this.formatSyncSummary());
    }

    private static Set<String> loadLowerWorldSet(FileConfiguration cfg, String path, List<String> defaults) {
        List<String> raw = cfg.isList(path) ? cfg.getStringList(path) : defaults;
        Set<String> out = new java.util.HashSet<>();
        if (raw != null) {
            for (String s : raw) {
                if (s != null && !s.trim().isEmpty()) {
                    out.add(s.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return Collections.unmodifiableSet(out);
    }

    boolean isMapSyncAllowedWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) return false;
        return !this.mapSyncExcludedWorlds.contains(worldName.toLowerCase(Locale.ROOT));
    }

    boolean isLiveMarkersAllowedWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) return false;
        return !this.liveMarkersExcludedWorlds.contains(worldName.toLowerCase(Locale.ROOT));
    }

    private boolean canPlayerSyncMap(Player player) {
        if (player == null || !player.isOnline() || player.getWorld() == null) return false;
        if (!player.hasPermission("opcitymaplabels.sync")) return false;
        return isMapSyncAllowedWorld(player.getWorld().getName());
    }

    private void loadSyncConfig() {
        FileConfiguration cfg = this.getConfig();
        this.mapSyncEnabled = cfg.getBoolean("map-sync.enabled", true);
        this.mapSyncExcludedWorlds = loadLowerWorldSet(cfg, "map-sync.excluded-worlds",
                List.of("survival", "survival_nether", "survival_the_end"));
        this.trackSyncEnabled = cfg.getBoolean("track-sync.enabled", true);
        this.liveTrainsSyncEnabled = cfg.getBoolean("track-sync.live-trains-enabled", true);
        this.liveMarkersSyncEnabled = cfg.getBoolean("track-sync.live-markers-enabled", true);
        this.liveMarkersExcludedWorlds = loadLowerWorldSet(cfg, "track-sync.live-markers-excluded-worlds",
                List.of("survival", "survival_nether", "survival_the_end"));
        this.trackRefreshCheckSeconds = Math.max(0, Math.min(3600, cfg.getInt("track-sync.refresh-check-seconds", 60)));
        this.joinDelaySeconds = Math.max(0, Math.min(60, cfg.getInt("map-sync.join-delay-seconds", 6)));
        int kbPlayer = Math.max(8, Math.min(2048, cfg.getInt("map-sync.max-kb-per-sec-per-player", 40)));
        int kbGlobal = Math.max(kbPlayer, Math.min(8192, cfg.getInt("map-sync.max-kb-per-sec-global", 100)));
        this.maxBytesPerSecPlayer = kbPlayer * 1024;
        this.maxBytesPerSecGlobal = kbGlobal * 1024;
        this.regionChunkBytes = Math.max(MIN_CHUNK_SIZE, Math.min(MAX_CHUNK_SIZE,
                cfg.getInt("map-sync.chunk-bytes", DEFAULT_CHUNK_SIZE)));
        this.pingThrottleEnabled = cfg.getBoolean("map-sync.ping-throttle.enabled", true);
        this.slowPingMs = Math.max(50, Math.min(2000, cfg.getInt("map-sync.ping-throttle.slow-ping-ms", 150)));
        this.slowPingDeltaMs = Math.max(20, Math.min(1000, cfg.getInt("map-sync.ping-throttle.slow-delta-ms", 70)));
        this.pausePingMs = Math.max(this.slowPingMs + 20, Math.min(5000,
                cfg.getInt("map-sync.ping-throttle.pause-ping-ms", 280)));
        this.pausePingDeltaMs = Math.max(this.slowPingDeltaMs + 20, Math.min(2000,
                cfg.getInt("map-sync.ping-throttle.pause-delta-ms", 140)));
    }

    private String formatSyncSummary() {
        String trackPart = "轨道曲线=" + (this.trackSyncEnabled ? "开" : "关")
                + ", 实时车速=" + (this.liveTrainsSyncEnabled ? "开" : "关");
        if (!this.mapSyncEnabled) {
            return "底图同步=关, " + trackPart;
        }
        return "底图同步=开(延迟" + this.joinDelaySeconds + "s, 单人" + (this.maxBytesPerSecPlayer / 1024)
                + "KB/s, 全服" + (this.maxBytesPerSecGlobal / 1024) + "KB/s, 分片" + this.regionChunkBytes
                + "B, Ping保护=" + (this.pingThrottleEnabled ? ("开:" + this.slowPingMs + "/" + this.pausePingMs + "ms") : "关")
                + "), " + trackPart;
    }

    @Override
    public void onDisable() {
        this.saveSync();
        this.saveDirtyLiveWorlds();
        try {
            Bukkit.getMessenger().unregisterIncomingPluginChannel(this, MAP_CHANNEL, this);
            Bukkit.getMessenger().unregisterOutgoingPluginChannel(this, MAP_CHANNEL);
        } catch (Throwable ignored) {}
        this.sendStates.clear();
        this.readingInFlight.clear();
        this.lastManifestReqMs.clear();
        this.lastLiveReqMs.clear();
        this.lastTrackReqMs.clear();
        this.liveSyncWatermarkMs.clear();
        this.liveSyncInFlight.clear();
        this.dirtyChunksByWorld.clear();
        this.trackBundlesByDim = Collections.emptyMap();
        this.globalByteBudget = 0.0;
    }

    // ==================== 实时方块变更监听与异步采样 ====================

    private static long pairKey(int a, int b) {
        return (((long) a) << 32) | (b & 0xFFFFFFFFL);
    }

    private int totalLiveChunkCount() {
        int n = 0;
        for (Map<Long, LiveChunkEntry> m : this.liveByWorld.values()) n += m.size();
        return n;
    }

    private void markSurfaceBlockDirty(Block b) {
        if (b == null) return;
        World w = b.getWorld();
        if (w == null) return;
        // 仅在地表最高点附近改动时才标脏：地下修地铁、挖矿、室内被屋顶遮挡的改动 0 开销跳过
        int topY = w.getHighestBlockYAt(b.getX(), b.getZ());
        if (b.getY() < topY - 2) {
            return;
        }
        markChunkDirty(w.getName(), b.getX() >> 4, b.getZ() >> 4);
    }

    private void markChunkDirty(String worldName, int cx, int cz) {
        if (!this.mapSyncEnabled || !isMapSyncAllowedWorld(worldName)) {
            return;
        }
        Map<Long, Long> map = this.dirtyChunksByWorld.computeIfAbsent(worldName, k -> new ConcurrentHashMap<>());
        map.put(pairKey(cx, cz), System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent e) {
        markSurfaceBlockDirty(e.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent e) {
        markSurfaceBlockDirty(e.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent e) {
        markSurfaceBlockDirty(e.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent e) {
        markSurfaceBlockDirty(e.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent e) {
        for (BlockState bs : e.getBlocks()) {
            markSurfaceBlockDirty(bs.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        for (Block b : e.blockList()) {
            markSurfaceBlockDirty(b);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        for (Block b : e.blockList()) {
            markSurfaceBlockDirty(b);
        }
    }

    private void processDirtyChunksTick() {
        if (this.dirtyChunksByWorld.isEmpty()) return;
        long now = System.currentTimeMillis();
        int budget = LIVE_SNAPSHOTS_PER_HALF_SEC;

        Iterator<Map.Entry<String, Map<Long, Long>>> weIt = this.dirtyChunksByWorld.entrySet().iterator();
        while (weIt.hasNext() && budget > 0) {
            Map.Entry<String, Map<Long, Long>> we = weIt.next();
            String wName = we.getKey();
            World w = Bukkit.getWorld(wName);
            Map<Long, Long> dirty = we.getValue();
            if (w == null || !this.mapSyncEnabled || !isMapSyncAllowedWorld(wName)) {
                weIt.remove();
                continue;
            }
            if (dirty.isEmpty()) continue;

            int minY = w.getMinHeight();
            int maxY = w.getMaxHeight();
            Iterator<Map.Entry<Long, Long>> it = dirty.entrySet().iterator();
            while (it.hasNext() && budget > 0) {
                Map.Entry<Long, Long> ce = it.next();
                if (now - ce.getValue() < LIVE_DEBOUNCE_MS) {
                    continue;
                }
                long ck = ce.getKey();
                int cx = (int) (ck >> 32);
                int cz = (int) ck;
                it.remove();
                if (!w.isChunkLoaded(cx, cz)) {
                    continue;
                }
                ChunkSnapshot snap;
                try {
                    // includeMaxblocky=true, includeBiome=false, includeBiomeTempRain=false -> 极低主线程耗时
                    snap = w.getChunkAt(cx, cz).getChunkSnapshot(true, false, false);
                } catch (Throwable ignored) {
                    continue;
                }
                budget--;
                Bukkit.getScheduler().runTaskAsynchronously(this,
                        () -> buildAndBroadcastLiveChunk(wName, cx, cz, minY, maxY, snap));
            }
        }
    }

    private void buildAndBroadcastLiveChunk(String worldName, int cx, int cz, int minY, int maxY, ChunkSnapshot snap) {
        try {
            int[] abgr = new int[256];
            short[] heights = new short[256];
            sampleChunkSnapshot(snap, minY, maxY, abgr, heights);
            byte[] compressed = compressChunkPatch(abgr, heights);
            long ts = System.currentTimeMillis();
            LiveChunkEntry entry = new LiveChunkEntry(cx, cz, ts, compressed);

            Map<Long, LiveChunkEntry> worldLive = this.liveByWorld.computeIfAbsent(worldName, k -> new ConcurrentHashMap<>());
            worldLive.put(pairKey(cx, cz), entry);
            if (worldLive.size() > MAX_LIVE_CHUNKS_PER_WORLD) {
                pruneOldestLive(worldLive, MAX_LIVE_CHUNKS_PER_WORLD - 256);
            }
            this.liveDirtyDiskWorlds.add(worldName);

            byte[] pkt = encodeLiveChunkPacket(entry);
            Bukkit.getScheduler().runTask(this, () -> {
                if (!this.mapSyncEnabled || !isMapSyncAllowedWorld(worldName)) return;
                World w = Bukkit.getWorld(worldName);
                if (w == null) return;
                for (Player p : w.getPlayers()) {
                    if (canPlayerSyncMap(p) && p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                        getOrCreateState(p.getUniqueId());
                        enqueuePacket(p.getUniqueId(), pkt);
                    }
                }
            });
        } catch (Throwable t) {
            this.getLogger().warning("实时采样区块 (" + cx + "," + cz + ") 失败: " + t.getMessage());
        }
    }

    private static void pruneOldestLive(Map<Long, LiveChunkEntry> map, int keepCount) {
        List<Map.Entry<Long, LiveChunkEntry>> list = new ArrayList<>(map.entrySet());
        list.sort(Comparator.comparingLong(e -> e.getValue().updatedAtMs));
        int toRemove = list.size() - keepCount;
        for (int i = 0; i < toRemove; i++) {
            map.remove(list.get(i).getKey());
        }
    }

    static void sampleChunkSnapshot(ChunkSnapshot snap, int minY, int maxY, int[] outAbgr, short[] outHeights) {
        int[] baseRgb = new int[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int idx = (lz << 4) | lx;
                int y = Math.min(maxY - 1, snap.getHighestBlockYAt(lx, lz));
                Material mat = Material.AIR;
                BlockData bd = null;
                while (y >= minY) {
                    mat = snap.getBlockType(lx, y, lz);
                    if (!isTransparentForMap(mat)) {
                        bd = snap.getBlockData(lx, y, lz);
                        break;
                    }
                    y--;
                }
                if (y < minY || mat == Material.AIR) {
                    outHeights[idx] = Short.MIN_VALUE;
                    baseRgb[idx] = -1;
                } else {
                    outHeights[idx] = (short) y;
                    baseRgb[idx] = resolveBlockRgb(bd, mat);
                }
            }
        }
        // 北向坡度明暗（与 Xaero / 原版地图风格一致，清晰呈现建筑立体边界）
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int idx = (lz << 4) | lx;
                int rgb = baseRgb[idx];
                if (rgb < 0) {
                    outAbgr[idx] = 0;
                    continue;
                }
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (lz > 0) {
                    short hCur = outHeights[idx];
                    short hNorth = outHeights[((lz - 1) << 4) | lx];
                    if (hCur != Short.MIN_VALUE && hNorth != Short.MIN_VALUE) {
                        int dh = hCur - hNorth;
                        if (dh > 0) {
                            r = Math.min(255, (r * 276) >> 8);
                            g = Math.min(255, (g * 276) >> 8);
                            b = Math.min(255, (b * 276) >> 8);
                        } else if (dh < 0) {
                            r = (r * 224) >> 8;
                            g = (g * 224) >> 8;
                            b = (b * 224) >> 8;
                        }
                    }
                }
                outAbgr[idx] = 0xFF000000 | (b << 16) | (g << 8) | r;
            }
        }
    }

    private static boolean isTransparentForMap(Material m) {
        if (m == null || m == Material.AIR || m == Material.CAVE_AIR || m == Material.VOID_AIR
                || m == Material.BARRIER || m == Material.LIGHT) {
            return true;
        }
        String n = m.name();
        return n.endsWith("_BUTTON") || n.equals("TORCH") || n.equals("WALL_TORCH")
                || n.equals("TRIPWIRE") || n.equals("STRUCTURE_VOID");
    }

    private static int resolveBlockRgb(BlockData bd, Material mat) {
        String name = mat != null ? mat.name() : "";
        // 草地、树叶、水优先匹配 Xaero 城市底图自然色调，避免和周围 .xwmc 产生色块拼接感
        if ("WATER".equals(name) || "BUBBLE_COLUMN".equals(name) || "KELP".equals(name) || "SEAGRASS".equals(name)) {
            return (63 << 16) | (111 << 8) | 118;
        }
        if ("GRASS_BLOCK".equals(name) || "GRASS".equals(name) || "SHORT_GRASS".equals(name)
                || "TALL_GRASS".equals(name) || "FERN".equals(name) || "LARGE_FERN".equals(name)) {
            return (106 << 16) | (152 << 8) | 68;
        }
        if (name.endsWith("_LEAVES") || "AZALEA".equals(name) || "FLOWERING_AZALEA".equals(name)) {
            if (name.startsWith("CHERRY")) return (224 << 16) | (158 << 8) | 184;
            if (name.startsWith("SPRUCE")) return (54 << 16) | (92 << 8) | 56;
            if (name.startsWith("BIRCH")) return (96 << 16) | (138 << 8) | 64;
            return (68 << 16) | (116 << 8) | 50;
        }

        String cacheKey = name;
        if (bd != null && (name.isEmpty() || name.contains("MOD") || !name.equals(name.toUpperCase(Locale.ROOT)))) {
            cacheKey = bd.getAsString();
        }
        Integer cached = BLOCK_COLOR_CACHE.get(cacheKey);
        if (cached != null) return cached;

        int rgb = tryExtractNmsMapColor(bd);
        if (rgb <= 0) {
            rgb = fallbackMaterialRgb(name);
        }
        BLOCK_COLOR_CACHE.put(cacheKey, rgb);
        return rgb;
    }

    /** 一次性反射读取 CraftBlockData -> NMS BlockState -> MapColor.col，兼容原版与全部 Mohist 模组方块。 */
    private static int tryExtractNmsMapColor(BlockData bd) {
        if (bd == null) return 0;
        try {
            if (!nmsReflectChecked) {
                synchronized (NMS_INIT_LOCK) {
                    if (!nmsReflectChecked) {
                        try {
                            Class<?> c = bd.getClass();
                            for (Method m : c.getMethods()) {
                                if ("getState".equals(m.getName()) && m.getParameterCount() == 0) {
                                    craftGetStateMethod = m;
                                    break;
                                }
                            }
                            if (craftGetStateMethod != null) {
                                Object state = craftGetStateMethod.invoke(bd);
                                if (state != null) {
                                    for (Class<?> sc = state.getClass(); sc != null && nmsMapColorField == null; sc = sc.getSuperclass()) {
                                        for (Field f : sc.getDeclaredFields()) {
                                            if (f.getType().getSimpleName().endsWith("MapColor")
                                                    || f.getType().getName().contains("MapColor")) {
                                                f.setAccessible(true);
                                                nmsMapColorField = f;
                                                break;
                                            }
                                        }
                                    }
                                    if (nmsMapColorField != null) {
                                        Object mc = nmsMapColorField.get(state);
                                        if (mc != null) {
                                            for (Field f : mc.getClass().getDeclaredFields()) {
                                                if (f.getType() == int.class && ("col".equals(f.getName())
                                                        || f.getName().startsWith("f_") || nmsMapColorColField == null)) {
                                                    f.setAccessible(true);
                                                    int v = f.getInt(mc);
                                                    if ("col".equals(f.getName()) || (v > 0x010101 && v <= 0xFFFFFF)) {
                                                        nmsMapColorColField = f;
                                                        if ("col".equals(f.getName())) break;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } finally {
                            // 仅当结构无法解析或已拿到非零颜色字段时锁定，避免首个采样为玻璃/透明方块(MapColor.NONE=0)导致永久失灵
                            if (craftGetStateMethod == null || nmsMapColorField == null || nmsMapColorColField != null) {
                                nmsReflectChecked = true;
                            }
                        }
                    }
                }
            }
            if (craftGetStateMethod != null && nmsMapColorField != null && nmsMapColorColField != null) {
                Object state = craftGetStateMethod.invoke(bd);
                if (state != null) {
                    Object mc = nmsMapColorField.get(state);
                    if (mc != null) {
                        int col = nmsMapColorColField.getInt(mc) & 0xFFFFFF;
                        if (col != 0) return col;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int fallbackMaterialRgb(String n) {
        if (n.contains("BLACK") || n.contains("OBSIDIAN") || n.contains("COAL") || n.contains("BASALT")) return 0x26282E;
        if (n.contains("DEEPSLATE") || n.contains("GRAY") && !n.contains("LIGHT_GRAY")) return 0x4C5058;
        if (n.contains("LIGHT_GRAY") || n.contains("ANDESITE") || n.contains("DIORITE") || n.contains("IRON")) return 0x9FA3A8;
        if (n.contains("WHITE") || n.contains("SNOW") || n.contains("QUARTZ") || n.contains("CALCITE")) return 0xE6E9EE;
        if (n.contains("STONE") || n.contains("COBBLE") || n.contains("GRAVEL") || n.contains("BEDROCK")) return 0x7A7E84;
        if (n.contains("SAND") || n.contains("END_STONE")) return 0xD8CC98;
        if (n.contains("RED") || n.contains("BRICK") || n.contains("NETHER")) return 0xA83E3A;
        if (n.contains("ORANGE") || n.contains("COPPER") || n.contains("ACACIA")) return 0xD67A34;
        if (n.contains("YELLOW") || n.contains("GOLD") || n.contains("HAY") || n.contains("BAMBOO")) return 0xDFC446;
        if (n.contains("LIME")) return 0x7AC038;
        if (n.contains("GREEN") || n.contains("MOSS") || n.contains("CACTUS") || n.contains("EMERALD")) return 0x52883E;
        if (n.contains("CYAN") || n.contains("PRISMARINE") || n.contains("WARPED")) return 0x3A8E96;
        if (n.contains("LIGHT_BLUE") || n.contains("ICE") || n.contains("DIAMOND")) return 0x6DB6DF;
        if (n.contains("BLUE") || n.contains("LAPIS")) return 0x3C5EA8;
        if (n.contains("PURPLE") || n.contains("AMETHYST") || n.contains("PURPUR")) return 0x7F48A8;
        if (n.contains("MAGENTA") || n.contains("PINK") || n.contains("CHERRY")) return 0xCC709E;
        if (n.contains("DIRT") || n.contains("PATH") || n.contains("PODZOL") || n.contains("MUD")) return 0x8E6B4A;
        if (n.contains("WOOD") || n.contains("PLANK") || n.contains("LOG") || n.contains("OAK")
                || n.contains("SPRUCE") || n.contains("BIRCH") || n.contains("BROWN")) return 0x9C784E;
        if (n.contains("GLASS")) return 0xB8D2DF;
        if (n.contains("LAVA") || n.contains("MAGMA")) return 0xDF5A18;
        return 0x888E96;
    }

    static byte[] compressChunkPatch(int[] abgr, short[] heights) throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream(256 * 6);
        DataOutputStream dos = new DataOutputStream(rawOut);
        for (int i = 0; i < 256; i++) {
            dos.writeInt(abgr[i]);
            dos.writeShort(heights[i]);
        }
        dos.flush();
        byte[] raw = rawOut.toByteArray();

        Deflater def = new Deflater(6);
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream comp = new ByteArrayOutputStream(512);
            byte[] buf = new byte[512];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n <= 0) break;
                comp.write(buf, 0, n);
            }
            return comp.toByteArray();
        } finally {
            def.end();
        }
    }

    static void decompressChunkPatch(byte[] compressed, int[] outAbgr, short[] outHeights) throws Exception {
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
                throw new IOException("Bad live chunk patch size: " + off);
            }
        } finally {
            inf.end();
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        for (int i = 0; i < 256; i++) {
            outAbgr[i] = in.readInt();
            outHeights[i] = in.readShort();
        }
    }

    static byte[] encodeLiveChunkPacket(LiveChunkEntry e) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(20 + e.compressed.length);
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(PKT_LIVE_CHUNK);
        out.writeInt(e.cx);
        out.writeInt(e.cz);
        out.writeLong(e.updatedAtMs);
        out.writeShort(e.compressed.length);
        out.write(e.compressed);
        out.flush();
        return baos.toByteArray();
    }

    private void loadAllLiveChunks() {
        this.liveByWorld.clear();
        if (this.liveRoot == null || !this.liveRoot.isDirectory()) return;
        File[] files = this.liveRoot.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".mnd")) continue;
            String wName = f.getName().substring(0, f.getName().length() - 4);
            Map<Long, LiveChunkEntry> map = loadLiveFile(f);
            if (!map.isEmpty()) {
                this.liveByWorld.put(wName, map);
            }
        }
    }

    static Map<Long, LiveChunkEntry> loadLiveFile(File f) {
        Map<Long, LiveChunkEntry> out = new ConcurrentHashMap<>();
        if (f == null || !f.isFile()) return out;
        long lenBytes = f.length();
        if (lenBytes <= 0L || lenBytes > MAX_LIVE_FILE_BYTES) return out;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(f.toPath())))) {
            int magic = in.readInt();
            int ver = in.readUnsignedShort();
            int count = in.readInt();
            if (magic != LIVE_MAGIC || ver != 1 || count < 0 || count > 20000) {
                return out;
            }
            for (int i = 0; i < count; i++) {
                int cx = in.readInt();
                int cz = in.readInt();
                long ts = in.readLong();
                int len = in.readUnsignedShort();
                if (len <= 0 || len > 4096) break;
                byte[] comp = new byte[len];
                in.readFully(comp);
                out.put(pairKey(cx, cz), new LiveChunkEntry(cx, cz, ts, comp));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private void saveDirtyLiveWorlds() {
        synchronized (this.liveIoLock) {
            if (this.liveDirtyDiskWorlds.isEmpty() || this.liveRoot == null) return;
            List<String> worlds = new ArrayList<>(this.liveDirtyDiskWorlds);
            for (String wName : worlds) {
                if (!this.liveDirtyDiskWorlds.remove(wName)) continue;
                Map<Long, LiveChunkEntry> map = this.liveByWorld.get(wName);
                if (map == null) continue;
                try {
                    if (!this.liveRoot.exists()) this.liveRoot.mkdirs();
                    File target = new File(this.liveRoot, wName + ".mnd");
                    File tmp = new File(this.liveRoot, wName + ".mnd.tmp");
                    List<LiveChunkEntry> snap = new ArrayList<>(map.values());
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(16 + snap.size() * 640);
                    DataOutputStream out = new DataOutputStream(baos);
                    out.writeInt(LIVE_MAGIC);
                    out.writeShort(1);
                    out.writeInt(snap.size());
                    for (LiveChunkEntry e : snap) {
                        out.writeInt(e.cx);
                        out.writeInt(e.cz);
                        out.writeLong(e.updatedAtMs);
                        out.writeShort(e.compressed.length);
                        out.write(e.compressed);
                    }
                    out.flush();
                    Files.write(tmp.toPath(), baos.toByteArray());
                    try {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (Throwable ignored) {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (Throwable t) {
                    // 写盘失败恢复脏标记，待下个周期或关服重试，避免静默丢数据
                    this.liveDirtyDiskWorlds.add(wName);
                    this.getLogger().warning("保存实时地图增量失败 (" + wName + "): " + t.getMessage());
                }
            }
        }
    }

    // ==================== 静态底图扫描与流式分发 ====================

    private void scanMapsAsync(CommandSender notify) {
        File root = this.mapsRoot;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            Map<String, Map<Long, RegionEntry>> next = scanMapsDirectory(root);
            this.mapCatalog = next;
            int totalRegions = 0;
            long totalBytes = 0L;
            for (Map<Long, RegionEntry> m : next.values()) {
                totalRegions += m.size();
                for (RegionEntry re : m.values()) {
                    totalBytes += re.size;
                }
            }
            final int fRegions = totalRegions;
            final String mbStr = String.format(Locale.ROOT, "%.2f MB", totalBytes / (1024.0 * 1024.0));
            Bukkit.getScheduler().runTask(this, () -> {
                this.getLogger().info("地图缓存索引完成: " + next.size() + " 个世界目录，"
                        + fRegions + " 个区域 (" + mbStr + ")");
                if (notify != null) {
                    notify.sendMessage(PREFIX + ChatColor.GREEN + "地图缓存已重载: " + fRegions
                            + " 个区域 (" + mbStr + ")，已通知在线玩家");
                }
                if (this.mapSyncEnabled) {
                    for (Player p : Bukkit.getOnlinePlayers()) {
                        if (p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                            this.sendManifestTo(p);
                        }
                    }
                }
            });
        });
    }

    static Map<String, Map<Long, RegionEntry>> scanMapsDirectory(File root) {
        Map<String, Map<Long, RegionEntry>> out = new ConcurrentHashMap<>();
        if (root == null || !root.isDirectory()) {
            return out;
        }
        Map<Long, RegionEntry> rootFiles = scanSingleDir(root);
        if (!rootFiles.isEmpty()) {
            out.put("default", rootFiles);
        }
        File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    Map<Long, RegionEntry> m = scanSingleDir(child);
                    if (!m.isEmpty()) {
                        out.put(child.getName(), m);
                    }
                }
            }
        }
        return out;
    }

    private static Map<Long, RegionEntry> scanSingleDir(File dir) {
        Map<Long, RegionEntry> map = new ConcurrentHashMap<>();
        File[] files = dir.listFiles();
        if (files == null) return map;
        for (int pass = 0; pass < 2; pass++) {
            boolean wantOutdated = (pass == 0);
            for (File f : files) {
                if (!f.isFile()) continue;
                String name = f.getName();
                String stem;
                if (wantOutdated) {
                    if (!name.endsWith(".xwmc.outdated")) continue;
                    stem = name.substring(0, name.length() - ".xwmc.outdated".length());
                } else {
                    if (!name.endsWith(".xwmc")) continue;
                    stem = name.substring(0, name.length() - ".xwmc".length());
                }
                int u = stem.indexOf('_');
                if (u <= 0 || u + 1 >= stem.length()) continue;
                int rx, rz;
                try {
                    rx = Integer.parseInt(stem.substring(0, u));
                    rz = Integer.parseInt(stem.substring(u + 1));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (rx < -32000 || rx > 32000 || rz < -32000 || rz > 32000) continue;
                long len = f.length();
                if (len < 16 || len > MAX_REGION_BYTES) continue;
                try {
                    byte[] bytes = Files.readAllBytes(f.toPath());
                    CRC32 crc = new CRC32();
                    crc.update(bytes);
                    map.put(pairKey(rx, rz), new RegionEntry(rx, rz, f, bytes.length, (int) crc.getValue()));
                } catch (IOException ignored) {}
            }
        }
        return map;
    }

    private Map<Long, RegionEntry> resolveCatalogForWorld(World w) {
        if (w == null || !isMapSyncAllowedWorld(w.getName())) return Collections.emptyMap();
        Map<String, Map<Long, RegionEntry>> cat = this.mapCatalog;
        Map<Long, RegionEntry> exact = cat.get(w.getName());
        if (exact != null && !exact.isEmpty()) {
            return exact;
        }
        if (w.getEnvironment() == World.Environment.NORMAL) {
            Map<Long, RegionEntry> def = cat.get("default");
            if (def != null && !def.isEmpty()) {
                return def;
            }
        }
        return Collections.emptyMap();
    }

    static List<byte[]> encodeManifestPackets(String worldName, Map<Long, RegionEntry> regions) throws IOException {
        List<RegionEntry> list = new ArrayList<>(regions.values());
        list.sort(Comparator.comparingInt((RegionEntry e) -> e.rx).thenComparingInt(e -> e.rz));
        int totalParts = Math.max(1, (list.size() + MANIFEST_BATCH - 1) / MANIFEST_BATCH);
        List<byte[]> packets = new ArrayList<>(totalParts);
        for (int part = 0; part < totalParts; part++) {
            int from = part * MANIFEST_BATCH;
            int to = Math.min(list.size(), from + MANIFEST_BATCH);
            int count = to - from;
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32 + count * 12);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(PKT_MANIFEST);
            out.writeUTF(worldName == null ? "world" : worldName);
            out.writeShort(part);
            out.writeShort(totalParts);
            out.writeShort(count);
            for (int i = from; i < to; i++) {
                RegionEntry e = list.get(i);
                out.writeShort(e.rx);
                out.writeShort(e.rz);
                out.writeInt(e.size);
                out.writeInt(e.crc32);
            }
            out.flush();
            packets.add(baos.toByteArray());
        }
        return packets;
    }

    static List<byte[]> encodeRegionChunks(int rx, int rz, int crc32, byte[] data) throws IOException {
        return encodeRegionChunks(rx, rz, crc32, data, DEFAULT_CHUNK_SIZE);
    }

    static List<byte[]> encodeRegionChunks(int rx, int rz, int crc32, byte[] data, int preferredChunkSize) throws IOException {
        int base = Math.max(MIN_CHUNK_SIZE, Math.min(MAX_CHUNK_SIZE, preferredChunkSize));
        // 保证总分片数不超过客户端 ServerMapSync.MAX_CHUNKS (256)
        int minForCap = (data.length + CLIENT_MAX_CHUNKS - 1) / CLIENT_MAX_CHUNKS;
        int chunkSize = Math.min(MAX_CHUNK_SIZE, Math.max(base, minForCap));
        int totalChunks = Math.max(1, (data.length + chunkSize - 1) / chunkSize);
        List<byte[]> chunks = new ArrayList<>(totalChunks);
        for (int idx = 0; idx < totalChunks; idx++) {
            int off = idx * chunkSize;
            int len = Math.min(chunkSize, data.length - off);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16 + len);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(PKT_REGION);
            out.writeShort(rx);
            out.writeShort(rz);
            out.writeInt(crc32);
            out.writeShort(idx);
            out.writeShort(totalChunks);
            out.writeShort(len);
            out.write(data, off, len);
            out.flush();
            chunks.add(baos.toByteArray());
        }
        return chunks;
    }

    private PlayerSendState getOrCreateState(UUID uid) {
        return this.sendStates.computeIfAbsent(uid,
                k -> new PlayerSendState(System.currentTimeMillis() + this.joinDelaySeconds * 1000L));
    }

    private boolean enqueuePacket(UUID uid, byte[] pkt) {
        PlayerSendState st = this.sendStates.get(uid);
        if (st == null || st.controlQueue.size() >= MAX_CONTROL_QUEUE_PER_PLAYER) {
            return false;
        }
        st.controlQueue.add(pkt);
        return true;
    }

    private void scheduleDeferredManifest(Player p) {
        if (p == null || !p.isOnline() || !this.mapSyncEnabled) return;
        UUID uid = p.getUniqueId();
        PlayerSendState st = getOrCreateState(uid);
        if (st.manifestDeferred) return;
        st.manifestDeferred = true;
        long remainMs = st.warmupUntilMs - System.currentTimeMillis();
        long delayTicks = Math.max(10L, (remainMs + 49L) / 50L);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            st.manifestDeferred = false;
            if (p.isOnline() && this.mapSyncEnabled && p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                this.sendManifestTo(p, true);
            }
        }, delayTicks);
    }

    private void sendManifestTo(Player p) {
        sendManifestTo(p, true);
    }

    private void sendManifestTo(Player p, boolean bypassCooldown) {
        if (!this.mapSyncEnabled || !canPlayerSyncMap(p)) return;
        UUID uid = p.getUniqueId();
        long now = System.currentTimeMillis();
        if (!bypassCooldown) {
            Long prev = this.lastManifestReqMs.get(uid);
            if (prev != null && now - prev < MANIFEST_COOLDOWN_MS) {
                return;
            }
        }
        this.lastManifestReqMs.put(uid, now);
        String wName = p.getWorld().getName();
        Map<Long, RegionEntry> cat = this.resolveCatalogForWorld(p.getWorld());
        PlayerSendState st = getOrCreateState(uid);
        int reqEpoch = st.worldEpoch.get();
        if (this.trackSyncEnabled && st.lastSentTrackCrc == 0) {
            this.sendTrackCurvesTo(p, 0);
        }
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            if (this.sendStates.get(uid) != st || st.worldEpoch.get() != reqEpoch) return;
            try {
                List<byte[]> pkts = encodeManifestPackets(wName, cat);
                for (byte[] pkt : pkts) {
                    if (this.sendStates.get(uid) != st || st.worldEpoch.get() != reqEpoch) break;
                    enqueuePacket(uid, pkt);
                }
            } catch (Throwable t) {
                this.getLogger().warning("发送地图清单失败 (" + uid + "): " + t.getMessage());
            }
        });
    }

    static List<byte[]> encodeTrackBundleChunks(int crc32, byte[] compressed, int preferredChunkSize) throws IOException {
        int base = Math.max(MIN_CHUNK_SIZE, Math.min(MAX_CHUNK_SIZE, preferredChunkSize));
        int minForCap = (compressed.length + CLIENT_MAX_CHUNKS - 1) / CLIENT_MAX_CHUNKS;
        int chunkSize = Math.min(MAX_CHUNK_SIZE, Math.max(base, minForCap));
        int totalChunks = Math.max(1, (compressed.length + chunkSize - 1) / chunkSize);
        List<byte[]> chunks = new ArrayList<>(totalChunks);
        for (int idx = 0; idx < totalChunks; idx++) {
            int off = idx * chunkSize;
            int len = Math.min(chunkSize, compressed.length - off);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(16 + len);
            DataOutputStream out = new DataOutputStream(baos);
            out.writeByte(PKT_TRACK_CURVES);
            out.writeInt(crc32);
            out.writeShort(idx);
            out.writeShort(totalChunks);
            out.writeShort(len);
            out.write(compressed, off, len);
            out.flush();
            chunks.add(baos.toByteArray());
        }
        return chunks;
    }

    private void refreshTrackBundlesAsync(boolean force, CommandSender notify) {
        if (!this.trackSyncEnabled) return;
        synchronized (this.trackScanLock) {
            Map<String, Object> sims = MtrServerTrackExtractor.findSimulators();
            if (sims.isEmpty()) {
                if (notify != null) {
                    Bukkit.getScheduler().runTask(this, () ->
                            notify.sendMessage(PREFIX + ChatColor.GRAY + "未检测到服务端 MTR 4 Simulator，已跳过轨道曲线提取"));
                }
                return;
            }
            Map<String, MtrServerTrackExtractor.TrackBundle> prev = this.trackBundlesByDim;
            Map<String, MtrServerTrackExtractor.TrackBundle> next = new ConcurrentHashMap<>(prev);
            boolean anyUpdated = false;
            int totalHops = 0;
            int totalBytes = 0;

            for (Map.Entry<String, Object> se : sims.entrySet()) {
                String dim = se.getKey();
                Object sim = se.getValue();
                long fp = MtrServerTrackExtractor.quickFingerprint(sim);
                MtrServerTrackExtractor.TrackBundle old = prev.get(dim);
                if (!force && old != null && fp != 0L && old.simFingerprint == fp) {
                    totalHops += old.hopCount;
                    totalBytes += old.compressed.length;
                    continue;
                }
                MtrServerTrackExtractor.TrackBundle extracted = MtrServerTrackExtractor.extractViaSimRun(sim, 5000L);
                if (extracted != null && extracted.hopCount > 0) {
                    next.put(dim, extracted);
                    totalHops += extracted.hopCount;
                    totalBytes += extracted.compressed.length;
                    if (old == null || old.crc32 != extracted.crc32) {
                        anyUpdated = true;
                    }
                } else if (old != null) {
                    totalHops += old.hopCount;
                    totalBytes += old.compressed.length;
                }
            }
            this.trackBundlesByDim = next;
            this.lastTrackCheckMs = System.currentTimeMillis();

            if (anyUpdated || notify != null) {
                final int fHops = totalHops;
                final int fDims = next.size();
                final String kbStr = String.format(Locale.ROOT, "%.1f KB", totalBytes / 1024.0);
                final boolean fUpdated = anyUpdated;
                Bukkit.getScheduler().runTask(this, () -> {
                    this.getLogger().info("MTR 服务端轨道曲线索引完成: " + fDims + " 个维度，" + fHops
                            + " 个弯曲区间 (压缩后 " + kbStr + ")");
                    if (notify != null) {
                        notify.sendMessage(PREFIX + ChatColor.GREEN + "MTR 轨道曲线已刷新: " + fHops
                                + " 个区间 (" + kbStr + ")");
                    }
                    if (fUpdated) {
                        for (Player p : Bukkit.getOnlinePlayers()) {
                            PlayerSendState st = this.sendStates.get(p.getUniqueId());
                            if (st != null && st.trackSyncClient && p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                                this.sendTrackCurvesTo(p, st.lastSentTrackCrc);
                            }
                        }
                    }
                });
            }
        }
    }

    private MtrServerTrackExtractor.TrackBundle resolveTrackBundle(World w) {
        Map<String, MtrServerTrackExtractor.TrackBundle> map = this.trackBundlesByDim;
        if (map == null || map.isEmpty() || w == null) return null;
        String dim = MtrServerTrackExtractor.resolveDimensionKey(w, map.keySet());
        return dim != null ? map.get(dim) : null;
    }

    private void sendTrackCurvesTo(Player p, int clientKnownCrc) {
        if (!this.trackSyncEnabled || !canPlayerSyncMap(p)) return;
        MtrServerTrackExtractor.TrackBundle bundle = this.resolveTrackBundle(p.getWorld());
        if (bundle == null || bundle.hopCount <= 0 || bundle.compressed.length == 0) {
            return;
        }
        UUID uid = p.getUniqueId();
        PlayerSendState st = getOrCreateState(uid);
        if (clientKnownCrc != 0 && clientKnownCrc == bundle.crc32) {
            st.lastSentTrackCrc = bundle.crc32;
            return;
        }
        int chunkSz = this.regionChunkBytes;
        int reqEpoch = st.worldEpoch.get();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            if (this.sendStates.get(uid) != st || st.worldEpoch.get() != reqEpoch) return;
            try {
                List<byte[]> pkts = encodeTrackBundleChunks(bundle.crc32, bundle.compressed, chunkSz);
                for (byte[] pkt : pkts) {
                    if (this.sendStates.get(uid) != st || st.worldEpoch.get() != reqEpoch) break;
                    enqueuePacket(uid, pkt);
                }
                if (this.sendStates.get(uid) == st && st.worldEpoch.get() == reqEpoch) {
                    st.lastSentTrackCrc = bundle.crc32;
                }
            } catch (Throwable t) {
                this.getLogger().warning("发送轨道曲线失败 (" + uid + "): " + t.getMessage());
            }
        });
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!MAP_CHANNEL.equals(channel) || player == null || !player.isOnline()
                || message == null || message.length < 1) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
            byte type = in.readByte();
            if (type == PKT_MANIFEST) {
                if (!this.mapSyncEnabled) return;
                PlayerSendState st = getOrCreateState(player.getUniqueId());
                if (System.currentTimeMillis() < st.warmupUntilMs) {
                    this.scheduleDeferredManifest(player);
                } else {
                    this.sendManifestTo(player, false);
                }
            } else if (type == PKT_REGION && message.length >= 5) {
                if (!this.mapSyncEnabled) return;
                int rx = in.readShort();
                int rz = in.readShort();
                this.handleRegionRequest(player, rx, rz);
            } else if (type == PKT_LIVE_CHUNK && message.length >= 9) {
                long sinceTs = in.readLong();
                this.handleLiveSyncRequest(player, sinceTs);
            } else if (type == PKT_TRACK_CURVES && message.length >= 5) {
                int clientKnownCrc = in.readInt();
                UUID uid = player.getUniqueId();
                PlayerSendState st = getOrCreateState(uid);
                st.trackSyncClient = true;
                if (!this.trackSyncEnabled) return;
                long now = System.currentTimeMillis();
                long cdMs = clientKnownCrc == 0 ? 1000L : MANIFEST_COOLDOWN_MS;
                Long prev = this.lastTrackReqMs.get(uid);
                if (prev != null && now - prev < cdMs) {
                    return;
                }
                this.lastTrackReqMs.put(uid, now);
                this.sendTrackCurvesTo(player, clientKnownCrc);
            } else if (type == PKT_LIVE_TRAINS) {
                if ((!this.liveTrainsSyncEnabled && !this.liveMarkersSyncEnabled)
                        || !player.hasPermission("opcitymaplabels.sync")) {
                    return;
                }
                PlayerSendState st = getOrCreateState(player.getUniqueId());
                long nowMs = System.currentTimeMillis();
                if (nowMs >= st.liveTrainsSubUntilMs) {
                    st.lastSentLiveTrainsPkt = null;
                    st.lastSentLiveMarkersPkt = null;
                }
                st.liveTrainsSubUntilMs = nowMs + LIVE_TRAINS_SUB_TTL_MS;
            }
        } catch (Throwable ignored) {}
    }

    private void tickLiveTrainsBroadcast() {
        if (!this.liveTrainsSyncEnabled || this.sendStates.isEmpty()) return;
        long now = System.currentTimeMillis();
        Map<World, List<UUID>> subscribersByWorld = null;
        for (Map.Entry<UUID, PlayerSendState> e : this.sendStates.entrySet()) {
            PlayerSendState st = e.getValue();
            if (now >= st.liveTrainsSubUntilMs) continue;
            Player p = Bukkit.getPlayer(e.getKey());
            if (p == null || !p.isOnline() || !p.hasPermission("opcitymaplabels.sync")
                    || !p.getListeningPluginChannels().contains(MAP_CHANNEL)) continue;
            World w = p.getWorld();
            if (w == null || !isMapSyncAllowedWorld(w.getName())) continue;
            if (subscribersByWorld == null) subscribersByWorld = new java.util.HashMap<>();
            subscribersByWorld.computeIfAbsent(w, k -> new ArrayList<>()).add(e.getKey());
        }
        if (subscribersByWorld == null || subscribersByWorld.isEmpty()) return;
        if (!this.liveTrainsSampling.compareAndSet(false, true)) return;

        final Map<World, List<UUID>> targets = subscribersByWorld;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                Map<String, Object> sims = MtrServerTrackExtractor.findSimulators();
                if (sims.isEmpty()) return;
                Map<String, byte[]> pktByDim = new java.util.HashMap<>();
                for (Map.Entry<World, List<UUID>> we : targets.entrySet()) {
                    String dim = MtrServerTrackExtractor.resolveDimensionKey(we.getKey(), sims.keySet());
                    if (dim == null) continue;
                    byte[] pkt;
                    if (pktByDim.containsKey(dim)) {
                        pkt = pktByDim.get(dim);
                    } else {
                        List<MtrServerTrackExtractor.LiveTrainSample> samples =
                                MtrServerTrackExtractor.extractLiveTrainsViaSimRun(sims.get(dim), 300L);
                        pkt = samples != null ? MtrServerTrackExtractor.encodeLiveTrainsPacket(samples) : null;
                        pktByDim.put(dim, pkt);
                    }
                    if (pkt == null) continue;
                    for (UUID uid : we.getValue()) {
                        PlayerSendState st = this.sendStates.get(uid);
                        if (st != null && System.currentTimeMillis() < st.liveTrainsSubUntilMs) {
                            // 内容无变化时不重复推包，节省晚高峰下行带宽
                            if (java.util.Arrays.equals(st.lastSentLiveTrainsPkt, pkt)) continue;
                            st.lastSentLiveTrainsPkt = pkt;
                            st.pendingLiveTrainsPkt = pkt;
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                this.liveTrainsSampling.set(false);
            }
        });
    }

    static final class LiveMarkerEntry {
        final byte kind;
        final int x;
        final int z;
        final int rgb;
        final String label;

        LiveMarkerEntry(byte kind, int x, int z, int rgb, String label) {
            this.kind = kind;
            this.x = x;
            this.z = z;
            this.rgb = rgb;
            this.label = label == null ? "" : (label.length() > 32 ? label.substring(0, 32) : label);
        }
    }

    static byte[] encodeLiveMarkersPacket(List<LiveMarkerEntry> markers) throws IOException {
        int count = markers == null ? 0 : Math.min(64, markers.size());
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8 + count * 28);
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(PKT_LIVE_MARKERS);
        out.writeByte(LIVE_MARKERS_VERSION);
        out.writeShort(count);
        for (int i = 0; i < count; i++) {
            LiveMarkerEntry m = markers.get(i);
            out.writeByte(m.kind);
            out.writeInt(m.x);
            out.writeInt(m.z);
            out.writeInt(m.rgb & 0xFFFFFF);
            out.writeUTF(m.label);
        }
        out.flush();
        return baos.toByteArray();
    }

    private void tickLiveMarkersBroadcast() {
        if (!this.liveMarkersSyncEnabled || this.sendStates.isEmpty()) return;
        long now = System.currentTimeMillis();
        List<Player> subs = null;
        for (Map.Entry<UUID, PlayerSendState> e : this.sendStates.entrySet()) {
            if (now >= e.getValue().liveTrainsSubUntilMs) continue;
            Player p = Bukkit.getPlayer(e.getKey());
            if (p == null || !p.isOnline() || !p.hasPermission("opcitymaplabels.sync")
                    || !p.getListeningPluginChannels().contains(MAP_CHANNEL)) continue;
            if (subs == null) subs = new ArrayList<>();
            subs.add(p);
        }
        if (subs == null || subs.isEmpty()) return;

        LiveMarkerEntry phoneEvent = queryActivePhoneEventMarker();
        String phoneEventWorld = phoneEvent != null ? queryPhoneEventWorld() : "";
        // 每个世界仅预采样一次可见玩家位置，避免多开图玩家 O(S*P) 重复取 Location
        Map<World, List<Player>> worldPlayers = new java.util.HashMap<>();
        Map<UUID, int[]> playerBlockXZ = new java.util.HashMap<>();
        for (Player viewer : subs) {
            World vw = viewer.getWorld();
            if (vw == null || worldPlayers.containsKey(vw)) continue;
            List<Player> visible = new ArrayList<>();
            for (Player pl : vw.getPlayers()) {
                if (!pl.isOnline() || pl.getGameMode() == org.bukkit.GameMode.SPECTATOR) continue;
                if (this.hiddenFromMap.contains(pl.getUniqueId())) continue;
                Location loc = pl.getLocation();
                visible.add(pl);
                playerBlockXZ.put(pl.getUniqueId(), new int[]{loc.getBlockX(), loc.getBlockZ()});
            }
            worldPlayers.put(vw, visible);
        }

        for (Player viewer : subs) {
            World vw = viewer.getWorld();
            if (vw == null) continue;
            String wn = vw.getName();
            List<LiveMarkerEntry> list = new ArrayList<>();

            // 1. Active city subway event / sprint race in same world
            if (phoneEvent != null && wn.equals(phoneEventWorld)) {
                list.add(phoneEvent);
            }

            // 2. Viewer's own spawned opPNciTYVehicles vehicle in same world
            LiveMarkerEntry veh = queryPlayerVehicleMarker(viewer.getUniqueId(), wn);
            if (veh != null) {
                list.add(veh);
            }

            // 3. Other visible online players in same world (respecting /maplabel hide, world exclusion & spectator/vanish)
            List<Player> candidates = isLiveMarkersAllowedWorld(wn) ? worldPlayers.get(vw) : null;
            if (candidates != null) {
                for (Player other : candidates) {
                    if (other.getUniqueId().equals(viewer.getUniqueId())) continue;
                    if (!viewer.canSee(other)) continue;
                    int[] xz = playerBlockXZ.get(other.getUniqueId());
                    if (xz == null) continue;
                    list.add(new LiveMarkerEntry(MARKER_PLAYER, xz[0], xz[1], 0x38BDF8, other.getName()));
                    if (list.size() >= 60) break;
                }
            }

            PlayerSendState st = this.sendStates.get(viewer.getUniqueId());
            if (st != null && now < st.liveTrainsSubUntilMs) {
                try {
                    byte[] pkt = encodeLiveMarkersPacket(list);
                    if (!java.util.Arrays.equals(st.lastSentLiveMarkersPkt, pkt)) {
                        st.lastSentLiveMarkersPkt = pkt;
                        st.pendingLiveMarkersPkt = pkt;
                    }
                } catch (IOException ignored) {
                }
            }
        }
    }

    private volatile String cachedPhoneEventWorld = "";
    private volatile org.bukkit.plugin.Plugin cachedPhonePlugin = null;
    private volatile java.lang.reflect.Method mPhoneLife = null;
    private volatile java.lang.reflect.Method mPhoneActiveMarker = null;
    private volatile java.lang.reflect.Field fMarkerWorld = null;
    private volatile java.lang.reflect.Field fMarkerX = null;
    private volatile java.lang.reflect.Field fMarkerZ = null;
    private volatile java.lang.reflect.Field fMarkerLabel = null;
    private volatile java.lang.reflect.Field fMarkerKind = null;

    private volatile org.bukkit.plugin.Plugin cachedVehiclesPlugin = null;
    private volatile java.lang.reflect.Method mVehManager = null;
    private volatile java.lang.reflect.Method mVehOfOwner = null;
    private volatile java.lang.reflect.Field fVehSeat = null;
    private volatile java.lang.reflect.Field fVehData = null;
    private volatile java.lang.reflect.Field fVehPlate = null;

    private String queryPhoneEventWorld() {
        return this.cachedPhoneEventWorld;
    }

    /** Zero-compile-dependency cached reflection bridge to opPNciTYPhone 1.4.0 activeEventMarker(). */
    private LiveMarkerEntry queryActivePhoneEventMarker() {
        try {
            org.bukkit.plugin.Plugin ph = Bukkit.getPluginManager().getPlugin("opPNciTYPhone");
            if (ph == null || !ph.isEnabled()) {
                this.cachedPhonePlugin = null;
                return null;
            }
            if (ph != this.cachedPhonePlugin) {
                this.mPhoneLife = ph.getClass().getMethod("life");
                this.mPhoneActiveMarker = null;
                this.fMarkerWorld = null;
                this.cachedPhonePlugin = ph;
            }
            Object life = this.mPhoneLife.invoke(ph);
            if (life == null) return null;
            if (this.mPhoneActiveMarker == null) {
                this.mPhoneActiveMarker = life.getClass().getMethod("activeEventMarker");
            }
            Object m = this.mPhoneActiveMarker.invoke(life);
            if (m == null) {
                this.cachedPhoneEventWorld = "";
                return null;
            }
            if (this.fMarkerWorld == null) {
                Class<?> mc = m.getClass();
                this.fMarkerWorld = mc.getField("worldName");
                this.fMarkerX = mc.getField("x");
                this.fMarkerZ = mc.getField("z");
                this.fMarkerLabel = mc.getField("label");
                this.fMarkerKind = mc.getField("kindCode");
            }
            String wn = String.valueOf(this.fMarkerWorld.get(m));
            int x = this.fMarkerX.getInt(m);
            int z = this.fMarkerZ.getInt(m);
            String lbl = String.valueOf(this.fMarkerLabel.get(m));
            int kindCode = this.fMarkerKind.getInt(m);
            this.cachedPhoneEventWorld = wn;
            int rgb = kindCode == 1 ? 0x22C55E : 0xEF4444;
            return new LiveMarkerEntry(MARKER_EVENT, x, z, rgb, lbl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Zero-compile-dependency cached reflection bridge to opPNciTYVehicles ActiveVehicle position. */
    private LiveMarkerEntry queryPlayerVehicleMarker(UUID ownerUid, String worldName) {
        try {
            org.bukkit.plugin.Plugin vp = Bukkit.getPluginManager().getPlugin("opPNciTYVehicles");
            if (vp == null || !vp.isEnabled()) {
                this.cachedVehiclesPlugin = null;
                return null;
            }
            if (vp != this.cachedVehiclesPlugin) {
                this.mVehManager = vp.getClass().getMethod("manager");
                this.mVehOfOwner = null;
                this.fVehSeat = null;
                this.fVehData = null;
                this.fVehPlate = null;
                this.cachedVehiclesPlugin = vp;
            }
            Object mgr = this.mVehManager.invoke(vp);
            if (mgr == null) return null;
            if (this.mVehOfOwner == null) {
                this.mVehOfOwner = mgr.getClass().getMethod("ofOwner", UUID.class);
            }
            Object av = this.mVehOfOwner.invoke(mgr, ownerUid);
            if (av == null) return null;
            if (this.fVehSeat == null) {
                Class<?> avc = av.getClass();
                this.fVehSeat = avc.getField("seat");
                this.fVehData = avc.getField("data");
            }
            Object seat = this.fVehSeat.get(av);
            if (!(seat instanceof org.bukkit.entity.Entity ent) || !ent.isValid()) return null;
            Location loc = ent.getLocation();
            if (loc.getWorld() == null || !loc.getWorld().getName().equals(worldName)) return null;
            Object data = this.fVehData.get(av);
            String plate = "我的载具";
            if (data != null) {
                if (this.fVehPlate == null) this.fVehPlate = data.getClass().getField("plate");
                plate = String.valueOf(this.fVehPlate.get(data));
            }
            return new LiveMarkerEntry(MARKER_VEHICLE, loc.getBlockX(), loc.getBlockZ(), 0xF59E0B, plate);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void handleLiveSyncRequest(Player player, long sinceTs) {
        if (!this.mapSyncEnabled || !canPlayerSyncMap(player)) return;
        World w = player.getWorld();
        UUID uid = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long prev = this.lastLiveReqMs.get(uid);
        if (prev != null && now - prev < LIVE_SYNC_COOLDOWN_MS) {
            return;
        }
        if (!this.liveSyncInFlight.add(uid)) {
            return;
        }
        this.lastLiveReqMs.put(uid, now);
        long effectiveSince = Math.max(sinceTs, this.liveSyncWatermarkMs.getOrDefault(uid, 0L));
        String wName = w.getName();
        int pcx = player.getLocation().getBlockX() >> 4;
        int pcz = player.getLocation().getBlockZ() >> 4;
        PlayerSendState st = getOrCreateState(uid);
        int reqEpoch = st.worldEpoch.get();

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                Map<Long, LiveChunkEntry> map = this.liveByWorld.get(wName);
                if (map == null || map.isEmpty()) return;
                List<LiveChunkEntry> list = new ArrayList<>();
                long maxSentTs = effectiveSince;
                for (LiveChunkEntry e : map.values()) {
                    if (e.updatedAtMs > effectiveSince) {
                        list.add(e);
                        if (e.updatedAtMs > maxSentTs) maxSentTs = e.updatedAtMs;
                    }
                }
                if (list.isEmpty()) return;
                // 按更新时间升序发送，队列满时截断，水位线仅推进到实际入队的区块时间，避免未发送区块被永久跳过
                list.sort(Comparator.comparingLong((LiveChunkEntry e) -> e.updatedAtMs)
                        .thenComparingLong(e -> (long) (e.cx - pcx) * (e.cx - pcx) + (long) (e.cz - pcz) * (e.cz - pcz)));
                long sentWatermark = effectiveSince;
                boolean reachedCap = false;
                for (LiveChunkEntry e : list) {
                    if (this.sendStates.get(uid) != st || st.worldEpoch.get() != reqEpoch) break;
                    try {
                        if (!enqueuePacket(uid, encodeLiveChunkPacket(e))) {
                            reachedCap = true;
                            break;
                        }
                        if (e.updatedAtMs > sentWatermark) {
                            sentWatermark = e.updatedAtMs;
                        }
                    } catch (IOException ignored) {}
                }
                if (this.sendStates.get(uid) == st && st.worldEpoch.get() == reqEpoch && sentWatermark > effectiveSince) {
                    this.liveSyncWatermarkMs.put(uid, reachedCap ? Math.max(effectiveSince, sentWatermark - 1L) : sentWatermark);
                }
            } finally {
                this.liveSyncInFlight.remove(uid);
            }
        });
    }

    private void handleRegionRequest(Player player, int rx, int rz) {
        if (!canPlayerSyncMap(player)) return;
        UUID uid = player.getUniqueId();
        PlayerSendState st = getOrCreateState(uid);
        long rKey = pairKey(rx, rz);
        if (st.queuedRegionKeys.contains(rKey)) {
            boolean rewound = false;
            for (RegionStream rs : st.regionStreams) {
                if (rs.regionKey == rKey) {
                    rs.nextIdx = 0;
                    rewound = true;
                    break;
                }
            }
            if (rewound) {
                return;
            }
            st.queuedRegionKeys.remove(rKey);
        }
        if (st.regionStreams.size() >= MAX_ACTIVE_REGIONS_PER_PLAYER) {
            return;
        }
        Map<Long, RegionEntry> cat = this.resolveCatalogForWorld(player.getWorld());
        RegionEntry entry = cat.get(rKey);
        if (entry == null) {
            return;
        }
        Set<Long> inFlight = this.readingInFlight.computeIfAbsent(uid, k -> ConcurrentHashMap.newKeySet());
        synchronized (inFlight) {
            if (inFlight.size() >= MAX_IN_FLIGHT_PER_PLAYER || !inFlight.add(rKey)) {
                return;
            }
        }
        int reqEpoch = st.worldEpoch.get();
        int chunkSz = this.regionChunkBytes;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                if (this.sendStates.get(uid) != st || st.worldEpoch.get() != reqEpoch) return;
                byte[] data = Files.readAllBytes(entry.file.toPath());
                if (data.length < 16 || data.length > MAX_REGION_BYTES) return;
                CRC32 crc = new CRC32();
                crc.update(data);
                int actualCrc = (int) crc.getValue();
                List<byte[]> chunks = encodeRegionChunks(rx, rz, actualCrc, data, chunkSz);
                if (chunks.isEmpty()) return;
                if (this.sendStates.get(uid) == st && st.worldEpoch.get() == reqEpoch
                        && st.regionStreams.size() < MAX_ACTIVE_REGIONS_PER_PLAYER
                        && st.queuedRegionKeys.add(rKey)) {
                    st.regionStreams.add(new RegionStream(rKey, chunks));
                }
            } catch (Throwable ignored) {
            } finally {
                inFlight.remove(rKey);
            }
        });
    }

    static double computeEffectiveBytesPerTick(
            double baseBytesPerTick,
            boolean pingThrottleEnabled,
            int currentPingMs,
            int baselinePingMs,
            int slowPingMs,
            int slowPingDeltaMs,
            int pausePingMs,
            int pausePingDeltaMs) {
        if (baseBytesPerTick <= 0.0) return 0.0;
        if (!pingThrottleEnabled || currentPingMs <= 0) return baseBytesPerTick;
        int base = baselinePingMs > 0 ? baselinePingMs : DEFAULT_BASELINE_PING_MS;
        int delta = currentPingMs - base;
        boolean highAbsolute = currentPingMs >= pausePingMs && base < pausePingMs - 60;
        if (delta >= pausePingDeltaMs || highAbsolute) {
            return 0.0;
        }
        if (delta >= slowPingDeltaMs || currentPingMs >= slowPingMs) {
            return baseBytesPerTick * SLOW_RATE_FACTOR;
        }
        return baseBytesPerTick;
    }

    static void updateBaselinePing(PlayerSendState st, int pingMs, boolean isIdle) {
        if (pingMs <= 0) return;
        int clamped = Math.max(MIN_BASELINE_PING_MS, Math.min(MAX_BASELINE_PING_MS, pingMs));
        if (st.baselinePingMs < 0) {
            st.baselinePingMs = clamped;
            return;
        }
        if (clamped < st.baselinePingMs) {
            st.baselinePingMs = (st.baselinePingMs * 3 + clamped) / 4;
        } else if (isIdle && st.idleTicks >= IDLE_RAISE_BASELINE_TICKS && st.idleTicks % 20 == 0) {
            st.baselinePingMs = (st.baselinePingMs * 7 + clamped) / 8;
        }
    }

    private static byte[] pollRegionPacket(
            PlayerSendState st,
            double maxPlayerBucket,
            double globalByteBudget,
            double maxGlobalBucket) {
        RegionStream rs = st.regionStreams.peek();
        if (rs == null) return null;
        if (rs.nextIdx >= rs.chunks.size()) {
            st.regionStreams.poll();
            st.queuedRegionKeys.remove(rs.regionKey);
            return null;
        }
        byte[] pkt = rs.chunks.get(rs.nextIdx);
        double needP = Math.min(pkt.length, maxPlayerBucket);
        double needG = Math.min(pkt.length, maxGlobalBucket);
        if (st.byteBudget < needP || globalByteBudget < needG) {
            return null;
        }
        rs = st.regionStreams.poll();
        if (rs == null) return null;
        if (rs.nextIdx >= rs.chunks.size()) {
            st.queuedRegionKeys.remove(rs.regionKey);
            return null;
        }
        pkt = rs.chunks.get(rs.nextIdx++);
        if (rs.nextIdx < rs.chunks.size()) {
            st.regionStreams.add(rs);
        } else {
            st.queuedRegionKeys.remove(rs.regionKey);
        }
        return pkt;
    }

    static byte[] pollNextReadyPacket(
            PlayerSendState st,
            double maxPlayerBucket,
            double globalByteBudget,
            double maxGlobalBucket) {
        byte[] ctrl = st.controlQueue.peek();
        if (ctrl != null) {
            double needP = Math.min(ctrl.length, maxPlayerBucket);
            double needG = Math.min(ctrl.length, maxGlobalBucket);
            if (st.byteBudget >= needP && globalByteBudget >= needG) {
                return st.controlQueue.poll();
            }
            return null;
        }
        boolean hasRegion = !st.regionStreams.isEmpty();
        if (hasRegion && st.preferRegionNext) {
            byte[] reg = pollRegionPacket(st, maxPlayerBucket, globalByteBudget, maxGlobalBucket);
            if (reg != null) {
                st.preferRegionNext = false;
                return reg;
            }
            return null;
        }
        byte[] livePkt = st.pendingLiveTrainsPkt;
        if (livePkt != null) {
            double needP = Math.min(livePkt.length, maxPlayerBucket);
            double needG = Math.min(livePkt.length, maxGlobalBucket);
            if (st.byteBudget >= needP && globalByteBudget >= needG) {
                st.pendingLiveTrainsPkt = null;
                if (hasRegion) st.preferRegionNext = true;
                return livePkt;
            }
            return null;
        }
        byte[] markerPkt = st.pendingLiveMarkersPkt;
        if (markerPkt != null) {
            double needP = Math.min(markerPkt.length, maxPlayerBucket);
            double needG = Math.min(markerPkt.length, maxGlobalBucket);
            if (st.byteBudget >= needP && globalByteBudget >= needG) {
                st.pendingLiveMarkersPkt = null;
                if (hasRegion) st.preferRegionNext = true;
                return markerPkt;
            }
            return null;
        }
        byte[] reg = pollRegionPacket(st, maxPlayerBucket, globalByteBudget, maxGlobalBucket);
        if (reg != null) {
            st.preferRegionNext = false;
        }
        return reg;
    }

    private static int safeGetPing(Player p) {
        try {
            return Math.max(0, p.getPing());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void sendPluginPacketSafe(Player p, byte[] pkt) {
        try {
            p.sendPluginMessage(this, MAP_CHANNEL, pkt);
        } catch (Throwable ignored) {}
    }

    private void flushMapQueues() {
        if (this.sendStates.isEmpty()) {
            this.globalByteBudget = 0.0;
            return;
        }
        long nowMs = System.currentTimeMillis();
        double bytesPerTickPlayerBase = this.maxBytesPerSecPlayer / 20.0;
        double bytesPerTickGlobal = this.maxBytesPerSecGlobal / 20.0;
        double maxPlayerBucket = Math.max(this.regionChunkBytes + 64.0, bytesPerTickPlayerBase * 2.0);
        double maxGlobalBucket = Math.max(this.regionChunkBytes + 64.0, bytesPerTickGlobal * 2.0);

        List<Map.Entry<UUID, PlayerSendState>> active = null;
        for (Map.Entry<UUID, PlayerSendState> e : this.sendStates.entrySet()) {
            UUID uid = e.getKey();
            PlayerSendState st = e.getValue();
            Player p = Bukkit.getPlayer(uid);
            if (p == null || !p.isOnline()) {
                this.sendStates.remove(uid);
                this.readingInFlight.remove(uid);
                this.lastManifestReqMs.remove(uid);
                this.lastLiveReqMs.remove(uid);
                this.lastTrackReqMs.remove(uid);
                this.liveSyncWatermarkMs.remove(uid);
                this.liveSyncInFlight.remove(uid);
                continue;
            }
            if (nowMs >= st.liveTrainsSubUntilMs) {
                st.pendingLiveTrainsPkt = null;
                st.pendingLiveMarkersPkt = null;
            }
            if (st.isIdle()) {
                st.idleTicks++;
                st.pausedTicks = 0;
                if ((st.idleTicks % 20) == 1) {
                    st.lastSampledPingMs = safeGetPing(p);
                    updateBaselinePing(st, st.lastSampledPingMs, true);
                }
                st.byteBudget = Math.min(maxPlayerBucket, st.byteBudget + bytesPerTickPlayerBase);
                continue;
            }
            int ping = safeGetPing(p);
            st.lastSampledPingMs = ping;
            st.idleTicks = 0;
            updateBaselinePing(st, ping, false);
            double rate = computeEffectiveBytesPerTick(
                    bytesPerTickPlayerBase,
                    this.pingThrottleEnabled,
                    ping,
                    st.baselinePingMs,
                    this.slowPingMs,
                    this.slowPingDeltaMs,
                    this.pausePingMs,
                    this.pausePingDeltaMs);
            if (rate <= 0.0) {
                st.pausedTicks++;
                if (st.pausedTicks == PAUSE_DROP_STALE_TICKS && !st.regionStreams.isEmpty()) {
                    st.regionStreams.clear();
                    st.queuedRegionKeys.clear();
                }
                if (st.pausedTicks >= PAUSE_DROP_STALE_TICKS && st.pausedTicks % 20 == 0 && ping > 0) {
                    int clamped = Math.max(MIN_BASELINE_PING_MS, Math.min(MAX_BASELINE_PING_MS, ping));
                    if (st.baselinePingMs < clamped) {
                        st.baselinePingMs = (st.baselinePingMs * 7 + clamped) / 8;
                    }
                }
                if (st.pausedTicks <= PAUSE_DROP_STALE_TICKS) {
                    st.byteBudget = Math.min(st.byteBudget, 0.0);
                    if (st.pausedTicks % 10 == 1) {
                        byte[] ctrl = st.controlQueue.peek();
                        if (ctrl != null && ctrl.length > 0
                                && (ctrl[0] == PKT_MANIFEST || ctrl[0] == PKT_TRACK_CURVES)) {
                            st.controlQueue.poll();
                            sendPluginPacketSafe(p, ctrl);
                        }
                    }
                    continue;
                }
                // Sustained high latency (>8s): degrade to gentle trickle floor instead of permanent deadlock
                rate = Math.max(256.0, bytesPerTickPlayerBase * 0.15);
            } else {
                st.pausedTicks = 0;
            }
            st.byteBudget = Math.min(maxPlayerBucket, st.byteBudget + rate);
            if (active == null) active = new ArrayList<>();
            active.add(e);
        }

        this.globalByteBudget = Math.min(maxGlobalBucket, this.globalByteBudget + bytesPerTickGlobal);
        if (active == null || active.isEmpty() || this.globalByteBudget <= 0.0) {
            return;
        }

        int n = active.size();
        int start = Math.floorMod(this.flushCursor, n);
        this.flushCursor = (start + 1) % n;

        boolean progress = true;
        while (progress && this.globalByteBudget > 0.0) {
            progress = false;
            for (int i = 0; i < n && this.globalByteBudget > 0.0; i++) {
                Map.Entry<UUID, PlayerSendState> e = active.get((start + i) % n);
                Player p = Bukkit.getPlayer(e.getKey());
                if (p == null || !p.isOnline()) continue;
                PlayerSendState st = e.getValue();
                byte[] pkt = pollNextReadyPacket(st, maxPlayerBucket, this.globalByteBudget, maxGlobalBucket);
                if (pkt != null) {
                    sendPluginPacketSafe(p, pkt);
                    st.byteBudget -= pkt.length;
                    this.globalByteBudget -= pkt.length;
                    progress = true;
                }
            }
        }
    }

    @EventHandler
    public void onChannelRegister(PlayerRegisterChannelEvent e) {
        if (MAP_CHANNEL.equals(e.getChannel()) && this.mapSyncEnabled) {
            this.scheduleDeferredManifest(e.getPlayer());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID uid = e.getPlayer().getUniqueId();
        this.sendStates.remove(uid);
        this.readingInFlight.remove(uid);
        this.lastManifestReqMs.remove(uid);
        this.lastLiveReqMs.remove(uid);
        this.lastTrackReqMs.remove(uid);
        this.liveSyncWatermarkMs.remove(uid);
        this.liveSyncInFlight.remove(uid);
    }

    // ==================== 现有地名标注逻辑（完全保持兼容） ====================

    private int totalCount() {
        int n = 0;
        for (Map<String, Place> m : this.byWorld.values()) n += m.size();
        return n;
    }

    private Map<String, Place> worldMap(String worldName) {
        return this.byWorld.computeIfAbsent(worldName, k -> new ConcurrentHashMap<>());
    }

    private static boolean isAdmin(CommandSender s) {
        return s.isOp() || s.hasPermission("metronav.admin");
    }

    private static String sanitizeName(String raw) {
        if (raw == null) return "";
        String s = raw.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() > 24) s = s.substring(0, 24).trim();
        return s;
    }

    private String nextId(Map<String, Place> m) {
        int max = 0;
        for (String id : m.keySet()) {
            try {
                max = Math.max(max, Integer.parseInt(id));
            } catch (NumberFormatException ignored) {}
        }
        return String.format(Locale.ROOT, "%03d", max + 1);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        PlayerSendState st = getOrCreateState(p.getUniqueId());
        st.warmupUntilMs = System.currentTimeMillis() + this.joinDelaySeconds * 1000L;
        st.manifestDeferred = false;
        this.syncPlayer(p);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) this.syncPlayer(p);
        }, 60L);
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        Player p = e.getPlayer();
        UUID uid = p.getUniqueId();
        PlayerSendState st = getOrCreateState(uid);
        st.worldEpoch.incrementAndGet();
        st.clearQueues();
        st.manifestDeferred = false;
        st.lastSentTrackCrc = 0;
        st.warmupUntilMs = System.currentTimeMillis() + Math.min(this.joinDelaySeconds, 3) * 1000L;
        this.lastManifestReqMs.remove(uid);
        this.lastLiveReqMs.remove(uid);
        this.lastTrackReqMs.remove(uid);
        this.liveSyncWatermarkMs.remove(uid);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) {
                this.syncPlayer(p);
                if (this.mapSyncEnabled && p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                    this.scheduleDeferredManifest(p);
                }
            }
        }, 5L);
    }

    private void syncWorld(World w) {
        if (w == null) return;
        for (Player p : w.getPlayers()) {
            this.syncPlayer(p);
        }
    }

    private void syncPlayer(Player p) {
        if (p == null || !p.isOnline() || p.getWorld() == null) return;
        Scoreboard sb = p.getScoreboard();
        if (sb == null) return;

        Map<String, Place> labels = this.worldMap(p.getWorld().getName());

        Team meta = sb.getTeam(META_TEAM);
        if (meta == null) meta = sb.registerNewTeam(META_TEAM);
        String metaVal = isAdmin(p) ? "v1|admin" : "v1|user";
        if (!metaVal.equals(meta.getDisplayName())) {
            meta.setDisplayName(metaVal);
        }

        List<Team> stale = new ArrayList<>();
        for (Team t : sb.getTeams()) {
            String tn = t.getName();
            if (tn.startsWith(TEAM_PREFIX) && !META_TEAM.equals(tn)) {
                String id = tn.substring(TEAM_PREFIX.length());
                if (!labels.containsKey(id)) {
                    stale.add(t);
                }
            }
        }
        for (Team t : stale) {
            try { t.unregister(); } catch (Throwable ignored) {}
        }

        for (Place pl : labels.values()) {
            String tn = TEAM_PREFIX + pl.id;
            if (tn.length() > 16) continue;
            try {
                Team t = sb.getTeam(tn);
                if (t == null) t = sb.registerNewTeam(tn);
                String val = pl.payload();
                if (!val.equals(t.getDisplayName())) {
                    t.setDisplayName(val);
                }
            } catch (Throwable ignored) {}
        }
    }

    private void loadLabels() {
        synchronized (this.ioLock) {
            this.byWorld.clear();
            this.hiddenFromMap.clear();
            if (!this.dataFile.exists()) return;
            YamlConfiguration y = YamlConfiguration.loadConfiguration(this.dataFile);
            loadHiddenPlayersFromYaml(y, this.hiddenFromMap);
            ConfigurationSection worlds = y.getConfigurationSection("worlds");
            if (worlds == null) return;
            for (String wName : worlds.getKeys(false)) {
                ConfigurationSection ws = worlds.getConfigurationSection(wName);
                if (ws == null) continue;
                Map<String, Place> m = this.worldMap(wName);
                for (String id : ws.getKeys(false)) {
                    if (id == null || !id.matches("[A-Za-z0-9_.-]{1,11}")) continue;
                    ConfigurationSection ps = ws.getConfigurationSection(id);
                    if (ps == null) continue;
                    String name = sanitizeName(ps.getString("name", ""));
                    if (name.isEmpty()) continue;
                    int x = ps.getInt("x", 0);
                    int z = ps.getInt("z", 0);
                    int col = ps.getInt("color", 0);
                    m.put(id, new Place(id, x, z, col, name));
                }
            }
        }
    }

    static void loadHiddenPlayersFromYaml(YamlConfiguration y, Set<UUID> target) {
        if (y == null || target == null) return;
        for (String raw : y.getStringList("hidden-players")) {
            if (raw == null || raw.isEmpty()) continue;
            try {
                target.add(UUID.fromString(raw.trim()));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    static void saveHiddenPlayersToYaml(YamlConfiguration y, Set<UUID> hidden) {
        if (y == null || hidden == null || hidden.isEmpty()) return;
        List<String> ids = new ArrayList<>(hidden.size());
        for (UUID u : hidden) {
            if (u != null) ids.add(u.toString());
        }
        Collections.sort(ids);
        y.set("hidden-players", ids);
    }

    private YamlConfiguration snapshot() {
        YamlConfiguration y = new YamlConfiguration();
        saveHiddenPlayersToYaml(y, this.hiddenFromMap);
        for (Map.Entry<String, Map<String, Place>> we : this.byWorld.entrySet()) {
            List<Place> list = new ArrayList<>(we.getValue().values());
            list.sort(Comparator.comparing(a -> a.id));
            for (Place pl : list) {
                String base = "worlds." + we.getKey() + "." + pl.id;
                y.set(base + ".name", pl.name);
                y.set(base + ".x", pl.x);
                y.set(base + ".z", pl.z);
                y.set(base + ".color", pl.color);
            }
        }
        return y;
    }

    private void saveAsync() {
        long seq = this.labelsSaveSeq.incrementAndGet();
        YamlConfiguration snap = this.snapshot();
        if (this.isEnabled()) {
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> this.writeYaml(snap, seq));
        } else {
            this.writeYaml(snap, seq);
        }
    }

    private void saveSync() {
        long seq = this.labelsSaveSeq.incrementAndGet();
        this.writeYaml(this.snapshot(), seq);
    }

    private void writeYaml(YamlConfiguration y, long seq) {
        synchronized (this.ioLock) {
            if (seq < this.labelsWrittenSeq) {
                return;
            }
            try {
                if (!this.dataFile.getParentFile().exists()) this.dataFile.getParentFile().mkdirs();
                File tmp = new File(this.dataFile.getParentFile(), this.dataFile.getName() + ".tmp");
                y.save(tmp);
                try {
                    Files.move(tmp.toPath(), this.dataFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable ignored) {
                    Files.move(tmp.toPath(), this.dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                this.labelsWrittenSeq = seq;
            } catch (Exception e) {
                this.getLogger().warning("保存 labels.yml 失败: " + e.getMessage());
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (a.length > 0 && a[0].equalsIgnoreCase("hide") && sender instanceof Player pl) {
            UUID uid = pl.getUniqueId();
            if (this.hiddenFromMap.remove(uid)) {
                this.saveAsync();
                pl.sendMessage(PREFIX + ChatColor.GREEN + "已恢复在全城地图上对其他玩家显示你的位置");
            } else {
                this.hiddenFromMap.add(uid);
                this.saveAsync();
                pl.sendMessage(PREFIX + ChatColor.YELLOW + "已开启地图隐身（已持久化保存，重启不失效），其他玩家将不再在 MetroNav 地图上看到你的坐标");
            }
            return true;
        }
        if (!isAdmin(sender)) {
            sender.sendMessage(PREFIX + ChatColor.RED + "只有管理员可以编辑地图地名（普通玩家可用 /maplabel hide 切换地图隐身）");
            return true;
        }
        if (a.length == 0) {
            sender.sendMessage(PREFIX + ChatColor.WHITE + "用法:");
            sender.sendMessage(ChatColor.GRAY + " · /maplabel add <地名> [颜色0-4]  在脚下位置添加地名");
            sender.sendMessage(ChatColor.GRAY + " · /maplabel del <编号或地名>  删除指定地名");
            sender.sendMessage(ChatColor.GRAY + " · /maplabel list  查看当前世界全部地名");
            sender.sendMessage(ChatColor.GRAY + " · /maplabel reload  重载地名与地图缓存并全服广播");
            sender.sendMessage(ChatColor.GRAY + " · /maplabel reloadmaps  重新扫描服务端静态 .xwmc 底图目录");
            sender.sendMessage(ChatColor.GRAY + " · /maplabel refresh [半径1-8]  限速重扫脚下周边区块并实时推送全服（适用于 WorldEdit 粘贴后）");
            return true;
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload")) {
            this.reloadConfig();
            this.loadSyncConfig();
            this.loadLabels();
            for (Player p : Bukkit.getOnlinePlayers()) this.syncPlayer(p);
            sender.sendMessage(PREFIX + ChatColor.GREEN + "已重载 " + this.totalCount() + " 个地名与配置（"
                    + this.formatSyncSummary() + "），正在刷新底图缓存与 MTR 轨道曲线...");
            this.scanMapsAsync(sender);
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> this.refreshTrackBundlesAsync(true, sender));
            return true;
        }
        if (sub.equals("reloadmaps")) {
            sender.sendMessage(PREFIX + ChatColor.YELLOW + "正在异步扫描地图缓存目录...");
            this.scanMapsAsync(sender);
            return true;
        }
        if (!(sender instanceof Player p)) {
            sender.sendMessage(PREFIX + "该子指令只能由游戏内玩家执行");
            return true;
        }
        World w = p.getWorld();

        if (sub.equals("refresh")) {
            int radius = 4;
            if (a.length >= 2) {
                try {
                    radius = Math.max(1, Math.min(8, Integer.parseInt(a[1])));
                } catch (NumberFormatException ignored) {}
            }
            int pcx = p.getLocation().getBlockX() >> 4;
            int pcz = p.getLocation().getBlockZ() >> 4;
            int queued = 0;
            long readyTs = System.currentTimeMillis() - LIVE_DEBOUNCE_MS;
            Map<Long, Long> dirty = this.dirtyChunksByWorld.computeIfAbsent(w.getName(), k -> new ConcurrentHashMap<>());
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (w.isChunkLoaded(pcx + dx, pcz + dz)) {
                        dirty.put(pairKey(pcx + dx, pcz + dz), readyTs);
                        queued++;
                    }
                }
            }
            p.sendMessage(PREFIX + ChatColor.GREEN + "已将周边 " + queued + " 个已加载区块加入限速刷新队列，数秒内自动推送至全服地图");
            return true;
        }

        Map<String, Place> m = this.worldMap(w.getName());

        if (sub.equals("list")) {
            if (m.isEmpty()) {
                p.sendMessage(PREFIX + "当前世界暂无地图地名");
                return true;
            }
            List<Place> list = new ArrayList<>(m.values());
            list.sort(Comparator.comparing(x -> x.id));
            p.sendMessage(PREFIX + ChatColor.AQUA + "当前世界共有 " + list.size() + " 个地名:");
            for (Place pl : list) {
                p.sendMessage(ChatColor.GRAY + " [" + pl.id + "] " + ChatColor.WHITE + pl.name
                        + ChatColor.DARK_GRAY + " (" + pl.x + ", " + pl.z + ") " + COLOR_NAMES[pl.color]);
            }
            return true;
        }

        if (sub.equals("add") && a.length >= 2) {
            int col = 0;
            int endIdx = a.length;
            if (a.length >= 3) {
                try {
                    int parsed = Integer.parseInt(a[a.length - 1]);
                    if (parsed >= 0 && parsed <= 4) {
                        col = parsed;
                        endIdx = a.length - 1;
                    }
                } catch (NumberFormatException ignored) {}
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < endIdx; i++) {
                if (i > 1) sb.append(' ');
                sb.append(a[i]);
            }
            String name = sanitizeName(sb.toString());
            if (name.isEmpty()) {
                p.sendMessage(PREFIX + ChatColor.RED + "地名不能为空");
                return true;
            }
            Location loc = p.getLocation();
            String id = this.nextId(m);
            Place pl = new Place(id, loc.getBlockX(), loc.getBlockZ(), col, name);
            m.put(id, pl);
            this.saveAsync();
            this.syncWorld(w);
            p.sendMessage(PREFIX + ChatColor.GREEN + "已添加地名 [" + id + "] " + ChatColor.WHITE + name
                    + ChatColor.GRAY + " (" + pl.x + ", " + pl.z + ")，已同步全服");
            return true;
        }

        if (sub.equals("set") && a.length >= 6) {
            String rawId = a[1].trim();
            int x, z, col;
            try {
                x = Integer.parseInt(a[2]);
                z = Integer.parseInt(a[3]);
                col = Integer.parseInt(a[4]);
            } catch (NumberFormatException ex) {
                p.sendMessage(PREFIX + ChatColor.RED + "坐标或颜色格式无效");
                return true;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 5; i < a.length; i++) {
                if (i > 5) sb.append(' ');
                sb.append(a[i]);
            }
            String name = sanitizeName(sb.toString());
            if (name.isEmpty()) {
                p.sendMessage(PREFIX + ChatColor.RED + "地名不能为空");
                return true;
            }
            String id = (rawId.equalsIgnoreCase("new") || !m.containsKey(rawId)) ? this.nextId(m) : rawId;
            if ((TEAM_PREFIX + id).length() > 16) {
                id = this.nextId(m);
            }
            Place pl = new Place(id, x, z, col, name);
            m.put(id, pl);
            this.saveAsync();
            this.syncWorld(w);
            p.sendMessage(PREFIX + ChatColor.GREEN + "已保存地名 [" + id + "] " + ChatColor.WHITE + name
                    + ChatColor.GRAY + " (" + x + ", " + z + ")");
            return true;
        }

        if (sub.equals("del") && a.length >= 2) {
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < a.length; i++) {
                if (i > 1) sb.append(' ');
                sb.append(a[i]);
            }
            String target = sb.toString().trim();
            Place removed = m.remove(target);
            if (removed == null) {
                for (Map.Entry<String, Place> e : new ArrayList<>(m.entrySet())) {
                    if (e.getValue().name.equalsIgnoreCase(target)) {
                        removed = m.remove(e.getKey());
                        break;
                    }
                }
            }
            if (removed == null) {
                p.sendMessage(PREFIX + ChatColor.RED + "未找到地名: " + target);
                return true;
            }
            this.saveAsync();
            this.syncWorld(w);
            p.sendMessage(PREFIX + ChatColor.YELLOW + "已删除地名 [" + removed.id + "] " + ChatColor.WHITE + removed.name);
            return true;
        }

        p.sendMessage(PREFIX + ChatColor.RED + "用法: /maplabel <add|set|del|list|reload|reloadmaps|refresh>");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (!isAdmin(s)) return out;
        if (a.length == 1) {
            out = List.of("add", "del", "list", "reload", "reloadmaps", "refresh");
        } else if (a.length == 2 && a[0].equalsIgnoreCase("del") && s instanceof Player p) {
            Map<String, Place> m = this.worldMap(p.getWorld().getName());
            for (Place pl : m.values()) {
                out.add(pl.id);
                out.add(pl.name);
            }
        } else if (a.length == 2 && a[0].equalsIgnoreCase("refresh")) {
            out = List.of("2", "4", "6", "8");
        }
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase(Locale.ROOT);
        List<String> filtered = new ArrayList<>();
        for (String o : out) {
            if (o.toLowerCase(Locale.ROOT).startsWith(last)) filtered.add(o);
        }
        return filtered;
    }
}
