---
AIGC:
    Label: "1"
    ContentProducer: 001191440300708461136T1XGW3
    ProduceID: 82be59fe8c0c454d99e3059d89db290a_3dd6afeefa8a11f191f5525400f8a581
    ReservedCode1: ot3up/MoQZYH84koD0dXHoej+Qb1SwlMEkJZq2iwn/mDT+BlBkRUmRxi62Poo9d55CsgfwYsVOv45nW2Q1F2uYULOxQ0SxonjcVzYfJ8aPKAawyUaCVb0wVxwRvhjvHzknZLuoRvlWbYf9k8/SDsF3WoqW6vkja4fU+9TTUgXvm+gw4dAdASxIugRis=
    ContentPropagator: 001191440300708461136T1XGW3
    PropagateID: 82be59fe8c0c454d99e3059d89db290a_3dd6afeefa8a11f191f5525400f8a581
    ReservedCode2: ot3up/MoQZYH84koD0dXHoej+Qb1SwlMEkJZq2iwn/mDT+BlBkRUmRxi62Poo9d55CsgfwYsVOv45nW2Q1F2uYULOxQ0SxonjcVzYfJ8aPKAawyUaCVb0wVxwRvhjvHzknZLuoRvlWbYf9k8/SDsF3WoqW6vkja4fU+9TTUgXvm+gw4dAdASxIugRis=
---



# P7Show 技术交接文档（v2.3.0beta9）

> 面向对象：接手 P7Show 车机端 App 与仪表侧取数链路的开发者。
> 版本基线：versionCode 367 / versionName `2.3.0beta9`。
> 工程根：`C:\Users\Hades\AppData\Roaming\Tencent\Marvis\User\0C609D861477C9AD4ED44A3BA67E377A\workspace\conv_0460bf1bcd4046f28e023fe27be64292\output\P7Show_dev`
> 本文所有结论均取自该工程当前源码（Java / Shell / index.html / gradle 配置），不含推测。

---

## 0. 三分钟上手

| 项 | 值 |
|---|---|
| 应用包名 | `com.xpeng.p7show` |
| 入口 Activity | `com.show.p7.MainActivity`（`launchMode=singleTask`，全屏，虚拟屏 primary/secondary/immersion） |
| 前端载体 | `app/src/main/assets/index.html`（单文件，约 1.15 MB，内含全部 UI/CSS/JS） |
| 原生与前端通道 | `WebView.addJavascriptInterface`，共 13 个桥对象 |
| 编译 | AGP `com.android.application`，compileSdk 36 / minSdk 26 / targetSdk 36，Java 17 |
| 依赖 | `dependencies {}` 为空，全部能力靠平台 API + 自研协议（FTP / 30510 / HTTP），无第三方库 |
| 构建命令 | `gradlew.bat assembleDebug --offline --console=plain` |
| 出包命名 | `P7Show_v<versionName>.apk` |
| 仪表侧控制脚本 | `/data/p7assist/p7setup.sh`（随 App 投送，源文件 `assets/link/p7setup.sh`） |
| 仪表侧 SR 目录 | `/data/sr/`（刻意不放 `/data/p7assist/`，避免被仪表助手 `rm -rf` 连带删除） |

---

## 1. 工程概览

### 1.1 顶层目录结构

```
P7Show_dev/
├─ app/                        Android 应用模块（唯一参与构建的模块）
│  ├─ build.gradle             应用配置与版本号（唯一版本来源）
│  └─ src/main/
│     ├─ AndroidManifest.xml   权限、Activity、服务、开机广播
│     ├─ java/                 40 个 .java 文件，两个包
│     ├─ assets/               前端与仪表侧脚本（见 1.2、第 3 节）
│     └─ res/                  layout / mipmap / drawable / values / xml
├─ gradle/wrapper/             gradle-wrapper.jar + gradle-wrapper.properties
├─ gradlew / gradlew.bat       wrapper 启动脚本
├─ settings.gradle             模块声明
├─ build.gradle                根构建脚本（97 字节，仅插件声明）
├─ gradle.properties           JVM/AGP 参数
├─ local.properties            SDK 路径（本机配置，不入库）
├─ README.md / LICENSE
├─ docs/                       历史设计与方案文档
├─ backup/                     历次版本 Java / index.html 备份（不参与构建）
├─ sr/ sr_p2/ dist/ build-sr/ output/ temp/   历史中间产物与旧版产物（不参与构建）
└─ P7Show_v2.2.25-beta5x/beta70.apk            历史 APK（不参与构建）
```

> 除 `app/`、`gradle/`、根构建脚本外，其余目录均为历史留档，删改不影响构建，但**不要在交接初期清理**——`backup/` 是追溯历史实现的唯一依据。

### 1.2 模块与包结构

只有一个模块 `:app`，Java 侧分为两个包：

| 包 | 职责 | 代表类 |
|---|---|---|
| `com.show.p7` | 全部业务实现（前端桥、SR/地图/导航链路、部署器、采集服务） | `MainActivity`、`SrChejiBridge`、`SrChejiDeployer`、`SrDeployer115`、`LinkToggleBridge`、`LinkCmd`、`MeterRpc`、`FtpChannel`、`MinimapBridge`、`Mm7`、`MiniMapRxService`、`NavSource`、`AdbClient` |
| `com.xpeng.p7show` | 车机平台侧对接（车辆信号、探针、定位、歌词等） | `CarBridge`、`CarProbeClient`、`CarProbeDeployer`、`LocSource`、`LccSource`、`MediaSessionLyric`、`AdbClient` |

`app/src/main/assets/` 内容分两类，性质完全不同，别混：

