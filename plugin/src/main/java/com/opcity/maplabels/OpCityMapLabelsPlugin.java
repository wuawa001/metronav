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

    private static final int MANIFEST_BATCH = 1400;
    private static final int CHUNK_SIZE = 20000;
    private static final int MAX_REGION_BYTES = 4 * 1024 * 1024;
    private static final int MAX_QUEUE_PER_PLAYER = 96;
    private static final int MAX_IN_FLIGHT_PER_PLAYER = 3;
    private static final long MANIFEST_COOLDOWN_MS = 2000L;
    private static final long LIVE_SYNC_COOLDOWN_MS = 3000L;
    private static final long MAX_LIVE_FILE_BYTES = 32L * 1024L * 1024L;
    private static final int BYTES_PER_TICK_PLAYER = 42000;  // ~840 KB/s per player
    private static final int BYTES_PER_TICK_GLOBAL = 240000; // ~4.8 MB/s server cap

    // 实时区块增量采样限流常量（硬保证主线程 < 0.3ms/tick）
    private static final long LIVE_DEBOUNCE_MS = 2500L;
    private static final int LIVE_SNAPSHOTS_PER_HALF_SEC = 2;
    private static final int MAX_LIVE_CHUNKS_PER_WORLD = 4096;
    private static final int LIVE_MAGIC = 0x4D4E4C56; // "MNLV"

    private final Map<String, Map<String, Place>> byWorld = new ConcurrentHashMap<>();
    private final Object ioLock = new Object();
    private final Object liveIoLock = new Object();
    private File dataFile;

    // 静态 .xwmc 底图索引
    private File mapsRoot;
    private volatile Map<String, Map<Long, RegionEntry>> mapCatalog = Collections.emptyMap();
    private final Map<UUID, Queue<byte[]>> sendQueues = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Long>> readingInFlight = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastManifestReqMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastLiveReqMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> liveSyncWatermarkMs = new ConcurrentHashMap<>();
    private final Set<UUID> liveSyncInFlight = ConcurrentHashMap.newKeySet();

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

    @Override
    public void onEnable() {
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

        // 每 0.5 秒最多对 2 个节流到期的脏区块取轻量 ChunkSnapshot 并异步采样广播
        Bukkit.getScheduler().runTaskTimer(this, this::processDirtyChunksTick, 20L, 10L);

        // 每 10 秒异步落盘有变动的实时增量文件
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::saveDirtyLiveWorlds, 200L, 200L);

        for (Player p : Bukkit.getOnlinePlayers()) {
            this.syncPlayer(p);
        }
        this.scanMapsAsync(null);
        this.getLogger().info("opPNciTYMapLabels v" + this.getDescription().getVersion()
                + " 已启用，共加载 " + this.totalCount() + " 个地名，" + this.totalLiveChunkCount() + " 个实时增量区块");
    }

    @Override
    public void onDisable() {
        this.saveSync();
        this.saveDirtyLiveWorlds();
        try {
            Bukkit.getMessenger().unregisterIncomingPluginChannel(this, MAP_CHANNEL, this);
            Bukkit.getMessenger().unregisterOutgoingPluginChannel(this, MAP_CHANNEL);
        } catch (Throwable ignored) {}
        this.sendQueues.clear();
        this.readingInFlight.clear();
        this.lastManifestReqMs.clear();
        this.lastLiveReqMs.clear();
        this.liveSyncWatermarkMs.clear();
        this.liveSyncInFlight.clear();
        this.dirtyChunksByWorld.clear();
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
            if (w == null) {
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
                World w = Bukkit.getWorld(worldName);
                if (w == null) return;
                for (Player p : w.getPlayers()) {
                    if (p.isOnline() && p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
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
                            nmsReflectChecked = true;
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
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                        this.sendManifestTo(p);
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
        if (w == null) return Collections.emptyMap();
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
        int totalChunks = Math.max(1, (data.length + CHUNK_SIZE - 1) / CHUNK_SIZE);
        List<byte[]> chunks = new ArrayList<>(totalChunks);
        for (int idx = 0; idx < totalChunks; idx++) {
            int off = idx * CHUNK_SIZE;
            int len = Math.min(CHUNK_SIZE, data.length - off);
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

    private void enqueuePacket(UUID uid, byte[] pkt) {
        Queue<byte[]> q = this.sendQueues.computeIfAbsent(uid, k -> new ConcurrentLinkedQueue<>());
        if (q.size() < MAX_QUEUE_PER_PLAYER * 4) {
            q.add(pkt);
        }
    }

    private void sendManifestTo(Player p) {
        sendManifestTo(p, true);
    }

    private void sendManifestTo(Player p, boolean bypassCooldown) {
        if (p == null || !p.isOnline() || p.getWorld() == null) return;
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
        this.sendQueues.computeIfAbsent(uid, k -> new ConcurrentLinkedQueue<>());
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            if (!this.sendQueues.containsKey(uid)) return;
            try {
                List<byte[]> pkts = encodeManifestPackets(wName, cat);
                for (byte[] pkt : pkts) {
                    if (!this.sendQueues.containsKey(uid)) break;
                    enqueuePacket(uid, pkt);
                }
            } catch (Throwable t) {
                this.getLogger().warning("发送地图清单失败 (" + uid + "): " + t.getMessage());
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
                this.sendManifestTo(player, false);
            } else if (type == PKT_REGION && message.length >= 5) {
                int rx = in.readShort();
                int rz = in.readShort();
                this.handleRegionRequest(player, rx, rz);
            } else if (type == PKT_LIVE_CHUNK && message.length >= 9) {
                long sinceTs = in.readLong();
                this.handleLiveSyncRequest(player, sinceTs);
            }
        } catch (Throwable ignored) {}
    }

    private void handleLiveSyncRequest(Player player, long sinceTs) {
        World w = player.getWorld();
        if (w == null) return;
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
        this.sendQueues.computeIfAbsent(uid, k -> new ConcurrentLinkedQueue<>());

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
                list.sort((a, b) -> {
                    long da = (long) (a.cx - pcx) * (a.cx - pcx) + (long) (a.cz - pcz) * (a.cz - pcz);
                    long db = (long) (b.cx - pcx) * (b.cx - pcx) + (long) (b.cz - pcz) * (b.cz - pcz);
                    return Long.compare(da, db);
                });
                for (LiveChunkEntry e : list) {
                    if (!this.sendQueues.containsKey(uid)) break;
                    try {
                        enqueuePacket(uid, encodeLiveChunkPacket(e));
                    } catch (IOException ignored) {}
                }
                if (this.sendQueues.containsKey(uid)) {
                    this.liveSyncWatermarkMs.put(uid, maxSentTs);
                }
            } finally {
                this.liveSyncInFlight.remove(uid);
            }
        });
    }

    private void handleRegionRequest(Player player, int rx, int rz) {
        UUID uid = player.getUniqueId();
        Queue<byte[]> q = this.sendQueues.computeIfAbsent(uid, k -> new ConcurrentLinkedQueue<>());
        if (q.size() >= MAX_QUEUE_PER_PLAYER) {
            return;
        }
        Map<Long, RegionEntry> cat = this.resolveCatalogForWorld(player.getWorld());
        long rKey = pairKey(rx, rz);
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
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                if (!this.sendQueues.containsKey(uid)) return;
                byte[] data = Files.readAllBytes(entry.file.toPath());
                if (data.length < 16 || data.length > MAX_REGION_BYTES) return;
                CRC32 crc = new CRC32();
                crc.update(data);
                int actualCrc = (int) crc.getValue();
                List<byte[]> chunks = encodeRegionChunks(rx, rz, actualCrc, data);
                if (this.sendQueues.containsKey(uid) && q.size() < MAX_QUEUE_PER_PLAYER) {
                    q.addAll(chunks);
                }
            } catch (Throwable ignored) {
            } finally {
                inFlight.remove(rKey);
            }
        });
    }

    private void flushMapQueues() {
        if (this.sendQueues.isEmpty()) return;
        int globalBytes = 0;
        for (Map.Entry<UUID, Queue<byte[]>> e : this.sendQueues.entrySet()) {
            if (globalBytes >= BYTES_PER_TICK_GLOBAL) break;
            Player p = Bukkit.getPlayer(e.getKey());
            Queue<byte[]> q = e.getValue();
            if (p == null || !p.isOnline()) {
                this.sendQueues.remove(e.getKey());
                this.readingInFlight.remove(e.getKey());
                continue;
            }
            int playerBytes = 0;
            while (playerBytes < BYTES_PER_TICK_PLAYER && globalBytes < BYTES_PER_TICK_GLOBAL) {
                byte[] pkt = q.poll();
                if (pkt == null) break;
                try {
                    p.sendPluginMessage(this, MAP_CHANNEL, pkt);
                } catch (Throwable ignored) {}
                playerBytes += pkt.length;
                globalBytes += pkt.length;
            }
        }
    }

    @EventHandler
    public void onChannelRegister(PlayerRegisterChannelEvent e) {
        if (MAP_CHANNEL.equals(e.getChannel())) {
            Player p = e.getPlayer();
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (p.isOnline()) this.sendManifestTo(p);
            }, 10L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID uid = e.getPlayer().getUniqueId();
        this.sendQueues.remove(uid);
        this.readingInFlight.remove(uid);
        this.lastManifestReqMs.remove(uid);
        this.lastLiveReqMs.remove(uid);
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
        this.syncPlayer(p);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) this.syncPlayer(p);
        }, 60L);
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        Player p = e.getPlayer();
        UUID uid = p.getUniqueId();
        Queue<byte[]> q = this.sendQueues.get(uid);
        if (q != null) q.clear();
        this.lastManifestReqMs.remove(uid);
        this.lastLiveReqMs.remove(uid);
        this.liveSyncWatermarkMs.remove(uid);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) {
                this.syncPlayer(p);
                if (p.getListeningPluginChannels().contains(MAP_CHANNEL)) {
                    this.sendManifestTo(p);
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
        this.byWorld.clear();
        if (!this.dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(this.dataFile);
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

    private YamlConfiguration snapshot() {
        YamlConfiguration y = new YamlConfiguration();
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
        YamlConfiguration snap = this.snapshot();
        if (this.isEnabled()) {
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> this.writeYaml(snap));
        } else {
            this.writeYaml(snap);
        }
    }

    private void saveSync() {
        this.writeYaml(this.snapshot());
    }

    private void writeYaml(YamlConfiguration y) {
        synchronized (this.ioLock) {
            try {
                if (!this.dataFile.getParentFile().exists()) this.dataFile.getParentFile().mkdirs();
                y.save(this.dataFile);
            } catch (Exception e) {
                this.getLogger().warning("保存 labels.yml 失败: " + e.getMessage());
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!isAdmin(sender)) {
            sender.sendMessage(PREFIX + ChatColor.RED + "只有管理员可以编辑地图地名（需要 OP 或 metronav.admin 权限）");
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
            this.loadLabels();
            for (Player p : Bukkit.getOnlinePlayers()) this.syncPlayer(p);
            sender.sendMessage(PREFIX + ChatColor.GREEN + "已重载 " + this.totalCount() + " 个地名，正在刷新地图缓存...");
            this.scanMapsAsync(sender);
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
