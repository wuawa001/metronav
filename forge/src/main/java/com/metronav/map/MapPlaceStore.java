package com.metronav.map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.metronav.I18n;
import net.minecraft.client.Minecraft;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 管理员地图地名标注存储与联机同步器（纯原版 Scoreboard Team 同步，兼容 Fabric/Forge 1.20.1 & 1.20.4）。
 *
 * <ul>
 *   <li>联机服安装 opPNciTY-MapLabels 插件时：自动读取服务端同步的隐形队伍 {@code mn_p_*}，
 *       管理员在地图上新增/修改/删除地名时通过 {@code /maplabel} 指令提交，全服玩家秒级同步；</li>
 *   <li>单人模式或未安装同步插件的服务器：自动落盘到 {@code config/metronav-places/<world>.json}。</li>
 * </ul>
 */
public final class MapPlaceStore {
    public static final String TEAM_PREFIX = "mn_p_";
    public static final String META_TEAM = "mn_p_meta";

    /** 5 套高德/Apple Maps 风格地标预设色。 */
    public static final int[] PALETTE = {
            0x38BDF8, // 0: 青蓝（区域/通用地标）
            0xF59E0B, // 1: 琥珀（商圈/广场）
            0x10B981, // 2: 翠绿（公园/景点）
            0xF43F5E, // 3: 玫红（市政/地标建筑）
            0xA78BFA  // 4: 紫罗兰（社区/住宅）
    };

    public static final String[] PALETTE_NAMES = {
            "区域", "商圈", "公园", "市政", "社区"
    };

    public static String categoryName(int idx) {
        return I18n.tr("metronav.place.cat." + clampColor(idx));
    }

    public static final class Place {
        public String id;
        public int x;
        public int z;
        public int colorIndex;
        public String name;

        public Place() {
        }

        public Place(String id, int x, int z, int colorIndex, String name) {
            this.id = id;
            this.x = x;
            this.z = z;
            this.colorIndex = clampColor(colorIndex);
            this.name = name;
        }

