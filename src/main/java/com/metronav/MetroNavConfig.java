package com.metronav;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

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

    public static void load() {
        try {
            Path path = FabricLoader.getInstance().getConfigDir().resolve("metronav.json");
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
                    INSTANCE = loaded;
                    if (migrated) {
                        save();
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static void save() {
        try {
            Path path = FabricLoader.getInstance().getConfigDir().resolve("metronav.json");
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(INSTANCE), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }
}
