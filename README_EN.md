<div align="center">

<h1><img src="docs/showcase/mark.png" width="40" align="absmiddle" alt="" /> PaperFly Workbench · NF Edition</h1>

An enhanced fork of [PaperFly Stage](https://github.com/businiaoyo/paperfly-stage) based on v2.1.0.
All original modes and entries are kept; the NF edition adds frame-rate limiting, power saving, screen-off keep-alive, app cloning, display controls and compatibility fixes.

<p>
  <img src="https://img.shields.io/badge/Android-10%2B-3ddc84?style=flat-square&logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/package-cn.paperfly.workbench.nf-2563eb?style=flat-square" alt="Independent package" />
  <img src="https://img.shields.io/badge/version-2.1.0--nf81-1b2029?style=flat-square" alt="2.1.0-nf81" />
  <a href="https://github.com/Nuan-Feng0/paperfly-stage-nf/releases/latest"><img src="https://img.shields.io/github/v/release/Nuan-Feng0/paperfly-stage-nf?style=flat-square&label=latest&color=1b2029" alt="Latest release" /></a>
</p>

[Downloads](https://github.com/Nuan-Feng0/paperfly-stage-nf/releases/latest) · [Install & Activation](#install--activation) · [简体中文](README.md)

</div>

## What is this

This is the **NF edition** of PaperFly Workbench. It uses its own package name `cn.paperfly.workbench.nf`, so it can coexist with the official app without touching its data. All original modes, floating capsules, cross-window drag, external display support and official entries are preserved. NF additions live under the original "Memory & Power" and "Help & Settings" panels and are prefixed with `N:`.

- **Base**: official v2.1.0 (`2.1.0-nf81` is the 81st NF build)
- **System-level tweaks**: frame limit, power saving, resolution/orientation, keep-alive and cloning require Root (`su`)
- **Permissions**: forced orientation and accessibility orientation optimization require the accessibility service; the outside overlay requires overlay permission

## Differences from the official edition

> All original modes, floating capsules, cross-window drag, external display support and official entries are kept. The following items are added or enhanced in NF based on official v2.1.0.

| Area | NF differences |
| --- | --- |
| Package | Independent package `cn.paperfly.workbench.nf`; installs alongside the official app without touching its data |
| 3 instances / cloning & clone spaces | Install one app into multiple clone spaces; the first space is the "主分身空间"; space details, clear / delete space, per-clone uninstall; adding more spaces after the primary one requires LSPosed / Xposed with the NF extension Hook active |
| Virtual-display resolution & DPI | Global defaults plus per-app overrides; 12 presets: 2K / 1.5K / 1080P / 720P / 480P / 360P / 240P / 144P / 90P / 72P / 54P / 1P, plus custom width / height / DPI |
| Virtual-display experience | Auto direction (landscape apps / landscape workbench automatically use a landscape spec), manual landscape ratio, fitCenter aspect-fit without stretching, 1P shown as a normal preset, live virtual-display ID and one-tap copy of `scrcpy.exe --display-id=N` |
| Unified virtual-display appearance | "Per-app virtual display & display settings" manages app name / icon, virtual-display border, top-left text and local resolution; "Reset default settings" resets all of them at once |
| Frame limit & screen strategy | Global / foreground dual frame caps, smart limiting, physical + virtual display pacing, host refresh-rate coupling, screen strategies A / B / C / D |
| Power saving & keep-alive | Off / Light / Balanced / Extreme power saving; persistent and outside power overlays with height control; five auto-keep boot daemons |
| Compatibility | Escrcpy UHID keyboard fix, persistent 3-button navigation, forced-orientation accessibility optimization, module status card under N: NF Settings, Root activation on Android 11+ primary user |

## Screenshots (ordered by feature)

> The first screenshot is the **3-instance** showcase (the last uploaded image moved to the top); the rest follow: clone & per-app display entry → global virtual-display entry → memory & power entry → power saving / overlay / auto-keep → module status.

### 1. Three instances (multi-instance & clone spaces)

<img src="docs/showcase/nf/01-three-instances.png" width="560" alt="PaperFly Workbench NF 3-instance showcase">

### 2. App long-press menu: clone spaces and per-app display entry

Long-press an app to open **Add to clone space**, **Manage clone spaces**, and **Per-app virtual display & display settings**.

<img src="docs/showcase/nf/02-clone-menu-and-per-app-display.png" width="300" alt="App long-press menu with clone space and per-app display settings">

### 3. N: Screen Strategy: global virtual-display entry

Inside "Memory & Power → N: Screen Strategy", both "Resolution & screen orientation" and "Global virtual-display defaults" are collapsed-by-default drawers. Expand the latter to set the default virtual-display spec for all apps.

<img src="docs/showcase/nf/03-screen-strategy-global-vd.png" width="300" alt="N: Screen Strategy with global virtual-display drawer">

### 4. Memory & Power: NF entry hub

Lists N: Screen Strategy, N: Power Saving, N: Power Overlay Settings and N: Auto Keep.

<img src="docs/showcase/nf/04-memory-and-power.png" width="300" alt="Memory & Power panel with NF entries">

### 5. Power saving mode

Off / Light / Balanced / Extreme, limiting CPU / GPU / memory bus and pausing Scene dynamic scaling.

<img src="docs/showcase/nf/05-power-save.png" width="300" alt="N: Power Saving panel">

### 6. Power overlay settings

Persistent overlay, outside-app overlay and overlay height control.

<img src="docs/showcase/nf/06-power-overlay-settings.png" width="300" alt="N: Power Overlay Settings panel">

### 7. Auto keep

Boot keep-alive for floating hub, screen orientation, screen-off mode, frame limit and power saving (system resolution is current-boot only).

<img src="docs/showcase/nf/07-auto-keep.png" width="300" alt="N: Auto Keep panel">

### 8. N: NF Settings and module status

Shows LSPosed / Xposed and the NF extension Hook status, plus Escrcpy keyboard fix, persistent 3-button navigation and accessibility orientation optimization.

<img src="docs/showcase/nf/08-nf-settings-module.png" width="300" alt="N: NF Settings with module status card">

## Where to find virtual-display resolution settings

There are two entries, both added by NF:

1. **Global defaults**: "Memory & Power → **N: Screen Strategy**" → expand the collapsed **Global virtual-display defaults** drawer (screenshot 3). Set the default preset (2K / 1.5K / 1080P / 720P / 480P / 360P / 240P / 144P / 90P / 72P / 54P / 1P), custom width / height / DPI, and auto aspect / auto direction / landscape ratio; tap Apply, or "Auto (reset default)".
2. **Per-app override**: long-press an app in the app list → **Per-app virtual display & display settings** (screenshot 2) → expand the **Virtual display resolution** drawer to override that app only, or tap "Auto (follow global)" to clear the override. The merged sidebar radial **Display settings** button opens the same panel.
3. **Other controls in the same panel**: the top shows the live virtual-display ID (`#N`) and a read-only, tap-to-copy full command `scrcpy.exe --display-id=N`; the second drawer edits the virtual-display border and top-left text; **Reset default settings** at the bottom resets name, icon, border, text and per-app virtual-display resolution at once.
4. **Effective rule**: per-app fixed > global fixed > auto (original adaptive). Auto direction is on by default: it follows the app's runtime / manifest orientation first, otherwise the workbench orientation, so landscape apps such as Survivalcraft automatically use a landscape spec (for example 144P becomes `256×144 @59dpi`).

## NF Features

### Frame-rate limit & screen strategy

Open "Memory & Power → N: Screen Strategy" for frame-rate caps and screen-off strategies:

- **Dual frame caps**: global cap and foreground cap inputs; the foreground value wins, leave it empty to follow global; 1–1200 FPS validation
- **Smart limiting**: 15 s grace on cold start and 5 s grace when returning to the foreground before the cap takes effect
- **Physical + virtual display**: SurfaceFlinger frame-rate overrides plus an adaptive closed-loop pacing fallback for both physical and virtual displays
- **Hot config reload**: change frame caps without restarting the daemon; daemon liveness is checked automatically
- **Host refresh-rate coupling**: lowers the host window's max refresh rate when a limit is enabled so the screen is not driven to its highest refresh rate
- **Screen strategies A / B / C / D**: A black-screen fake screen-off (with nav bar hidden), B panel-only off, C system screen-off while keeping the CPU awake, D system default; original settings are restored on exit or failure

### Power saving

- **Four levels**: Off / Light / Balanced / Extreme
- Caps CPU, GPU and memory-bus frequencies and pauses Scene dynamic frequency scaling
- Saves a snapshot of the original values and restores them when turned off or rolled back; the keep-alive daemon rechecks periodically

### Auto-keep (boot daemon)

Available from "Help & Settings" or the Memory & Power panel. After boot, a low-frequency daemon restores states overwritten by the system or other apps. Five independent toggles:

- Keep floating hub
- Auto-keep screen orientation (resolution applies to the current boot only by default and can be made permanent separately after retaining)
- Keep screen-off/hang mode
- Keep frame-rate limit
- Keep power-saving mode

### Resolution, orientation & display

- **Resolution manager**: collapsed-by-default drawer showing the current resolution/DPI summary; expand for presets, custom width/height/DPI, reset/apply and orientation controls. Opening the panel never runs an automatic 144×144 probe; "Probe minimum" is manual and guarded; "Reset default" only asks for a normal confirmation and immediately restores the device default without entering the 30-second confirm/keep flow; after a resolution change both the overlay and Activity panels are rebuilt at the new configuration
- **Current boot by default, optional permanent mode**: system resolution / DPI changes are not persisted across reboot by default. Only after applying and tapping "Keep" does the resolution drawer show "Make permanent"; after a second confirmation, each boot starts by restoring the safe default through the early-boot script, then the app reapplies the retained spec and verifies it by read-back. Any failure restores the default and disables permanent mode. Within the first 10 seconds after boot in permanent mode, one Volume Down press cancels permanent mode and restores the default
- **30-second confirm & 10-minute guard window**: without confirmation the resolution is restored after 30 seconds; after confirming, one Volume Up / Volume Down / Power press or screen-off within 10 minutes restores the default and clears the session (not applied automatically in permanent mode)
- **Independent root guard**: a root guard must be running before any `wm` change; app kill / crash, probe failure or guard-start failure restores and verifies the default. A single Volume Down press triggers recovery during the guard window
- **Global virtual-display defaults**: inside "Memory & Power → N: Screen Strategy", a collapsed-by-default drawer provides global virtual-display specs: recommended 16:9, auto / landscape aspect toggles and custom width/height/DPI like the physical screen panel; presets are 2K / 1.5K / 1080P / 720P / 480P / 360P / 240P / 144P / 90P / 72P / 54P / 1P. 1P is the verified minimum virtual display (1×1 @1dpi) and is shown like any other preset (a single rendered pixel scaled up to the card, essentially a solid color block and unsuitable for interaction). "Auto (reset default)" restores the original adaptive sizing; legacy `0P` preferences migrate to 1P automatically. Orientation adds "Auto direction": it follows the app's runtime / manifest orientation first, falls back to the workbench orientation, automatically switches landscape apps (such as Survivalcraft) or landscape workbenches to a landscape spec (144P becomes 256×144 in landscape), and remembers the learned orientation per app; unchecking auto re-enables the manual "Landscape aspect" toggle
- **Per-app virtual display & display settings**: the app secondary-menu entry and the merged sidebar radial "Display settings" button open the same local panel. At the top it shows the app's current virtual-display ID (`#N (running)`, or `Not open · —`) and a read-only, tap-to-copy full scrcpy command `scrcpy.exe --display-id=N` (the display ID is assigned at runtime and changes after the app reopens or the display is recreated). It overrides virtual-display resolution for this app only and unifies virtual-display border and top-left text settings (border color / width, text content / color / size). Both drawers ("Virtual display resolution" and "Virtual display border & text") are collapsed by default; "Reset default settings" at the bottom resets name, icon, border, text and per-app resolution at once. Everything is stored per app + user space, and unset fields follow global values. The local resolution drawer also provides "Auto direction" (on by default; landscape apps automatically use a landscape spec) and a manual "Landscape aspect" toggle
- **Forced orientation**: System default / Force landscape / Force portrait, with "forced orientation accessibility optimization" for apps that lock their own orientation
- **Aspect-fit without stretching**: cards using a virtual-display override are centered with fitCenter scaling, leaving black bars instead of stretching X/Y independently; auto orientation, side rail, split, preview and desktop modes share the same uniform pose, and touch coordinates stay correct with the scaled view

### App cloning (2+ instances) & clone spaces

- **Add to multiple clone spaces**: long-press a main-space app → "Add to clone space" to install the same app into multiple clone spaces; "Manage clone spaces" creates / views / clears / deletes spaces
- **Primary clone space**: the first clone space defaults to "主分身空间" and is always listed first; creating another clone space requires LSPosed / Xposed plus the NF Workbench extension Hook to be active in "Help & Settings → N: NF Settings"; otherwise creation is blocked with the message "必须连接模块"
- **Space details**: lists third-party apps and counts for the space; tapping an app uninstalls that clone (3-second countdown confirmation), while clearing all clone apps or deleting the whole space requires a second confirmation
- **Per-clone uninstall**: clone app menus offer "Uninstall this clone", removing only that app's data in the current space without touching the main user
- **Custom icon & name**: edit the app name and icon (draw / import / pick colors) directly from the app menu header, stored per user space
- Changes refresh app lists, sidebar, Dock and stage cards immediately and never touch the main user or the official app's data

### Screen-off keep-alive & power monitoring

- **Screen-off hang strategies**: works with strategies A / B / C / D to control display output and CPU wake
- **Persistent power overlay**: a draggable corner bubble showing real-time power and battery temperature, with configurable height/size; long-press to clean background memory
- **Outside overlay**: with overlay permission, the power bubble stays visible outside the workbench and opens a floating menu
- **Memory & Power panel**: real-time power, battery temperature, current/voltage and per-process PSS memory

### System compatibility

- **Escrcpy keyboard fix**: writes `scrcpy.idc` so the UHID keyboard is recognized as a hardware keyboard; reconnect Escrcpy to apply
- **Persistent 3-button navigation bar**: keeps the three navigation keys visible; disabling restores the system default
- **Accessibility orientation optimization**: forces orientation through an accessibility anchor for apps that lock orientation
- **Module connection card**: "Help & Settings → N: NF Settings" shows LSPosed / Xposed and NF Workbench extension Hook status, version and available capabilities; connected shows "已连接 · Hook 已生效", disconnected shows "未连接 · Hook 未生效"; tap to re-detect
- **Root activation on Android 11+**: root activation now works on Android 11 and above under the primary user
- **Tested devices**: Redmi K90 Max, Redmi K60 (LineageOS 24.0), Xiaomi 8UD (LineageOS 22.2) and MuMu emulator

## Install & Activation

> [!WARNING]
> The package name is `cn.paperfly.workbench.nf`. It coexists with the official app and does not overwrite official data. Install the NF APK; do not mix it with an official update.

1. **Download & install**: get `纸飞工作台-NF版-*.apk` from [GitHub Releases](https://github.com/Nuan-Feng0/paperfly-stage-nf/releases/latest) (current `2.1.0-nf81`, versionCode `2081`).
2. **Activate the service**: follow the on-screen wireless-debugging pairing; Android 10 can use USB or Shizuku. Root activation supports Android 11+ under the primary user.
3. **Start using**: after activation, add apps as in the original app; NF entries are under "Memory & Power" and "Help & Settings → N: NF Settings".

<details>
<summary>FAQ</summary>

- **Will it conflict with the official app?** No. Package name and storage are separate; the official app and its data remain untouched.
- **Some toggles do nothing?** Frame limit, power saving, resolution, auto-keep, clone management and the Escrcpy fix require Root; accessibility orientation optimization requires the accessibility service; the outside overlay requires overlay permission; creating another clone space after the primary one requires the LSPosed / Xposed NF Workbench extension Hook.
- **Virtual-display resolution not applying?** Per-app local settings override global defaults; unset apps follow "Global virtual-display defaults". The 1P preset is a 1×1 @1dpi minimal virtual display shown like any other preset (one pixel scaled up, essentially a solid color block); use "Auto (reset default)" in either panel to restore.
- **Broke the resolution?** It auto-restores after 30 seconds without confirmation; after confirming, one Volume Up / Volume Down / Power press or screen-off within 10 minutes also restores the default, as do app kill or device reboot. In permanent mode, one Volume Down press within the first 10 seconds after boot cancels permanent mode and restores the default.

</details>

## Build from source

Prepare JDK 17 and Android SDK Platform 34, set `ANDROID_HOME`, then run from the repository root:

```sh
python3 scripts/check-architecture.py
./gradlew :app:testDebugUnitTest :wireless-adb:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. See [architecture](docs/architecture.md), [developer conventions](AGENTS.md) and the [workspace guide](docs/workspace-guide.md).

## License & Credits

- Modified from [businiaoyo/paperfly-stage](https://github.com/businiaoyo/paperfly-stage), following the original [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE).
- Original features and UI copyright belong to the original author; NF additions are implemented by this fork. Contact for takedown if needed.
- Third-party components under `third_party/` and `app/src/main/assets/` keep their original licenses.