| 目录 | 用途 |
|---|---|
| `index.html` + `three.min.js` / `GLTFLoader.js` / `RGBELoader.js` / `EffectComposer.js` 等 | 前端页面与 3D 渲染依赖（Three.js 全家桶 + 自定义 shader） |
| `p7biglight.glb`（约 56 MB） | 车模/大灯模型 |
| `sr/`（8 个 `.glb`） | SR 场景目标物模型（行人、轿车、公交、卡车、自行车、摩托、三轮、锥桶） |
| `sr_probe/` | **仪表侧 SR 取数 12 件**（第 3 节） |
| `sr_probe.bak-sr-replace-20261216/` | 12 件替换前的旧版备份（10 件，含已停用的 `srbootinstall.sh`） |
| `sr_fwd/` | 旧版 `srfwd`（2,818,200 字节）残留，现役二进制在 `sr_probe/srfwd` |
| `link/` | `p7setup.sh`（78,436 字节）+ 备份 |
| `mm/` | `mgrab.sh`（地图现役取帧）、`mmlink.sh`（旧链路） |
| `nav/` | `p7car.sh`、`p7nav.sh` |
| `carprobe/` | `carprobe.jar` + `p7carprobe.sh` |
| `background/` | HDR 环境贴图 |

### 1.3 入口 MainActivity 与 WebView

关键事实（均在 `app/src/main/java/com/show/p7/MainActivity.java`）：

| 位置 | 内容 |
|---|---|
| L716–L731 | WebView 初始化：`setJavaScriptEnabled(true)`、`setAllowFileAccess(true)`、`setAllowFileAccessFromFileURLs(true)` |
| L745–L817 | 13 处 `addJavascriptInterface(...)`，全部桥注册集中在这一段 |
| L870 | `setBackgroundColor(0x00000000)` 透明背景（配合车机全屏沉浸） |
| L882 | `loadUrl("file:///android_asset/index.html")` — 页面从 assets 本地加载，不走网络 |
| L2329 | 特定场景 `loadUrl("about:blank")` 释放页面 |

`res/layout/activity_main.xml` 只有一个 `FrameLayout` 容器 + 一个铺满的 `WebView`（id `webview`），注释明确写着"方案A：已回退 Three.js 渲染，WebView 直接承载（移除 Filament SurfaceView 层）"。

Manifest 声明的组件与权限（`app/src/main/AndroidManifest.xml`）：

- 权限：`INTERNET`、`RECORD_AUDIO`、`ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION`、`ACCESS_BACKGROUND_LOCATION`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`RECEIVE_BOOT_COMPLETED`、`ACCESS_NETWORK_STATE`、`WAKE_LOCK`
- `<queries>` 显式声明 `com.xiaopeng.montecarlo`（导航进程，用于查询与日志采集）
- 服务：`P7NotificationListener`（通知监听）、`SrReceiverService`（前台 dataSync，SR 接收）、`MiniMapRxService`（前台 dataSync，小地图拉流）
- 广播：`SrBootReceiver` 监听 `BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `LOCKED_BOOT_COMPLETED`
- `Application`：`com.show.p7.P7App`；`usesCleartextTraffic="true"` + 自定义 `network_security_config`（车机内网明文 HTTP/FTP 必需）

### 1.4 原生桥清单（13 个）

JS 名称即前端调用名（`window.<名称>.<方法>()`）。出现次数为 `assets/index.html` 中的引用次数，可作为"该桥在前端的使用密度"参考。

| JS 名称 | 原生类 | 职责 | 前端引用次数 |
|---|---|---|---|
| `AndroidAudioBridge` | `MainActivity.AndroidAudioBridge` | 音频/音量交互 | 7 |
| `AndroidAdbBridge` | `MainActivity.AndroidAdbBridge` | 本地 ADB 通道（`AdbClient`，102 KB，含轮询与鉴权） | 13 |
| `AndroidLccBridge` | `MainActivity.AndroidLccBridge` | 车道居中（LCC）状态读取（`LccSource`） | 1 |
| `AndroidLocBridge` | `MainActivity.AndroidLocBridge` | 定位数据（`LocSource`） | 1 |
| `AndroidMediaBridge` | `MainActivity.AndroidMediaBridge` | 媒体信息与歌词（`MediaSessionLyric`） | 23 |
| `AndroidFloatBridge` | `MainActivity.AndroidFloatBridge` | 悬浮窗（`P7FloatWindow`） | 4 |
| `AndroidSrBridge` | `SrBridge` | 旧 SR 桥（读 SR 帧、状态、自检） | 9 |
| `AndroidSrBinBridge` | `SrBinBridge` | SR 二进制/资源管理 | 3 |
| `AndroidSrChejiBridge` | `SrChejiBridge` | **SR 部署与配置主桥**（车机方案移植版，16 个 `@JavascriptInterface` 方法） | 16 |
| `AndroidMinimapBridge` | `MinimapBridge` | 小地图（仪表 ECluster 抓帧）交互 | 12 |
| `AndroidLinkToggle` | `LinkToggleBridge` | **单链路开/关/清场闸门**（`open/close/purge/query`） | 12 |
| `AndroidSrRescueBridge` | `SrRescueBridge` | 仪表黑屏 FTP 急救（v2.2.7 热修专用通道） | 2 |
| `AndroidNavBridge` | `MainActivity.AndroidNavBridge` | 导航卡片数据（`NavSource`） | 2 |

### 1.5 `AndroidFilament` 已回退，但前端仍保留调用点（重要）

- `assets/index.html` 中 `AndroidFilament` 出现 **43 次**，用法形如 `var NATIVE = (typeof AndroidFilament !== 'undefined' && AndroidFilament.hasNativeLayer())`、`AndroidFilament.rotateBy(...)`、`AndroidFilament.zoomBy(...)`。
- 但 `app/src/main` 下的 Java / Kotlin / XML **没有任何 `AndroidFilament` 桥注册**，`build.gradle` 的 `dependencies {}` 也为空（无 Filament 依赖）。

结论：Filament 原生渲染层已整体回退为 Three.js（`activity_main.xml` 注释与 `androidResources.noCompress` 中遗留的 `glb/ktx` 配置是那次改造的痕迹）。前端全部 Filament 调用都套在 `typeof` 判空里，因此在当前包内是**死分支**，不会崩，但**不要误以为存在这个桥**。若后续要恢复原生渲染，需要重新实现桥 + 注册 + 依赖，工作量按新建处理。

---

## 2. 版本与出包

### 2.1 版本号位置

唯一版本来源：`app/build.gradle` 的 `defaultConfig`（当前第 68–69 行）：

```gradle
versionCode 367
versionName "2.3.0beta9"
```

`build.gradle` 上方有大量 `// vX.Y.Z-betaNN：...` 形式的迭代注释（同一行内记录了每次改动要点）。**这些注释是版本演进史，不要删除、不要压缩**——排障时靠它们追溯"哪次改动引入了这个问题"。

