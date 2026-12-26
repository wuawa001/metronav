package com.metronav;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraftforge.fml.loading.FMLPaths;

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
    /** 地铁平均旅行速度（m/s）。MTR 的 TransportMode 默认只有 20 km/h ≈ 5.56 m/s，
     *  比步行(4.3 m/s)快不了多少，会让规划器永远选全程步行；本服 12号线 平均旅速 15 m/s。 */
    public double metroSpeedMps = 15.0;
    /** 判定「偏离路线」的横向阈值（格）；实际用的是 max(本值, 航点半径*6)。 */
    public double offRouteWarnBlocks = 24.0;
    /** 连续多少 tick 都偏出走廊才提示，避免正常绕路时闪警告。 */
    public int offRouteWarnTicks = 40;

    /** 自动识别步行路网与实时避障：读世界方块碰撞箱 + A*，自动绕开建筑墙体、围栏和水域。
     *  关掉就退回旧的直线步行（用来对照/救急）。 */
    public boolean autoRoad = true;
    /** 撒点格距（格）。近距离自动使用 1 格精确避障，远距离使用 2 格并校验全部中间格。 */
    public int roadSpacing = 2;
    /** 车道级驾车导航模式：false = 地铁+步行（默认），true = 驾车车道导航。 */
    public boolean driveMode = false;
    /** 驾车平均估算车速（m/s，约 43 km/h）。 */
    public double driveSpeedMps = 12.0;
    /** 驾车模式航点到达半径（格）。 */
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
    /** 配置迁移版本号：字段保持默认 0，确保 Gson 反序列化旧版 metronav.json 时能识别并自动迁移。 */
    public int configVersion = 0;
    /** 两个站区相距这么近（水平格）就当可以步行换乘。
     *  很多服的换乘站是两块相邻但不相连的 station area（上下行分站、地上海下分站），
     *  数据里它们没有边，规划器就会当成「到不了」，退化成全程步行。 */
    public double transferMaxBlocks = 0.0;
    /** 站外换乘只允许在线路两端做。中途下车走过去会让规划器把「再坐一站」换成
     *  「走一段」，导航就会提前让你换乘（人还在前一站）。 */
    public boolean transferWalkAtTerminalOnly = true;
    /** 站坐标是否采信「站台两端的中点」。MTR 里没落盘的 Position 是 (0,0,0)，
     *  畸形长站台的中点也会跑偏，一旦采信就会「早一站 / 乱认站」，所以默认关闭：
     *  站坐标仍用站点区中心（旧行为），只有你确认服上的站台数据可信才打开。 */
    public boolean stationPointFromPlatform = false;
    /** 一次规划最多展开多少节点（性能上限，超了就退回直线）。 */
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
            path = FMLPaths.CONFIGDIR.get().resolve("metronav.json");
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
            Path path = FMLPaths.CONFIGDIR.get().resolve("metronav.json");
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
