package com.metronav.map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.metronav.I18n;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;

/**
 * 玩家个人常去地点存储：一键「家」、个人收藏夹（最多 16 项）与最近去过记录（最多 6 项）。
 * 按服务器 + 维度隔离，原子落盘至 {@code config/metronav-personal/<server>__<dim>.json}。
 */
public final class PersonalPlaceStore {
    private static final int MAX_FAVORITES = 16;
    private static final int MAX_RECENTS = 6;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final PersonalPlaceStore INSTANCE = new PersonalPlaceStore();

    public static PersonalPlaceStore get() {
        return INSTANCE;
    }

    public static final class Entry {
        public String name;
        public double x;
        public double y;
        public double z;
        public long stationId;
        public long lastUsedMs;

        public Entry() {}

        public Entry(String name, double x, double y, double z, long stationId, long lastUsedMs) {
            this.name = name;
            this.x = x;
            this.y = y;
            this.z = z;
            this.stationId = stationId;
            this.lastUsedMs = lastUsedMs;
        }
    }

    private static final class Data {
        Entry home;
        List<Entry> favorites = new ArrayList<>();
        List<Entry> recents = new ArrayList<>();
    }

    private String loadedKey = "";
    private Entry home = null;
    private final List<Entry> favorites = new ArrayList<>();
    private final List<Entry> recents = new ArrayList<>();

    private PersonalPlaceStore() {}

    public void ensureLoaded(Minecraft client) {
        if (client == null || client.level == null) return;
        String key = worldKey(client);
        if (!key.equals(this.loadedKey)) {
            this.loadedKey = key;
            loadFrom(localFile(client, key));
        }
    }

    public Entry getHome(Minecraft client) {
        ensureLoaded(client);
        return this.home;
    }

    public List<Entry> getFavorites(Minecraft client) {
        ensureLoaded(client);
        return Collections.unmodifiableList(this.favorites);
    }

    public List<Entry> getRecents(Minecraft client) {
        ensureLoaded(client);
        return Collections.unmodifiableList(this.recents);
    }

    public boolean isFavorite(Minecraft client, String name, double x, double z) {
        ensureLoaded(client);
        return findFavoriteIndex(name, x, z) >= 0;
    }

    public void setHome(Minecraft client, String name, double x, double y, double z, long stationId) {
        ensureLoaded(client);
        String clean = sanitize(name, I18n.tr("metronav.personal.home"));
        this.home = new Entry(clean, x, y, z, stationId, System.currentTimeMillis());
        saveTo(localFile(client, this.loadedKey));
    }

    /** 切换收藏状态：返回 true 表示已加入收藏，false 表示已取消收藏。 */
    public boolean toggleFavorite(Minecraft client, String name, double x, double y, double z, long stationId) {
        ensureLoaded(client);
        int idx = findFavoriteIndex(name, x, z);
        if (idx >= 0) {
            this.favorites.remove(idx);
            saveTo(localFile(client, this.loadedKey));
            return false;
        }
        String clean = sanitize(name, I18n.tr("metronav.common.pin_coords", Math.round(x), Math.round(z)));
        this.favorites.add(0, new Entry(clean, x, y, z, stationId, System.currentTimeMillis()));
        while (this.favorites.size() > MAX_FAVORITES) {
            this.favorites.remove(this.favorites.size() - 1);
        }
        saveTo(localFile(client, this.loadedKey));
        return true;
    }

    public void recordRecent(Minecraft client, String name, double x, double y, double z, long stationId) {
        if (client == null || client.level == null) return;
        ensureLoaded(client);
        String clean = sanitize(name, String.format(Locale.ROOT, "(%d, %d)", Math.round(x), Math.round(z)));
        this.recents.removeIf(e -> (e.name != null && e.name.equalsIgnoreCase(clean))
                || Math.hypot(e.x - x, e.z - z) <= 18.0);
        this.recents.add(0, new Entry(clean, x, y, z, stationId, System.currentTimeMillis()));
        while (this.recents.size() > MAX_RECENTS) {
            this.recents.remove(this.recents.size() - 1);
        }
        saveTo(localFile(client, this.loadedKey));
    }

    private int findFavoriteIndex(String name, double x, double z) {
        for (int i = 0; i < this.favorites.size(); i++) {
            Entry e = this.favorites.get(i);
            if (Math.hypot(e.x - x, e.z - z) <= 18.0) return i;
            if (name != null && !name.isEmpty() && name.equalsIgnoreCase(e.name)) return i;
        }
        return -1;
    }

    private static String sanitize(String raw, String fallback) {
        if (raw == null) return fallback;
        String s = raw.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.isEmpty() || "目的地".equals(s) || "Destination".equalsIgnoreCase(s)) return fallback;
        return s.length() > 24 ? s.substring(0, 24).trim() : s;
    }

    private static final java.util.regex.Pattern NON_SAFE_PAT = java.util.regex.Pattern.compile("[^a-z0-9._-]");
    private static volatile Object cachedLevelRef = null;
    private static volatile Object cachedDimRef = null;
    private static volatile String cachedWorldKey = "";

    private static String worldKey(Minecraft client) {
        Object lvl = client != null ? client.level : null;
        Object dimObj = (lvl != null) ? client.level.dimension() : null;
        if (lvl != null && lvl == cachedLevelRef && dimObj == cachedDimRef && !cachedWorldKey.isEmpty()) {
            return cachedWorldKey;
        }
        String dim = (client.level != null && client.level.dimension() != null)
                ? client.level.dimension().location().toString()
                : "overworld";
        String srv = "local";
        if (client.getCurrentServer() != null && client.getCurrentServer().ip != null) {
            srv = "mp_" + client.getCurrentServer().ip;
        } else if (client.getSingleplayerServer() != null) {
            srv = "sp_" + client.getSingleplayerServer().getWorldData().getLevelName();
        }
        String out = NON_SAFE_PAT.matcher((srv + "__" + dim).toLowerCase(Locale.ROOT)).replaceAll("_");
        cachedLevelRef = lvl;
        cachedDimRef = dimObj;
        cachedWorldKey = out;
        return out;
    }

    private static Path localFile(Minecraft client, String key) {
        Path base = (client != null && client.gameDirectory != null) ? client.gameDirectory.toPath() : Path.of(".");
        return base.resolve("config").resolve("metronav-personal").resolve(key + ".json");
    }

    /** 包内可见，便于单元测试直接验证读写与原子落盘。 */
    void loadFrom(Path file) {
        try {
            if (file == null || !Files.exists(file)) {
                this.home = null;
                this.favorites.clear();
                this.recents.clear();
                return;
            }
            Data d = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Data.class);
            if (d == null) return;
            this.home = (d.home != null && d.home.name != null && !d.home.name.trim().isEmpty()) ? d.home : null;
            this.favorites.clear();
            if (d.favorites != null) {
                for (Entry e : d.favorites) {
                    if (e != null && e.name != null && !e.name.trim().isEmpty()) {
                        this.favorites.add(e);
                        if (this.favorites.size() >= MAX_FAVORITES) break;
                    }
                }
            }
            this.recents.clear();
            if (d.recents != null) {
                for (Entry e : d.recents) {
                    if (e != null && e.name != null && !e.name.trim().isEmpty()) {
                        this.recents.add(e);
                        if (this.recents.size() >= MAX_RECENTS) break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    void saveTo(Path file) {
        if (file == null) return;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Data d = new Data();
            d.home = this.home;
            d.favorites = new ArrayList<>(this.favorites);
            d.recents = new ArrayList<>(this.recents);
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Files.writeString(tmp, GSON.toJson(d), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable ignored) {
        }
    }
}
