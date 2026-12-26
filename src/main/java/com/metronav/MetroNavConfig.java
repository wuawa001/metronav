package com.metronav;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public class MetroNavConfig {
    public boolean hudEnabled = true;
    public boolean pathLineEnabled = true;
    public boolean beaconEnabled = true;
    /** 界面主题：false = 深邃毛玻璃夜间模式（默认），true = 晴朗毛玻璃浅色模式（Apple Maps / 高德日间风格）。 */
    public boolean lightTheme = false;
    public double arrivalRadius = 40.0;
    public double walkArrivalRadius = 4.0;
    public double transferPenaltySeconds = 150.0;
    public double boardingPenaltySeconds = 45.0;
    public double dwellSeconds = 20.0;
    public double walkSpeedMps = 4.3;
    public double metroSpeedMps = 15.0;
    public double offRouteWarnBlocks = 24.0;
    public int offRouteWarnTicks = 40;
    public boolean autoRoad = true;
    public int roadSpacing = 2;
    /** 车道级驾车导航模式：false = 地铁+步行（默认），true = 驾车车道导航。 */
    public boolean driveMode = false;
    public double driveSpeedMps = 12.0;
    public double driveArrivalRadius = 6.0;
    /** 交互地图 3D 建筑立体渲染开关（默认开启）。 */
    public boolean map3dBuildings = true;
    /** 界面语言：auto = 自动跟随系统/游戏语言，或手动指定 zh_cn / zh_tw / en_us / ja_jp。 */
    public String language = "auto";
    /** 地铁到站提前一站预警与音效提示开关（默认开启）。 */
    public boolean arrivalAlertEnabled = true;
    /** 语音报站开关（默认开启；关闭后仅播放清脆原版提示音，资源包仍可随时覆盖自定义语音）。 */
    public boolean voiceAnnouncement = true;
    /** 报站播报音量（0.1~1.0，默认 1.0）。 */
    public double voiceVolume = 1.0;
    /** 报站语种模式：0=粤港澳三语极简（默认），1=纯普通话快速。 */
    public int voiceMode = 0;
    /** 导航期间自动关闭 MTR 自带语音与聊天报站，导航结束/取消后自动恢复（默认开启）。 */
    public boolean muteMtrAnnouncements = true;
    /** 极简纯地铁线网视图模式（关闭地形底图与 3D 建筑以提升流畅度与线路可读性）。 */
    public boolean schematicMapMode = false;
    /** 导航 HUD 停靠角落：0=左上（默认），1=右上，2=左下，3=右下。 */
    public int hudCorner = 0;
    /** 导航 HUD 缩放倍率（默认 1.0，范围 0.65~1.50）。 */
    public double hudScale = 1.0;
    /** 地图上是否显示 MTR 实时运行列车光点（默认开启）。 */
    public boolean showLiveTrains = true;
    /** 联机地图是否显示服务端推送的在线好友、本人载具与市政事件标点（默认开启）。 */
    public boolean showLiveMarkers = true;
    /** 保持字段默认 0，确保 Gson 读取无此字段的旧版 metronav.json 时能识别并迁移。 */
    public int configVersion = 0;
    public double transferMaxBlocks = 0.0;
    public boolean transferWalkAtTerminalOnly = true;
    public boolean stationPointFromPlatform = false;
    public int roadMaxNodes = 30000;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static MetroNavConfig INSTANCE = new MetroNavConfig();

    static {
        INSTANCE.configVersion = 2;
    }

    private MetroNavConfig() {}

    public static MetroNavConfig get() {
        return INSTANCE;
    }

    private static double clamp(double v, double min, double max, double def) {
        if (!Double.isFinite(v)) return def;
        return Math.max(min, Math.min(max, v));
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private void sanitize() {
        arrivalRadius = clamp(arrivalRadius, 2.0, 200.0, 40.0);
        walkArrivalRadius = clamp(walkArrivalRadius, 1.0, 50.0, 4.0);
        driveArrivalRadius = clamp(driveArrivalRadius, 1.5, 60.0, 6.0);
        walkSpeedMps = clamp(walkSpeedMps, 0.5, 50.0, 4.3);
        metroSpeedMps = clamp(metroSpeedMps, 1.0, 120.0, 15.0);
        driveSpeedMps = clamp(driveSpeedMps, 1.0, 80.0, 12.0);
        transferPenaltySeconds = clamp(transferPenaltySeconds, 0.0, 3600.0, 150.0);
        boardingPenaltySeconds = clamp(boardingPenaltySeconds, 0.0, 3600.0, 45.0);
        dwellSeconds = clamp(dwellSeconds, 0.0, 600.0, 20.0);
        offRouteWarnBlocks = clamp(offRouteWarnBlocks, 4.0, 500.0, 24.0);
        offRouteWarnTicks = clampInt(offRouteWarnTicks, 1, 600);
        roadSpacing = clampInt(roadSpacing, 1, 4);
        transferMaxBlocks = clamp(transferMaxBlocks, 0.0, 1000.0, 0.0);
        roadMaxNodes = clampInt(roadMaxNodes, 1000, 200000);
        hudCorner = clampInt(hudCorner, 0, 3);
        hudScale = clamp(hudScale, 0.65, 1.50, 1.0);
        voiceVolume = clamp(voiceVolume, 0.1, 1.0, 1.0);
        voiceMode = clampInt(voiceMode, 0, 1);
        language = I18n.normalizeConfig(language);
    }

    public static void load() {
        Path path = null;
        try {
            path = FabricLoader.getInstance().getConfigDir().resolve("metronav.json");
            if (Files.exists(path)) {
                MetroNavConfig loaded = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), MetroNavConfig.class);
                if (loaded != null) {
                    boolean migrated = false;
                    if (loaded.configVersion < 2) {
                        loaded.autoRoad = true;
                        if (loaded.roadSpacing > 2 || loaded.roadSpacing < 1) {
                            loaded.roadSpacing = 2;
                        }
                        loaded.configVersion = 2;
                        migrated = true;
                    }
                    loaded.sanitize();
                    INSTANCE = loaded;
                    if (migrated) {
                        save();
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("[MetroNav] Failed to load metronav.json (" + e.getMessage() + "), backing up and using defaults.");
            if (path != null && Files.exists(path)) {
                try {
                    Files.copy(path, path.resolveSibling("metronav.json.bak"), StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void save() {
        try {
            Path path = FabricLoader.getInstance().getConfigDir().resolve("metronav.json");
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling("metronav.json.tmp");
            Files.writeString(tmp, GSON.toJson(INSTANCE), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable ignored) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.out.println("[MetroNav] Failed to save metronav.json: " + e.getMessage());
        }
    }
}