### 2.2 固定命名规格

出包产物统一复制并重命名为：

```
P7Show_v<versionName>.apk      例：P7Show_v2.3.0beta9.apk
```

工程根的 `P7Show_v2.2.25-beta5x.apk`、`beta70` 等为历史包，命名口径略有差异（用了连字符），新包一律按上面的下划线口径。

### 2.3 出包流程

```powershell
cd <工程根>
.\gradlew.bat assembleDebug --offline --console=plain
```

- 环境依赖：JDK（本机 `E:\Tools\jdk-19\bin\java.exe`，工程按 Java 17 编译）、Android SDK（路径见 `local.properties`）、Node（仅当前端脚本校验需要，本机 v22.12.0）。
- `--offline`：本工程无远端依赖，必须离线构建；加不加 `--offline` 都要保证不联网下载。
- 产物默认位置：`app/build/outputs/apk/debug/app-debug.apk`。

### 2.4 核验闭环（缺一步都可能发出错包）

按顺序逐项核对：

1. `app/build/outputs/apk/debug/output-metadata.json` 中 `versionCode` / `versionName` 与 `build.gradle` 一致（防"改了版本号但用了旧 APK"）。
2. 解包比对 `assets/index.html` 的 MD5 与磁盘 `app/src/main/assets/index.html` 一致（防"前端改动没进包"）。
3. APK 内 `assets/sr_probe/` 恰为 **12 件**，且**不含** `srbootinstall.sh`（防把已停用的自启安装器打进包）。
4. APK 内 `assets/sr_probe/srfwd` 为 **2,883,736 字节**那一版（与 `SrChejiDeployer.SRFWD_SIZE` 一致，见 3.5）。
5. 前端改动若涉及文案/脚本：对 `index.html` 内联脚本做 `node --check` 语法校验（本工程把 JS 拆成 3 个内联 `<script>` 块，逐块校验）。

本版本（v2.3.0beta9）实测结果供参照：APK 79,215,072 字节，MD5 `425AC5CF3EE040571D47FA7231AC0305`；`index.html` 1,147,545 字节、"车友"文案残留 0；APK 内 12 件齐备、`srfwd` 2,883,736 字节。

### 2.5 已知构建故障与处置

| 现象 | 原因 | 处置 |
|---|---|---|
| `createDebugCompatibleScreenManifests` 报 `java.io.IOException: Failed to delete ...\app\build\intermediates\compatible_screen_manifest\...\output-metadata.json` | 历史中间产物的路径长度超 Windows 限制，删除失败 | 手工清掉 `app\build\intermediates\compatible_screen_manifest` 整个目录后重构建；清理用文件管理器/`delete` 类工具，**不要**在 shell 里用 `rd /s`、`rmdir /s` 之类批量删目录命令（会被安全策略拦截，也容易误删） |
| 构建"成功"但包内是旧前端 | 忘了 `index.html` 落在 `app/src/main/assets/` 而改的是根目录 `assets/index.html` | 按 2.4 第 2 步做 MD5 比对；**根目录 `assets/` 是历史副本，改它不生效** |

---

## 3. SR 链路（仪表侧取数）

### 3.1 12 件清单与职责

现役目录：`app/src/main/assets/sr_probe/`，投送到仪表 `/data/sr/`。

| 文件 | 字节 | 职责 |
|---|---|---|
| `srboot.sh` | 6,696 | 取数引导：按模式幂等拉起取数进程（fwd / mon / stream）+ 看门狗；仪表侧唯一 SR 拉起入口 |
| `srbootuninstall.sh` | 3,129 | 卸开机自启（幂等）：按 `/data/sr/srboot.sh` 定位删自己那行，并清早期寄生在 `/data/p7assist/probe/` 的残留行 |
| `srframe.sh` | 2,711 | 取一帧 SR 精简数据到 stdout（24 行 key=value） |
| `srfwd` | 2,883,736 | Go 编写、32-bit ARM 常驻取数转发二进制（最快档，20 fps 量级） |
| `srfwd.sh` | 2,905 | `srfwd` 的启动包装（对端参数、日志、pid 文件） |
| `srkill.sh` | 1,745 | 只停仪表取数进程、**不删文件**（替代早期约 350 字符内联 `for /proc` 循环） |
| `srmon.awk` | 5,191 | 事件驱动版 SR 帧生成器（常驻，不每帧 fork gdbus，内部维护 317 属性初值） |
| `srmon.sh` | 2,875 | mon 档入口（`gdbus monitor` + `srmon.awk`，纯脚本，8~10 fps） |
| `srparse.awk` | 3,575 | 把 `gdbus call ... GetAll` 单行 dict 解析成 24 行帧（T/G/S/SP/V7..V11/LS/LL/LP/LO/C1..C5/S1..S6） |
| `srstop.sh` | 3,255 | 一键停止 + 清理仪表端（供 30510 短命令调用） |
| `srstream.sh` | 1,849 | TCP 连接循环：仪表作为客户端主动连车机（`srstream.sh [PEER_IP] [PORT] [PER_CONN] [MAX_CONN]`，默认 `172.20.1.45 7000 0 0`） |
| `srwatch.sh` | 4,210 | 30 s 周期看门狗：取数进程消失则重拉（pid 文件 + `kill -0` 判活） |

