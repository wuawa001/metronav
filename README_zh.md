# MetroNav 地铁导航

<p align="center"><img src="logo.png" width="180" alt="MetroNav"></p>

<p align="center">
  <a href="https://github.com/wuawa001/metronav/releases/tag/v1.7.9-v53"><img src="https://img.shields.io/github/v/release/wuawa001/metronav?label=最新版&color=00E5FF" alt="Latest release"></a>
  <a href="https://github.com/wuawa001/metronav/releases"><img src="https://img.shields.io/github/downloads/wuawa001/metronav/total?label=下载量&color=00E5FF" alt="Downloads"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/wuawa001/metronav?color=00E5FF" alt="License"></a>
  <img src="https://img.shields.io/badge/Minecraft-1.20.1%20%7C%201.20.4-62B47A" alt="Minecraft">
  <img src="https://img.shields.io/badge/加载器-Fabric%20%7C%20Forge-ffb4b4" alt="Fabric and Forge">
</p>

一个 **Fabric & Forge 纯客户端模组**，为 [MTR（Minecraft Transit Railway）](https://modrinth.com/mod/mtr) 提供「**地图点选导航**」：
在地图上搜索站点或点一个点，自动规划 **地铁 + 步行** 混合路线，并在屏幕 HUD 与 3D 世界内给出精准指引。

- **真实弯曲地铁轨道与全图无视距实时列车**：全网路线与导航路径均按 MTR 真实轨道曲线绘制（支持联机持久化缓存）；全维度无视距限制实时追踪在运列车（单人非阻塞异步快照 + 联机时刻表弯曲插值），支持行驶方向指示、地图状态短签、悬停实时状态卡（真实 km/h 车速、当前 -> 下一站、车门状态、正晚点、编组、乘客数）、点击列车锁定跟随视角，以及 HUD 与车站悬停实时到站倒计时；
- **多方案选路对比、游戏内设置抽屉与坐标/分享**：支持「最快 / 少换乘 / 少步行 / 地铁联运 / 全程驾车」一键切换对比；地图右侧新增设置面板，支持 HUD 四角停靠、缩放比例与各项 3D 指引即时调整；支持坐标直搜、可选一键回家/停止导航快捷键与目的地聊天栏一键分享；
- **现代玻璃拟态 UI 与双主题**：高德 / Apple Maps 风格全屏交互地图、单线有序站点详情条与半透明毛玻璃卡片，支持**深邃夜间 / 晴朗浅色**一键实时切换；
- **真实外观 3D 城市地图（GPU 静态网格）**：基于 Xaero 1:1 高度图按 2x2 格精细挤出建筑真实轮廓并直接贴地图纹理，配合双级 LOD 与深度缓冲斜投影，兼顾建筑真实形态与流畅帧率；
- **全城智能避障与标点/车道地铁联运**：近景 3D 碰撞箱 + 远景 Xaero 1:1 高度图无缝拼接，支持全样式道路与自然山地避障；地图任意标点、地名导航、多段「分段」标点及「车道」模式均可自动规划步行/驾车 + MTR 地铁联运；
- **拼音首字母模糊搜站、一键回家/收藏夹、管理员地名与线路筛选**：左上角悬浮搜索框免切中文输入法即可按拼音首字母（含常见多音字）与模糊匹配搜车站/线路/地名，点开搜索框即显示一键回家、个人收藏夹与最近去过；支持管理员一键写地名（配服务端同步插件）与线路图例高亮；
- **升级导航 HUD 与地铁到站提醒**：大尺寸光泽转向/列车方牌、彩色胶囊换乘链徽章、独立「下一站 / 转向 / 换乘」悬浮提示条、地铁提前一站钟声预警与顶部毛玻璃到站横幅、进度条与预计到达时间；
- **点选即导航**：像真实导航 App 一样点一下即刻出发，并支持「分段标点」连续规划多段行程；
- **丝滑地图体验**：全城线路单批次 GPU 绘制，支持惯性滑行拖动、以鼠标为中心的平滑缩放、镜头飞跃动画与动态脉冲标记；
- **Xaero 地图无缝对接**：通过 XaeroLib 地图着色器直读实时显存底图，并支持 `.xwmc` / `.xwmc.outdated` / `.zip` 全缓存与内置地形兜底；
- **联机与全服底图实时同步**：本模组可纯客户端独立使用（服务器无需安装）；搭配本仓库内置的可选服务端孪生插件 [`opPNciTY-MapLabels`](plugin/README.md) 后，支持管理员地名全服同步、新玩家进服免额外端口自动流式获取完整城市底图（无需安装 Xaero 也能看 2D/3D 城市地图），以及全服建筑/道路变更的秒级实时刷新；
- **多语言自动适配与即时切换**：默认跟随玩家游戏/系统语言自动切换（内置简体中文、繁體中文、English、日本語），也可在地图右侧控制坞或车站目录顶栏免重载一键手动切换；
- **内置三语地铁报站、极简纯线网与联机实时叠加层**：模组内置普通话/粤语/英语报站语音（支持三语/普通话/仅铃声切换与音量调节）、零地形渲染极简纯线网模式、联机实测列车实时到站倒计时、聊天栏分享坐标一键导航浮条，以及配合 `opPNciTY-MapLabels 1.5.0` 的在线好友/本人载具/市政事件实时标点（开图按需下发、关图零流量）；
- **MTR 可选依赖**：没装 MTR 也能正常使用地图与纯步行导航。

> English: [README.md](README.md)

---

## 一、支持版本与下载

| 项目 | 版本 |
| --- | --- |
| Minecraft | 1.20.1 / 1.20.4 |
| 模组加载器 | **Fabric**（Fabric Loader 0.15+）与 **Forge**（1.20.1 需 47+ / 1.20.4 需 49+） |
| 必需前置 | Fabric 版需对应版本 Fabric API；Forge 版无额外前置 |
| 可选模组 | MTR 4.0.5（地铁导航）、Xaero's World Map（地图底图） |
| Java | 17 及以上 |

### 按版本与加载器选择 JAR（[前往最新推荐版 v1.7.9-v53](https://github.com/wuawa001/metronav/releases/tag/v1.7.9-v53)）

| 平台与用途 | 对应文件 |
| --- | --- |
| Minecraft 1.20.4 — **Fabric**（客户端） | `metronav-mc1.20.4-1.7.9-guide-v53.jar` |
| Minecraft 1.20.4 — **Forge**（客户端） | `metronav-mc1.20.4-1.7.9-forge-v53.jar` |
| Minecraft 1.20.1 — **Fabric**（客户端） | `metronav-mc1.20.1-1.7.9-fabric-v53.jar` |
| Minecraft 1.20.1 — **Forge**（客户端） | `metronav-mc1.20.1-1.7.9-forge-v53.jar` |
| Spigot / Paper / Mohist 1.20.x — **可选服务端配套插件** | `opPNciTY-MapLabels-1.5.2.jar`（[插件文档与源码](plugin/README.md)） |

> 本模组为**纯客户端模组**，放入你自己的 `mods` 文件夹即可，**服务器无需安装模组**。
> 如需开启「全服地名同步 + 新玩家自动获取全城底图（含 Ping 自适应限流）+ 建筑变更实时更新 + 弯曲轨道/列车/好友实时标点」，可将配套插件 `opPNciTY-MapLabels-1.5.2.jar` 放入服务端 `plugins/` 目录，详见 [plugin/README.md](plugin/README.md)。
> `v1.0.0` ～ `v1.7.9-v52` 历史版本均已过时且**不推荐使用**，请直接下载最新版本 **`v1.7.9-v53`**。

## 二、安装

1. 安装对应 MC 版本的 **Fabric Loader（+ Fabric API）** 或 **Forge**；
2. *（可选，需要地铁导航）* 安装 **MTR 4.0.5**；
3. *（可选，需要 Xaero 地图底图）* 安装 **Xaero's World Map**；
4. 将对应版本的 MetroNav jar 放入 `.minecraft/mods/` 并启动游戏。

> **提示**：建议在启动器（HMCL / PCL2 / BakaXL 等）中开启**版本隔离**，避免不同版本的模组、配置和地图缓存互相冲突。

## 三、使用方法

### 1. 打开地图
按 **N 键**（可在 选项 → 按键设置 中修改）。

地图底图自动选择：
- 装有 Xaero's World Map → 自动优先使用 **Xaero 已探索缓存与实时显存地图**；
- 否则 → 使用**内置地形图**（高度图采样）。

### 2. 点选与交互
- **左上角搜索框**：输入车站名或线路名实时联想，点击或回车飞镜定位并生成路线预览；
- **线路图例筛选**：点击「线路」展开所有 MTR 线路，点选即可在地图上高亮特定线路、淡化其余线路；
- **右侧控制坞**：快捷放大/缩小、定位与跟随玩家、全图概览、一键切换**深色/浅色毛玻璃主题**、关闭地图；
- **左键点击地图**：设为终点并自动开始导航（靠近车站自动吸附站点）；
- **拖拽 / 甩动**：带惯性滑行的平滑平移；**滚轮**：以鼠标指针为中心的平滑缩放；**右键**：取消导航 / 撤销上一个途经点。

### 3. 跟随导航
- **左上角 HUD**：大尺寸光泽转向/列车方牌、彩色胶囊换乘链徽章、独立「下一站 / 转向 / 换乘」悬浮提示条、圆角进度条、实时速度、朝向与预计到达时间；
- **快车识别**：线路代码含 `k` 或线路名含「快车」的自动标注为快车；
- **3D 指引**：步行 = 贴地青色指引线 + 信标；地铁 = 线路色指引线 + 车站光柱；
- **到站判定**：进入车站占地范围自动推进至下一步。

## 四、没有 MTR 时

- 不装 MTR 时**步行导航照常可用**（点击地图任意位置即可）；
- 点击【车站列表】会弹出 MTR 下载提示。

## 五、配置文件

`.minecraft/config/metronav.json`：

```json
{
  "hudEnabled": true,
  "pathLineEnabled": true,
  "beaconEnabled": true,
  "lightTheme": false,
  "language": "auto",
  "arrivalRadius": 40.0,
  "walkArrivalRadius": 4.0,
  "transferPenaltySeconds": 150.0,
  "boardingPenaltySeconds": 45.0,
  "dwellSeconds": 20.0,
  "walkSpeedMps": 4.3
}
```

## 六、从源码构建

环境要求：JDK 17、Gradle。

### Fabric（1.20.4 / 1.20.1）
1. 把 `MTR-fabric-4.0.5+1.20.4.jar` / `MTR-fabric-4.0.5+1.20.1.jar` 放到 `libs/`；
2. 执行构建：
   ```bash
   gradle build -Pminecraft_version=1.20.4 -Pfabric_api_version=0.97.3+1.20.4 -Pmtr_jar=libs/MTR-fabric-4.0.5+1.20.4.jar
   gradle build -Pminecraft_version=1.20.1 -Pfabric_api_version=0.92.2+1.20.1 -Pmtr_jar=libs/MTR-fabric-4.0.5+1.20.1.jar
   ```
3. 产物在 `build/libs/` 下。

### Forge（1.20.1 / 1.20.4）
1. 把 `MTR-forge-4.0.5+1.20.1.jar` 放进根目录的 `libs/`；
2. 进入 `forge/` 构建：
   ```bash
   cd forge
   gradle build
   ```
3. 产物在 `forge/build/libs/` 下。

## 七、常见问题

- **线路显示 0**：进服后稍等几秒自动请求 MTR 线路数据；确认服务器已装 MTR 4.0.5 并点【刷新数据】重试。
- **地图有空白**：Xaero 仅缓存探索过的区域，新探索区域会通过实时底图自动显示。
- **短暂闪出 MTR 仪表盘**：拉取全服线路数据时的正常现象，约 1 秒自动关闭。

完整更新日志见 [CHANGELOG.md](CHANGELOG.md)。

## 八、开源许可

**GNU General Public License v3.0 (GPL-3.0)** —— 详见 [LICENSE](LICENSE)。

> 本模组的 `region.xaero` 解析部分参考了 GPL-3.0 的 [XaerosMapFormat](https://github.com/DanDucky/XaerosMapFormat) 项目，故整体采用 GPL-3.0。
> 第三方组件与声明详见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。
