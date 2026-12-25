# opPNciTY-MapLabels（MetroNav 配套服务端插件）

零依赖的 Bukkit / Spigot / Paper / Mohist 1.20.x 配套服务端插件，为 [MetroNav](../README_zh.md) 客户端提供三项服务端增强能力（客户端不装此插件仍可完全正常作为纯客户端模组使用）：

1. **管理员地图地名全服实时同步**
   - 管理员（OP 或拥有 `metronav.admin` 权限）可在客户端地图顶部点击「地名」按钮直接点图写/改/删地名，或使用 `/maplabel` 指令管理；
   - 通过玩家当前计分板上的隐形无成员队伍（`mn_p_*`）静默同步，不刷屏、不覆盖第三方侧边栏/TAB 计分板。
2. **新玩家进服自动同步全城底图（无需开放额外端口）**
   - 将服务端或管理员的 Xaero Level-0 缓存文件（`<rx>_<rz>.xwmc`）放入 `plugins/opPNciTYMapLabels/maps/<世界名>/`（主世界一般为 `maps/world/`）；
   - 新玩家（含未安装 Xaero's World Map 的玩家）进服后通过内置插件通道 `metronav:map` 由近到远自动流式接收，按 CRC32 永久缓存到本地，下次进服 0 流量秒开。
3. **建筑与道路变更全服实时增量同步**
   - 监听地表可见高度的方块放置/破坏/自然变化/爆炸（地下挖矿、修地下地铁零开销跳过），经 2.5 秒防抖合并与每 0.5 秒最多 2 个轻量 `ChunkSnapshot` 异步采样压缩，实时向全服在线玩家广播约 0.5~1 KB 的区块增量补丁，2D 底图、3D 建筑高度与避障路网同步刷新；
   - 实时增量持久化保存于 `plugins/opPNciTYMapLabels/live/<世界名>.mnd`，后续进服新玩家自动在静态 `.xwmc` 之上叠加全部最新改动，老玩家重连仅按时间戳增量补拉离线期间变动区块。

## 安装与部署

1. 从本仓库 [Releases](https://github.com/wuawa001/metronav/releases) 或 `releases/` 目录下载 `opPNciTY-MapLabels-1.5.2.jar`，放入服务端 `plugins/` 目录并重启服务器。
2. *（可选，开启新玩家全城底图同步）* 将 Xaero Level-0 缓存目录（`cache_1/`）下的 `*_*.xwmc` 文件复制到 `plugins/opPNciTYMapLabels/maps/world/`，重启服务器或执行 `/maplabel reloadmaps`。

## 管理员指令与权限

权限节点：`metronav.admin`（默认 OP 拥有）。

| 指令 | 说明 |
| --- | --- |
| `/maplabel add <地名> [颜色0-4]` | 在当前脚下坐标添加地名（颜色：0=区域, 1=商圈, 2=公园, 3=市政, 4=社区） |
| `/maplabel del <编号或地名>` | 删除指定地名并同步全服 |
| `/maplabel list` | 列出当前世界全部地名 |
| `/maplabel reload` | 重载地名配置与静态底图缓存并通知全服 |
| `/maplabel reloadmaps` | 仅异步重新扫描 `maps/` 静态 `.xwmc` 目录并通知在线玩家增量同步 |
| `/maplabel refresh [半径1-8]` | 限速重扫脚下周边已加载区块并实时推送全服（适用于 WorldEdit 批量粘贴后） |
| `/maplabel hide` | 普通玩家可用，切换是否在全服好友实时地图上隐藏自己的位置（持久化保存，重启不失效） |

## 通信协议概览（通道 `metronav:map`）

- `0x01`：客户端请求 / 服务端下发当前世界 `.xwmc` 区域清单（`rx, rz, size, crc32`）；
- `0x02`：客户端按距离由近到远请求区域 / 服务端以默认 8 KB 分片轮询交错流式下发（默认单玩家限速 40 KB/s、全服上限 100 KB/s，并启用 Ping 自适应背压限流，可在 `config.yml` 调整后 `/maplabel reload` 热生效）；
- `0x03`：客户端按本地最新时间戳请求离线增量 / 服务端实时推送 DEFLATE 压缩的 16x16 区块颜色与高度补丁；
- `0x04`：客户端上报本地轨道曲线 CRC32 / 服务端按需分片下发 DEFLATE 压缩的 MTR 4 全城真实弯曲轨道曲线（全城仅约 15~30 KB，解决联机远处线路呈直线的问题）；
- `0x05`：客户端开图心跳订阅 / 服务端每 400ms 按需推送全城 MTR 4 真实物理列车实时速度、坐标、车门、信号停车与晚点遥测（内容无变化自动去重跳发，关图 0 流量）；
- `0x06`：客户端开图心跳订阅 / 服务端每 1 秒按需推送同世界未隐身在线好友、玩家本人已召唤载具（`opPNciTYVehicles`）与当前城市事件/地铁竞速赛目标点（`opPNciTYPhone`），缓存反射、内容去重、关图 0 流量。

## 从源码编译

需要 JDK 17 与 Spigot/Paper API 1.20.1+ JAR：

```bash
javac --release 17 -encoding UTF-8 -cp spigot-api-1.20.1.jar -d build/classes \
  src/main/java/com/opcity/maplabels/*.java
cp src/main/resources/plugin.yml src/main/resources/config.yml build/classes/
jar cf opPNciTY-MapLabels-1.5.2.jar -C build/classes .
```