**`srbootinstall.sh` 已从现役目录剔除**（只在 `sr_probe.bak-sr-replace-20261216/` 备份里还有一份）。任何"补回自启安装器"的想法都直接违反 R4 决策，见 3.7。

### 3.2 `srboot.sh` 的三档选择逻辑（fwd / mon / stream）

头部注释给出模式优先级（从快到慢）：

| 档 | 依赖 | 原理 | 帧率量级 |
|---|---|---|---|
| `fwd` | `srfwd` + `srfwd.sh` | Go 常驻 godbus，纯信号驱动 | 20 fps |
| `mon` | `srmon.sh` + `srmon.awk` | `gdbus monitor` 事件流 + awk 解析，纯脚本无二进制 | 8~10 fps |
| `stream` | `srstream.sh` + `srframe.sh` + `srparse.awk` | 每帧 `GetAll` 全量拉取 | 2.5 fps |

判定顺序（脚本 L38–L57 一带）：

1. 默认 `MODE=stream`；
2. 若 `$DIR/srmon.on` 与 `$DIR/srmon.sh` 同时存在 → `MODE=mon`；
3. 若 `$DIR/srfwd` 存在 → `MODE=fwd`（二进制优先，覆盖 mon）；
4. 最终把 `MODE` 写到 `$DIR/mode`；
5. 按模式映射进程：`fwd → srfwd`、`mon → srmon.sh`、其他 → `srstream.sh`。

幂等与回落：

- 启动前按 pid 文件（`srfwd_sh.pid` / `srfwd.pid`）与路径匹配查活，已在跑就不再起。
- `fwd` 档启动后等日志出现 `connected peer=`，**20 s 内未连上则自动回落 `stream` 档**（并清掉 `srfwd.*.pid`）。
- 改模式不需要手动杀进程：`srboot.sh` 发现当前跑的进程与目标模式不匹配会先 kill 再起。

对端地址不写死在脚本里：车机监听端口由部署时写入 `$DIR/port`；7000 被同类程序占用会退到 7001/7002。`SELF_DIR` 为空时脚本直接 `exit 0`（防止被从错误目录调用时乱起进程）。

### 3.3 FTP 投送链路

- 通道：仪表 FTP **2221**（`FtpChannel`，`DEFAULT_PASS` 为默认口令；用户名默认 `p7assist@xpeng`）。
- 连接策略：**PASV 优先，失败回退主动 PORT**（`FtpChannel.setPassive(boolean)`）。
- 超时：打开连接 8 s（`FTP_OPEN_TIMEOUT_MS`）、数据 20 s（`FTP_DATA_TIMEOUT_MS`）。
- 写入方式：先写 `.new` 临时名，成功后 `RNTO` 原子改名；随后远端 `SIZE` 校验 + `RETR` 回读 MD5 比对，**绝不执行半写文件**。
- 落点：脚本/二进制 → `/data/sr/`；地图那侧 `mgrab.sh` → `/data/local/tmp/mgrab.sh`。
- 反向清理：`restore` 流程按清单删 `/data/sr/` 下的 12 件 + 运行期文件（`port`、`srmon.on`、`srfwd.pid`、`srfwd_sh.pid`、`srwatch.pid`、`.dbus_env`、`.wtest`）+ 旧链路残留（`mmframe.sh`、`mmstream.sh`、`mmstream.pid`、`srboot.sh.mmbak`）。

### 3.4 部署器：`SrDeployer115` 与 `SrChejiDeployer`

| 类 | 关系 |
|---|---|
| `SrDeployer115`（22 KB） | SR 链路部署器 v1.10.115（车友 `SRViewer_v1.10.115` 的 `07_部署链路_SrDeployer.java` 移植版），按 P7Show 既有基础设施重写。**现役入口**，`deploy/restore/...` 委托给 `SrChejiDeployer` |
| `SrChejiDeployer`（76 KB） | 实际执行者：FTP 投送、30510 短命令、诊断、还原、端口探活 |

两个版本的核心差异（`SrDeployer115` 头注释明示）：

- 投送 **12 件全量**（含 `srkill.sh` / `srstop.sh` / `srfwd` 二进制），不再只投 `srfwd` 一件；
- FTP 走 **PASV 优先、失败回退主动 PORT**。

`SrChejiDeployer` 关键常量（排障先看这些）：

| 常量 | 值 | 说明 |
|---|---|---|
| `LOCAL_DIR` | `/data/sr` | 仪表侧 SR 目录 |
| `FTP_DIR` | `sr` | FTP 相对路径 |
| `ASSET_DIR` | `sr_probe`（来自 `SrDeployer115.ASSET_DIR`） | App 内资源目录 |
| `ASSET_DIR_LEGACY` | `sr_fwd` | 旧版资源目录 |
| `SRFWD_REL` / `SRFWDSH_REL` / `SRBOOT_REL` | `sr/srfwd` / `sr/srfwd.sh` / `sr/srboot.sh` | 关键文件相对路径 |
| `SRFWD_SIZE` | `2883736` | `srfwd` 期望字节数 |
| `SRFWD_SHA256` | `259aa4b1f0bbb73242ae7968a3644393989568171f6c17aa38a5a2b1fbe0b24d` | `srfwd` 期望摘要 |
| `FTP_OPEN_TIMEOUT_MS` / `FTP_DATA_TIMEOUT_MS` | `8000` / `20000` | FTP 超时 |
| `RPC_TIMEOUT_MS` | `25000` | 部署期 RPC 超时 |
| `PORT_PROBE_TIMEOUT_MS` / `PORT_SLOW_MS` | `3000` / `3000` | 端口三态判定（不通 / 慢 / 通） |
| `LOCK_LEASE_MS` | `300000`（5 min） | 部署互斥锁租约（`acquire/release/forceRelease/reap`） |
| `PREFS` | `sr_cheji_prefs` | 配置存储；键 `sr_cheji_enable`、`sr_cfg_mode`、`sr_cfg_host`、`sr_cfg_ftp_port`、`sr_cfg_ftp_user`、`sr_cfg_ftp_pass`、`sr_cfg_pasv`、`sr_cfg_recv_port`、`sr_cfg_srmon_on`、`sr_cfg_link_sr` |
| `P7BOOT` / `P7BOOT_BAK` | `p7assist/p7boot.sh` / `...p7boot.sh.srchejibak` | 只读/备份自启校验用，**不得写入自启** |
| `CHANNEL_FTP` / `CHANNEL_30510` | `FTP` / `30510` | 双通道标识（结果里区分投送通道） |