        public int rgb() {
            return PALETTE[clampColor(this.colorIndex)];
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type LIST_TYPE = new TypeToken<List<Place>>() {}.getType();
    private static final MapPlaceStore INSTANCE = new MapPlaceStore();

    private final List<Place> places = new ArrayList<>();
    private boolean serverSynced = false;
    private boolean serverAdmin = false;
    private String loadedLocalKey = "";
    private long lastSyncMs = 0L;

    private MapPlaceStore() {
    }

    public static MapPlaceStore get() {
        return INSTANCE;
    }

    public static int clampColor(int idx) {
        if (idx < 0 || idx >= PALETTE.length) {
            return 0;
        }
        return idx;
    }

    public List<Place> all() {
        return Collections.unmodifiableList(this.places);
    }

    public boolean isServerSynced() {
        return this.serverSynced;
    }

    public boolean canEdit(Minecraft client) {
        if (client == null || client.player == null) {
            return false;
        }
        if (this.serverSynced) {
            return this.serverAdmin || client.player.hasPermissions(2);
        }
        return client.isLocalServer() || client.player.hasPermissions(2);
    }

    /** 刷新地名列表（节流 250ms；打开地图或每半秒调用开销可忽略）。 */
    public void sync(Minecraft client, boolean force) {
        if (client == null || client.level == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && now - this.lastSyncMs < 250L) {
            return;
        }
        this.lastSyncMs = now;

        Scoreboard sb = client.level.getScoreboard();
        PlayerTeam meta = sb != null ? sb.getPlayerTeam(META_TEAM) : null;
        if (meta != null) {
            this.serverSynced = true;
            String metaStr = meta.getDisplayName() != null ? meta.getDisplayName().getString() : "";
            this.serverAdmin = metaStr.toLowerCase(Locale.ROOT).contains("admin");

            List<Place> synced = new ArrayList<>();
            for (PlayerTeam team : sb.getPlayerTeams()) {
                String tname = team.getName();
                if (!tname.startsWith(TEAM_PREFIX) || META_TEAM.equals(tname)) {
                    continue;
                }
                String raw = team.getDisplayName() != null ? team.getDisplayName().getString() : "";
                Place p = parseTeamPayload(tname.substring(TEAM_PREFIX.length()), raw);
                if (p != null) {
                    synced.add(p);
                }
            }
            synced.sort(Comparator.comparing(a -> a.id));
            this.places.clear();
            this.places.addAll(synced);
            return;
        }

        // 无服务端同步插件：回退至按世界隔离的本地 JSON 存储
        this.serverSynced = false;
        this.serverAdmin = false;
        String key = worldKey(client);
        if (!key.equals(this.loadedLocalKey)) {
            this.loadedLocalKey = key;
            loadLocal(client, key);
        }
    }

    public static Place parseTeamPayload(String id, String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String[] parts = raw.split("\\|", 4);
        if (parts.length < 4) {
            return null;
        }
        try {
            int x = Integer.parseInt(parts[0].trim());
            int z = Integer.parseInt(parts[1].trim());
            int col = Integer.parseInt(parts[2].trim());
            String name = parts[3].trim();
            if (name.isEmpty()) {
                return null;
            }
            return new Place(id, x, z, col, name);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() > 24) {
            s = s.substring(0, 24).trim();
        }
        return s;
    }

    /** 新增或编辑地名（联机发 /maplabel 指令全服同步，单人写本地 JSON）。 */
    public String savePlace(Minecraft client, String editId, int x, int z, int colorIndex, String rawName) {
        String name = sanitizeName(rawName);
        if (name.isEmpty() || client == null || client.player == null) {
            return null;
        }
        int col = clampColor(colorIndex);
        boolean isEdit = editId != null && !editId.isEmpty();

        if (this.serverSynced) {
            String targetId = isEdit ? editId : "new";
            if (client.player.connection != null) {
                client.player.connection.sendCommand(
                        "maplabel set " + targetId + " " + x + " " + z + " " + col + " " + name);
            }
            // 乐观更新本地列表，界面立即反馈，下一拍自动与服务端对齐
            if (isEdit) {
                for (Place p : this.places) {
                    if (editId.equals(p.id)) {
                        p.x = x;
                        p.z = z;
                        p.colorIndex = col;
                        p.name = name;
                        break;
                    }
                }
            } else {
                this.places.add(new Place("tmp_" + (System.currentTimeMillis() & 0xFFFF), x, z, col, name));
            }
            this.lastSyncMs = System.currentTimeMillis() + 300L;
            return name;
        }

        // 本地模式持久化
        if (isEdit) {
            for (Place p : this.places) {
                if (editId.equals(p.id)) {
                    p.x = x;
                    p.z = z;
                    p.colorIndex = col;
                    p.name = name;
                    saveLocal(client);
                    return name;
                }
            }
        }
        String newId = nextLocalId();
        this.places.add(new Place(newId, x, z, col, name));
        saveLocal(client);
        return name;
    }

    /** 删除已有地名。 */
    public boolean deletePlace(Minecraft client, String id) {
        if (id == null || id.isEmpty() || client == null || client.player == null) {
            return false;
        }
        if (this.serverSynced) {
            if (client.player.connection != null) {
                client.player.connection.sendCommand("maplabel del " + id);
            }
            this.places.removeIf(p -> id.equals(p.id));
            this.lastSyncMs = System.currentTimeMillis() + 300L;
            return true;
        }
        boolean removed = this.places.removeIf(p -> id.equals(p.id));
        if (removed) {
            saveLocal(client);
        }
        return removed;
    }

    public Place nearest(double wx, double wz, double maxDist) {
        Place best = null;
        double bestD2 = maxDist * maxDist;
        for (Place p : this.places) {
            double dx = p.x - wx;
            double dz = p.z - wz;
            double d2 = dx * dx + dz * dz;
            if (d2 <= bestD2) {
                bestD2 = d2;
                best = p;
            }
        }
        return best;
    }

    private String nextLocalId() {
        int max = 0;
        for (Place p : this.places) {
            try {
                max = Math.max(max, Integer.parseInt(p.id));
            } catch (NumberFormatException ignored) {
            }
        }
        return String.format(Locale.ROOT, "%03d", max + 1);
    }

    private static String worldKey(Minecraft client) {
        String dim = (client.level != null && client.level.dimension() != null)
                ? client.level.dimension().location().toString()
                : "overworld";
        String srv = "local";
        if (client.getCurrentServer() != null && client.getCurrentServer().ip != null) {
            srv = "mp_" + client.getCurrentServer().ip;
        } else if (client.getSingleplayerServer() != null) {
            srv = "sp_" + client.getSingleplayerServer().getWorldData().getLevelName();
        }
        String raw = (srv + "__" + dim).toLowerCase(Locale.ROOT);
        return raw.replaceAll("[^a-z0-9._-]", "_");
    }

    private static Path localFile(Minecraft client, String key) {
        Path base = client.gameDirectory != null ? client.gameDirectory.toPath() : Path.of(".");
        return base.resolve("config").resolve("metronav-places").resolve(key + ".json");
    }

    private void loadLocal(Minecraft client, String key) {
        try {
            Path file = localFile(client, key);
            if (!Files.exists(file)) {
                this.places.clear();
                return;
            }
            List<Place> list = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), LIST_TYPE);
            List<Place> parsed = new ArrayList<>();
            if (list != null) {
                for (Place p : list) {
                    if (p != null && p.name != null && !p.name.trim().isEmpty()) {
                        p.colorIndex = clampColor(p.colorIndex);
                        parsed.add(p);
                    }
                }
            }
            this.places.clear();
            for (Place p : parsed) {
                if (p.id == null || p.id.isEmpty()) {
                    p.id = nextLocalId();
                }
                this.places.add(p);
            }
        } catch (Throwable ignored) {
        }
    }

    private void saveLocal(Minecraft client) {
        if (this.loadedLocalKey.isEmpty()) {
            this.loadedLocalKey = worldKey(client);
        }
        try {
            Path file = localFile(client, this.loadedLocalKey);
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Files.writeString(tmp, GSON.toJson(this.places), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable ignored) {
        }
    }
}
