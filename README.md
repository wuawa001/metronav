# MetroNav

<p align="center"><img src="logo.png" width="180" alt="MetroNav"></p>

<p align="center">
  <a href="https://github.com/wuawa001/metronav/releases/tag/v1.7.9-v53"><img src="https://img.shields.io/github/v/release/wuawa001/metronav?label=Latest&color=00E5FF" alt="Latest release"></a>
  <a href="https://github.com/wuawa001/metronav/releases"><img src="https://img.shields.io/github/downloads/wuawa001/metronav/total?label=Downloads&color=00E5FF" alt="Downloads"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/wuawa001/metronav?color=00E5FF" alt="License"></a>
  <img src="https://img.shields.io/badge/Minecraft-1.20.1%20%7C%201.20.4-62B47A" alt="Minecraft">
  <img src="https://img.shields.io/badge/Loader-Fabric%20%7C%20Forge-ffb4b4" alt="Fabric and Forge">
</p>

A **client-side Fabric & Forge mod** that adds map-based navigation for [MTR (Minecraft Transit Railway)](https://modrinth.com/mod/mtr): search stations or click any point on the full-bleed map to automatically plan a combined **metro + walking** route, guided by a modern glassmorphic turn-by-turn HUD and camera-aligned 3D world lines.

- **Real curved MTR tracks & full-world live trains**: renders true curved MTR track geometry (never straight station-to-station segments) with persistent per-world track caching; tracks all active MTR trains across the entire dimension regardless of render distance, showing directional markers, live status tags (speed, boarding/doors, current -> next station, punctuality, cars, passengers), hover cards, click-to-follow camera lock, and live next-train countdowns in HUD and station popups.
- **Multi-route alternatives, in-game HUD settings & sharing**: compare Fastest / Fewer Transfers / Less Walking / Drive P+R alternatives with one click; customize HUD corner, scale, 3D guides, beacons, arrival alerts, and live trains directly inside the map settings drawer; search raw coordinates, bind optional Home/Stop hotkeys, and share destinations to chat & clipboard.
- **Modern frosted-glass UI & Dark/Light themes**: Apple Maps / Amap-inspired edge-to-edge interactive map, single-line vertical station detail strip, and glassmorphic panels with one-click Dark/Light theme switching.
- **Real-appearance 3D city map (GPU static VBO)**: extrudes actual building silhouettes from Xaero's 1:1 heightmaps with real map textures, dual-level LOD, and depth-buffered oblique projection for smooth 60+ FPS performance.
- **Cross-city obstacle avoidance & Drive/Walk + Metro transit**: real block collision-shape near-field avoidance combined with Xaero 1:1 heightmap far-field routing across all road styles and natural terrain; map clicks, place pins, multi-segment waypoints, and Driving mode all automatically integrate MTR metro lines when faster.
- **In-map Pinyin/fuzzy search, favorites/Home, admin place labels & line filtering**: floating search bar supports Chinese Pinyin initials (including polyphonic characters) and fuzzy matching without switching IMEs, surfaces one-click Home, personal favorites, and recent destinations when opened, plus one-click admin place-name labeling (with optional server sync plugin) and collapsible metro line filtering.
- **Upgraded turn-by-turn HUD & arrival alerts**: bold glossy maneuver/train sign box, colored capsule transfer pill chain, dedicated floating "Next Station / Turn / Transfer" sub-card, one-stop-ahead metro arrival chime and top frosted-glass alert banner, sleek progress bar, speed, and ETA.
- **Click-to-navigate**: click anywhere on the map to start, or use **multi-segment waypoint mode** to chain stops.
- **Smooth map experience**: batched GPU route rendering, inertial pan gliding, cursor-anchored smooth zoom, camera fly-to animations, and live pulsing markers.
- **Xaero WorldMap integration**: reads Xaero's live GPU textures via XaeroLib's map shader plus Level-0 `.xwmc` / `.xwmc.outdated` / `.zip` caches, with a built-in terrain fallback.
- **Multiplayer, instant city map & live server sync**: pure client-side mod (no server installation required). When paired with the optional companion plugin [`opPNciTY-MapLabels`](plugin/README.md) in this repo, new players automatically stream the full city map over the existing Minecraft connection (even without Xaero's World Map installed) and receive live 2D/3D block-change updates across the server.
- **Multi-language UI (Auto + instant in-game switcher)**: automatically follows your Minecraft/system language (`zh_cn`, `zh_tw`, `en_us`, `ja_jp`) and lets you switch languages anytime from the map dock or station directory without reloading resource packs.
- **Bundled trilingual metro PA, schematic mode & live multiplayer overlays**: includes built-in Mandarin/Cantonese/English station announcements (with volume and mode controls), pure-line schematic view for high FPS, multiplayer live arrival countdowns estimated from server train telemetry, one-click navigation for incoming chat-shared coordinates, and optional server-pushed live markers (`0x06`) for visible friends, player vehicles, and city events.
- **MTR is optional**: walking navigation works even without MTR.

> 中文说明：[README_zh.md](README_zh.md)

---

## Supported versions

| | Version |
| --- | --- |
| Minecraft | 1.20.1 / 1.20.4 |
| Mod loaders | **Fabric** (Loader 0.15+) & **Forge** (47+ for 1.20.1 / 49+ for 1.20.4) |
| Required | Fabric API (Fabric builds only) |
| Optional | MTR 4.0.5 (metro routing), Xaero's World Map (map backdrop) |
| Java | 17+ |

### Download the right JAR ([Latest Release v1.7.9-v53](https://github.com/wuawa001/metronav/releases/tag/v1.7.9-v53))

| Target | File |
| --- | --- |
| Minecraft 1.20.4 — **Fabric** (Client) | `metronav-mc1.20.4-1.7.9-guide-v53.jar` |
| Minecraft 1.20.4 — **Forge** (Client) | `metronav-mc1.20.4-1.7.9-forge-v53.jar` |
| Minecraft 1.20.1 — **Fabric** (Client) | `metronav-mc1.20.1-1.7.9-fabric-v53.jar` |
| Minecraft 1.20.1 — **Forge** (Client) | `metronav-mc1.20.1-1.7.9-forge-v53.jar` |
| Spigot / Paper / Mohist 1.20.x — **Optional Server Plugin** | `opPNciTY-MapLabels-1.5.2.jar` ([docs & source](plugin/README.md)) |

> **Client-side mod** — place the matching MetroNav jar in your client `.minecraft/mods/` folder; servers do **not** need MetroNav installed.
> **Optional companion plugin** — drop `opPNciTY-MapLabels-1.5.2.jar` into your server's `plugins/` folder to enable server-wide admin place labels, automatic full-city map streaming with Ping-adaptive throttling, real-time 2D/3D building-change sync, curved MTR 4 tracks, live trains, and live friend/vehicle/event markers. See [plugin/README.md](plugin/README.md).
> Older releases (`v1.0.0` – `v1.7.9-v52`) are deprecated and not recommended; please use **`v1.7.9-v53`**.

## Installation

1. Install **Fabric Loader** (+ matching **Fabric API**) or **Minecraft Forge** for your MC version.
2. *(Optional)* Install **MTR 4.0.5** for metro navigation.
3. *(Optional)* Install **Xaero's World Map** for the explored map backdrop.
4. Put the matching MetroNav jar into `.minecraft/mods/` and launch the game.

> **Tip**: Enable **version isolation** in your launcher (HMCL / PCL2 / BakaXL, etc.) so mods, configs, and Xaero map data stay cleanly separated per Minecraft version.

## Usage

### 1. Open the map
Press **N** (rebindable in Options → Controls).

The map backdrop is chosen automatically:
- Xaero's World Map available → **Xaero explored & live map** (including `.xwmc` / `.xwmc.outdated` caches and live GPU tiles on brand-new servers);
- otherwise → **built-in terrain** (heightmap sampling).

### 2. Search, filter & navigate
- **Top-left search bar**: live station/line autocomplete — click or press Enter to fly to a station and preview the route.
- **Line legend & filter**: toggle the **Lines** panel to highlight specific metro lines on the map while dimming all others.
- **Right control dock**: zoom `+`/`-`, locate/follow player, fit overview, one-click **Dark/Light frosted-glass theme** toggle, and close.
- **Left-click map**: set destination and start navigating (snaps to nearby stations automatically).
- **Drag & flick**: smooth inertial panning; **scroll**: cursor-anchored smooth zoom; **right-click**: cancel / undo waypoint.

### 3. Follow the route
- **HUD (top-left)**: bold glossy maneuver/train sign tile, colored capsule transfer pill chain, floating "Next Station / Turn / Transfer" cue bar, rounded progress bar, speed, compass heading, and ETA clock.
- **Express detection**: lines whose code contains `k` or name contains "快车" are labeled as express.
- **3D guidance**: camera-aligned cyan ground line + beacons for walking; line-colored guide + station pillars for metro.
- **Arrival**: entering a station's footprint automatically advances to the next leg.

## Without MTR

- Walking navigation works normally (click anywhere on the map).
- Clicking **Station List** opens an MTR download prompt.

## Configuration

`.minecraft/config/metronav.json`:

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

## Building from source

Requirements: JDK 17, Gradle.

### Fabric (1.20.4 / 1.20.1)
1. Place `MTR-fabric-4.0.5+1.20.4.jar` / `MTR-fabric-4.0.5+1.20.1.jar` in `libs/`.
2. Run:
   ```bash
   gradle build -Pminecraft_version=1.20.4 -Pfabric_api_version=0.97.3+1.20.4 -Pmtr_jar=libs/MTR-fabric-4.0.5+1.20.4.jar
   gradle build -Pminecraft_version=1.20.1 -Pfabric_api_version=0.92.2+1.20.1 -Pmtr_jar=libs/MTR-fabric-4.0.5+1.20.1.jar
   ```
3. Output is in `build/libs/`.

### Forge (1.20.1 / 1.20.4)
1. Place `MTR-forge-4.0.5+1.20.1.jar` in `libs/`.
2. Run inside `forge/`:
   ```bash
   cd forge
   gradle build
   ```
3. Output is in `forge/build/libs/`.

## FAQ

- **0 lines shown**: wait a few seconds after joining a server for MTR route sync, verify MTR is 4.0.5, and click **Refresh**.
- **Blank areas on map**: Xaero only stores explored/generated chunks; newly explored areas appear live automatically.
- **Brief MTR dashboard flash**: normal while requesting full route data (~1 s).

Full changelog: [CHANGELOG.md](CHANGELOG.md)

## License

**GNU General Public License v3.0 (GPL-3.0)** — see [LICENSE](LICENSE).

> The `region.xaero` parser derives from the GPL-3.0 [XaerosMapFormat](https://github.com/DanDucky/XaerosMapFormat) project, hence GPL-3.0.
> See [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) for third-party notices.