### 3.5 30510 管理通道约束

全部对仪表的管理命令收敛到 `LinkCmd`（唯一出口），硬约束写在类头注释里：

| 约束 | 实际取值 | 代码位置 |
|---|---|---|
| 单条命令长度 | **≤ 40 字节**（`MAX_SHORT_BYTES`），禁 `;` / `&&` 串联、禁 for/while、禁内嵌 sleep | `LinkCmd.MAX_SHORT_BYTES` |
| 串行 | 单例闸门（`GATE`），同一时刻只有一条 RPC 在飞 | `LinkCmd` |
| 命令间最小间隔 | 3,000 ms（`MIN_GAP_MS`） | `LinkCmd` |
| 单命令读超时 | 12,000 ms（`SO_TIMEOUT_MS`，beta3 从 8 s 放大，避免慢命令被判通道死亡后压满串行槽） | `LinkCmd` |
| 探活超时 | 5,000 ms（`PROBE_TIMEOUT_MS`，只跑 `echo` 哨兵） | `LinkCmd` |
| 连接/读超时 | 4,000 ms / 30,000 ms（`MeterRpc.CONNECT_TIMEOUT_MS` / `READ_TIMEOUT_MS`） | `MeterRpc` |
| 端口 | 30,510（`MeterRpc.PORT`） | `MeterRpc` |

补充：`MeterRpc.exec` **每次调用都新建 Socket 并在 finally 关闭**，严禁复用连接；`setSoTimeout` 固定；失败**不重试**（重发由状态机退避驱动）；30510 对 FIN 极敏感，读超时后必须重建连接。

> 关于历史上"240 字符"的说法：那是早期仪表通道的经验口径。现行实现已把上限收紧到 40 字节，并为此专门拆出 `srkill.sh` / `srstop.sh`（因为内联的 `for /proc` 循环约 350 字符会超限）。**写新命令时按 40 字节设计**，不要照 240 的口径放宽。

`LinkCmd` 现役短命令一览（均在 40 字节内）：

| 常量 | 命令 | 作用 |
|---|---|---|
| `CMD_START` | `sh /data/p7assist/p7setup.sh s` | 同时拉起 SR + 小地图 |
| `CMD_STOP` | `sh ... t` | 停两条链路 |
| `CMD_STATUS` | `sh ... u` | 单行 KV 状态（探活、自检、排障） |
| `CMD_START_SR` / `CMD_STOP_SR` | `sh ... s1` / `t1` | 仅 SR 起/停 |
| `CMD_START_MM` / `CMD_STOP_MM` | `sh ... s2` / `t2` | 仅小地图起/停 |
| `CMD_RESTORE_SR` / `CMD_RESTORE_MM` | `sh ... rs` / `rm` | 一键还原（停进程 + 删文件 + 撤自启） |
| `CMD_CUT_AUTOBOOT` | `sh ... ca` | 只撤自启，不动进程 |
| `CMD_DIAG` | `sh ... d` | 诊断 KV：`srpid/sralive/mmpid/mmalive/syn/miss/mmout/mmbootlog/lock` |
| `CMD_PORT` | `sh ... p` | 30510 自身连接态：`port/listen/est/syn/tw/rxq/verdict`（`rxq>0` 是堵死前兆，`verdict=dead` 表示无监听） |

### 3.6 仪表侧 `p7setup.sh` 动作表

源文件 `app/src/main/assets/link/p7setup.sh`（1,834 行），末尾（L1811–L1828）是唯一分发入口：

| 参数 | 别名 | 行为 |
|---|---|---|
| `s` | `start` | 同时拉起 SR + 小地图 |
| `t` | `stop` | 同时停下两条链路 |
| `s1` | `start-sr` | `do_start_one sr`（只拉 SR，不动地图） |
| `s2` | `start-mm` | `do_start_one mm`（只拉地图，不动 SR） |
| `t1` | `stop-sr` | `do_stop_one sr` |
| `t2` | `stop-mm` | `do_stop_one mm` |
| `u` | `status` | 单行 KV 状态（`sr` / `srpid` / `mm*` 等） |
| `rs` | `restore-sr` | 一键还原 SR |
| `rm` | `restore-mm` | 一键还原小地图 |
| `ca` | `cut-autoboot` | 只撤自启 |
| `d` | `diag` | 诊断 |
| `p` | `port` | 端口健康 |

SR 拉起在脚本内部是：`setsid sh /data/sr/srboot.sh`（`setsid` 由 busybox 提供；无则前台运行），日志落 `$LOGD/srboot.out`，并带"回检 + 复用已有进程 + 轮询判活 + 状态回填 + 可停止（`t1`）"的完整语义。`do_start_one/do_stop_one` 使用 `setsid sh -c "echo $\$ > $_pf; exec nice -n 10 sh $_sc $_arg"` 形式，确保能把 httpd 等子进程一并带走。

脚本内置的 SR 相关清单变量：`SR_REQ`（12 件名单）、`SRDIR`、`SR_LOG`、`SR_EXT`、`SR_ALL`、`SR_CNT`、`SR_GRP`、`SR_WIPE_CNT`、`LEGACY_SR`、`SR_BIN`、`sr_left_count`、`sr_miss_list`、`sr_left_detail`、`sr_state`、`sr_mode_now`、`sr_alive_pid`。取数模式判定优先读 `/data/sr/mode`（与真正在跑的进程同源），缺失时才按 `srboot.sh` 的规则推断。

### 3.7 自启边界（决策 R4，红线）

- **仪表侧不做任何 SR 开机自启**：不写 `/etc/rc.d/rc.local`、不改 `/data/p7assist/p7boot.sh`、不投送也不执行 `srbootinstall.sh`。
- 仪表侧唯一的拉起路径是 App 经 30510 执行 `sh /data/sr/srboot.sh &`。
- 安装位置刻意选 `/data/sr/`（不放 `/data/p7assist/`），避免被仪表助手 `rm -rf` 连带删除。
- **App 侧**的"开机拉起"由 `SrAutoStart`（`PREF` / `KEY_ENABLED` / `tryStart` / `enabled` / `setEnabled`）与 `SrBootReceiver` 实现：车机开机 → 拉起 `SrReceiverService`（`START_STICKY` 前台服务）→ 延迟后经 `LinkSession` 闸门下发一条 `CMD_STATUS` 只读探活（延迟是给仪表侧留开机窗口）。

---

## 4. 两条拉起路径的区别（最容易踩错的地方）

前端有两个入口都能"把 SR 拉起来"，但语义完全不同：

| 维度 | 路径 A：设置页「仪表 SR」按钮 | 路径 B：部署页「立即拉起取数」按钮 |
|---|---|---|
| 前端元素 | `meterSrBtn`（设置页开关） | `srStartNowBtn`（`SrChejiBridge` 配置卡） |
| 调用链 | `meterSrBtn` → `AndroidLinkToggle.open('sr')` → `LinkToggleBridge.open("sr")` → 30510 → `p7setup.sh s1` → `setsid sh /data/sr/srboot.sh` | `srStartNowBtn` → `AndroidSrChejiBridge.srStartNow()` → `MeterRpc.exec` → 直接下发 `sh /data/sr/srboot.sh >/dev/null 2>&1 &`（`mode` 非 `auto` 时前置 `SR_MODE=<mode> `） |
| 状态回填 | 有：轮询 `p7setup.sh u` 直到 `srpid` 有效，回填 `srLinkState` / `mmLinkState` | 无：只返回本次 exec 的结果 |
| 进程复用/幂等 | 有：`p7setup.sh` 内回检 + 复用已在跑的进程 + 判活轮询 | 无：脚本自己幂等，但 App 侧不校验 |
| 可停止 | 有：`AndroidLinkToggle.close('sr')` → `p7setup.sh t1` | 无：没有对应停止入口（要去路径 A 或一键还原停） |
| 适用场景 | 日常开关、状态显示、需要确认结果 | 部署后快速试拉、排障时绕过闸门直接起 |
| 风险 | 低 | 中：见下 |

**已知风险（务必知悉）**：路径 B 的 `SR_MODE` 是以环境变量形式临时覆盖的，而 `srboot.sh` 会把最终模式写回 `/data/sr/mode`；如果部署配置里保存的 `sr_cfg_mode` 与 `/data/sr/mode` 不一致，两条路径会让实际运行档位在 `fwd`/`mon`/`stream` 之间来回跳（表现为帧率忽高忽低、`srfwd` 被反复 kill 重启）。排障时先比对：`srCfgMode`（App 配置）↔ `/data/sr/mode`（仪表实际）↔ `srboot.sh` 选档条件（`srfwd` 是否存在、`srmon.on` 是否存在）。

`SrChejiBridge` 相关字段（前端 → JS 名称）：`srCfgHost`、`srCfgFtpPort`、`srCfgUser`、`srCfgPass`、`srCfgPasv`、`srCfgRecvPort`、`srCfgMode`、`srCfgSrmonOn`、`srCfgAutoStart`、`srCfgSaveBtn`、`srStartNowBtn`、`srLinkState`、`mmLinkState`、`srMeterProbe`、`srStatus`、`srCfgInit`、`srCfgLoad`、`srCfgSave`、`srStartNow`。

---

## 5. 地图链路

### 5.1 现役链路（mgrab）

`Mm7.java` 是 mgrab 取帧链路（v2.2.25-beta58）的唯一实现入口，分工如下：

- **部署通道**：点「地图部署」→ FTP 2221 上传 APK 内置 `mm/mgrab.sh` → 仪表 `/data/local/tmp/mgrab.sh`。先写 `.new` 再 `RNTO` 原子改名，配合远端 `SIZE` + `RETR` 回读 MD5 双重校验，绝不执行半写文件。
- **控制通道**：设置页「仪表地图运行」按钮 → 30510 `MeterRpc` 下发短命令拉起/停止。
- `mgrab.sh` 本体（`VER=mgrab-v1.1-b67`，`#!/system/bin/sh`，需 root）：在仪表 `ECluster` 进程堆内一次性定位 JPEG SOI，之后每周期只读固定窗口（不做全堆扫描）；源未变化时重复上一帧；`ECluster` 重启后靠 PID 查活 + 重新定位自愈。头部红线写明"仅手工启动，严禁写入任何开机自启/重启拉起链路"。

### 5.2 旧链路残留（mmhttp*）

- 车机侧 `MiniMapRxService`（beta19 起的主动 HTTP 拉流）：仪表 `mmhttp5.sh` 抓帧落 `/data/p7assist/log/www/cur.jpg` → 仪表 busybox httpd 监听 `0.0.0.0:9999` → 车机用 `HttpURLConnection` GET `http://172.20.1.40:9999/cur.jpg`。该类 `PORT = 18080`、`HTTP_PORT = 9998`、连接/读超时 500 / 1500 ms。
- `mmhttp10/11/12` 等为历史版本；beta53 起仪表侧改用 `mmhttp12.sh`（`IV=10 / WIN=1 / PUB_MS=200`，App 拉取间隔 250 ms），`v10`/`v11` 视为 legacy。
- `assets/mm/mmlink.sh` 属旧链路脚本；`p7setup.sh` 里对 `mm` 字段仍做"残留清理"语义（停进程 + 删文件 + 撤自启），并明确"随旧链路下线，mm 字段已不代表现役链路状态"。
- `LinkPurge` / `LinkToggleBridge.purge(mode)` 负责清理仪表侧历史版本取帧进程：`mode="scan"` 只检测、其他值执行 `kill`；结果走 `window.__LINKTOGGLE.onPurge(json)`，与 `open/close` 的 `onActionResult` 完全隔离，避免误改开关状态机。

### 5.3 地图与 SR 互相独立（R2）

- SR 与地图各有独立开关：前端 `srLinkSw` / `mmLinkSw`，状态字段 `srLinkState` / `mmLinkState`；原生侧 `AndroidLinkToggle.open('sr')` ↔ `open('mm')`、`close('sr')` ↔ `close('mm')`。
- 短命令层对应 `s1/t1`（SR）与 `s2/t2`（地图）；`s/t` 才是两条一起动。**新增功能时不要用 `s`/`t` 图省事**，否则会连带影响另一条链路。
- 判活口径也分开：SR 只认取数内核 `srfwd`（`LinkToggleBridge` 注释明确"判据必须跟 `SrChejiDeployer` / `p7setup.sh verify` 对齐"）；地图认 `mgrab` 进程。

---

## 6. 接手需注意的坑

1. **`p7setup.sh` 的判活口径必须与 12 件一致**。它按 `SR_REQ` 名单核文件、按 `srfwd` 判进程活。改了 12 件清单（增删改名）就必须同步改 `p7setup.sh` 的 `SR_REQ`/`SR_CNT` 与 App 侧 `SrChejiDeployer.FILES`、`SRFWD_SIZE`、`SRFWD_SHA256`，否则出现"文件明明部署成功却一直报缺件"。
2. **`srbootinstall.sh` 已停用，不得布置仪表自启（R4）**。它只存在于 `sr_probe.bak-sr-replace-20261216/` 备份里；`p7setup.sh` 甚至有专门步骤（L1011 附近 `cut_srboot_entry`）去铲除它历史上写入的自启入口（`p7boot.sh` 副本 + `/data/sr` 侧入口）。把自启装回去 = 重演"每 60 s 净增一个取数进程 → D-Bus 挤满 → 30510 堵死 → 仪表黑屏"的故障。
3. **历史中间产物路径超长导致构建删除失败**。见 2.5 第一条：清 `app\build\intermediates\compatible_screen_manifest` 再构建；清理目录用图形化/`delete` 类工具，不要在 shell 里批量 rm。
4. **版本迭代注释不得删除**。`app/build.gradle` 里那几十行 `// vX.Y.Z-betaNN：...` 是唯一的版本演进记录，压缩或删除会让后续排障失去线索。
5. **30510 是串行单连接且对 FIN 极敏感**。不要在业务代码里并发发命令、不要复用 Socket、不要在超时后继续在同连接上重发；新增命令必须 ≤ 40 字节，超出就拆成脚本投送 + 短命令调用（`srkill.sh`/`srstop.sh` 就是这么来的）。
6. **现场排障顺序**：`CMD_PORT`（通道自身健康，看 `rxq`/`verdict`）→ `CMD_DIAG`（`srpid/sralive/miss/mmbootlog`）→ FTP 核对 `/data/sr/` 12 件与 `srfwd` 大小 → 最后才怀疑脚本逻辑。通道堵死时任何 exec 都不可用，只剩 FTP 2221（`SrRescueBridge` 急救通道就是为此存在）。
7. **改前端要改对文件**：`app/src/main/assets/index.html` 生效；根目录 `assets/index.html` 与一堆 `index.html.bak-*` 只是历史副本。
8. **`assets/sr_probe/srfwd` 是二进制**，大小与 SHA256 必须与 `SrChejiDeployer` 常量一致，替换时两处一起改。
9. **`noCompress += ['glb','ktx','ktx2','srbridge','srfwd']`**：这几个扩展名不压缩是刻意的（`srfwd` 要按字节投送，glb 直接 mmap 读）。不要因为"包变小"把它们去掉。

---

## 7. 关键文件索引

### 7.1 构建与配置

| 路径 | 作用 |
|---|---|
| `app/build.gradle` | 版本号（L68–69）、SDK 级别、`noCompress`、`exclude 'com/show/p7/.backup/**'` |
| `settings.gradle` | 模块声明 |
| `build.gradle` | 根插件声明 |
| `gradle/wrapper/gradle-wrapper.properties` | Gradle 版本 |
| `gradlew.bat` / `gradlew` | 构建入口 |
| `local.properties` | SDK 路径（本机专用） |
| `app/src/main/AndroidManifest.xml` | 权限、Activity、服务、开机广播 |

### 7.2 前端

| 路径 | 作用 |
|---|---|
| `app/src/main/assets/index.html` | 全部 UI/JS（1,147,545 字节，3 个内联 script 块） |
| `app/src/main/assets/three.min.js` 等 | Three.js 及后处理/加载器 |
| `app/src/main/assets/p7biglight.glb` | 主模型（约 56 MB） |
| `app/src/main/assets/sr/*.glb` | SR 场景目标物模型 |

### 7.3 原生核心

| 路径 | 作用 |
|---|---|
| `java/com/show/p7/MainActivity.java` | 入口、WebView、13 个桥注册（L745–L817）、加载 `file:///android_asset/index.html`（L882） |
| `java/com/show/p7/LinkToggleBridge.java` | 单链路 `open/close/purge/query`，状态回填 |
| `java/com/show/p7/LinkCmd.java` | 30510 唯一出口，短命令常量与串行闸门（40 字节 / 3 s 间隔 / 12 s 读超时） |
| `java/com/show/p7/MeterRpc.java` | 30510 RPC 实现（PORT 30510、4 s 连接、30 s 读、每次新建 Socket） |
| `java/com/show/p7/LinkPurge.java` | 仪表侧历史取帧进程清理（scan / kill） |
| `java/com/show/p7/LinkSelfCheck.java` / `LinkScript.java` / `LinkSession.java` | 部署自检、FTP 脚本投送、会话闸门 |
| `java/com/show/p7/SrDeployer115.java` | SR 部署入口（v1.10.115 移植），委托 `SrChejiDeployer` |
| `java/com/show/p7/SrChejiDeployer.java` | SR 部署执行体：12 件投送、还原、诊断、端口三态 |
| `java/com/show/p7/SrChejiBridge.java` | 部署页桥（16 个方法，含 `srStartNow`） |
| `java/com/show/p7/SrBridge.java` / `SrBinBridge.java` | 旧 SR 桥与二进制管理 |
| `java/com/show/p7/SrReceiverService.java` | SR 数据接收前台服务 |
| `java/com/show/p7/SrFrame.java` / `SrFrameParser.java` | SR 帧解析（24 行 key=value） |
| `java/com/show/p7/SrRuntime.java` / `SrWatchdog.java` / `SrAutoStart.java` / `SrBootReceiver.java` | 运行期状态、看门狗、App 侧开机拉起 |
| `java/com/show/p7/SrRescueBridge.java` | FTP 急救通道（30510 堵死时用） |
| `java/com/show/p7/MinimapBridge.java` / `Mm7.java` / `MiniMapRxService.java` | 地图交互、mgrab 部署与控制、HTTP 拉流服务 |
| `java/com/show/p7/MmRpcDeployer.java` | 地图侧 30510 部署（含旧 mmhttp 链路） |
| `java/com/show/p7/NavSource.java` / `NavStreamDeployer.java` / `NavStreamServer.java` | 导航数据源（montecarlo logcat）与推流 |
| `java/com/show/p7/P7FloatWindow.java` / `P7NotificationListener.java` / `P7App.java` | 悬浮窗、通知监听、Application |
| `java/com/xpeng/p7show/CarBridge.java` / `CarProbeClient.java` / `CarProbeDeployer.java` | 车辆信号、探针客户端与部署 |
| `java/com/xpeng/p7show/AdbClient.java` | 本地 ADB（102 KB，轮询 600 ms 读超时、鉴权 60 s） |
| `java/com/xpeng/p7show/LocSource.java` / `LccSource.java` / `MediaSessionLyric.java` / `FtpChannel.java` | 定位、LCC、歌词、FTP 通道 |

### 7.4 仪表侧脚本

| 路径 | 作用 |
|---|---|
| `assets/link/p7setup.sh` | 仪表统一控制脚本（12 个动作，L1811 起分发） |
| `assets/sr_probe/*`（12 件） | SR 取数全套（见 3.1） |
| `assets/mm/mgrab.sh` | 地图现役取帧（`VER=mgrab-v1.1-b67`） |
| `assets/mm/mmlink.sh` | 旧地图链路脚本 |
| `assets/nav/p7car.sh` / `p7nav.sh` | 导航侧脚本 |
| `assets/carprobe/carprobe.jar` + `p7carprobe.sh` | 车辆探针 |

### 7.5 源码包内容说明

`P7Show_dev_源码_v2.3.0beta9.zip`（167 个文件，60.39 MB，MD5 `CBB80A195A8A910AB112499AAB08B8AE`）包含：

| 包含 | 说明 |
|---|---|
| `app/`（排除 `app/build/`） | 全部 Java 源码、`AndroidManifest.xml`、`res/`、`assets/`（含 `sr_probe` 12 件、8 个 SR 模型、`p7biglight.glb`）、`proguard-rules.pro`、`app/build.gradle`、`app/legacy_30510/` |
| `gradle/wrapper/` + `gradlew` + `gradlew.bat` | Gradle wrapper（jar + properties + 启动脚本） |
| `build.gradle` / `settings.gradle` / `gradle.properties` | 构建配置 |
| `docs/` | 8 份历史落地说明（小地图链路、短命令收敛、部署页改造等） |
| `README.md` / `LICENSE` | 工程说明与许可 |

| 已排除 | 原因 |
|---|---|
| `app/build/`、根 `build/`、`build-sr/` | 构建产物 |
| `.gradle/`、`.idea/` | 缓存与 IDE 配置 |
| `*.apk`、`*.iml` | 安装包与 IDE 模块文件 |
| `local.properties` | 本机 SDK 路径，需接手方自行创建（内容：`sdk.dir=<Android SDK 路径>`） |
| 根目录 `backup/`、`dist/`、`output/`、`sr/`、`sr_p2/`、`temp/`、根 `assets/`、`build*.log` / `*.err` / `*.out` | 历史留档与构建日志，不影响构建；需要追溯时向原作者索取完整工程 |

接手后第一步：在工程根创建 `local.properties` 指向本机 Android SDK，执行 `.\gradlew.bat assembleDebug --offline --console=plain` 验证可编译。

---

## 附：与本版本（v2.3.0beta9）相关的交付物

| 名称 | 说明 |
|---|---|
| `P7Show_v2.3.0beta9.apk` | 本版本安装包（79,215,072 字节，versionCode 367） |
| `P7Show_dev_源码_v2.3.0beta9.zip` | 源码包（排除 `build/`、`.gradle/`、`.idea/`、`*.apk`、`*.iml`） |
| `P7Show_dev_技术交接文档_v2.3.0beta9.md` | 本文档 |
*（内容由AI生成，仅供参考）*
*（内容由AI生成，仅供参考）*
