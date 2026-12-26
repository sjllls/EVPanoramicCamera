# MG4 全景行车记录仪

面向骁龙 8155（arm64-v8a）车机平台的多路全景行车记录仪 Android 应用，支持 Android 9.0（API 28）及以上。

多路鱼眼摄像头实时预览 + HEVC 硬件编码录制，录像存于外挂 USB 硬盘，内置回放播放器。

## 界面截图

**主界面**（三路鱼眼实时预览，标题栏含实时时间与存储容量）：

![主界面](screenshots/main.png)

**设置面板**（摄像头勾选、分辨率、预览画幅、分档缩放滑块、存储位置）：

![设置](screenshots/settings.png)

---

## 功能特性

### 录制
- **多路同时录制**：摄像头自动侦测（cameraID / 朝向 / 数量动态枚举，无需硬编码），在设置中按 ID 勾选，可 1~4 路同时录制
- **HEVC 硬件编码**：MediaCodec Surface 零拷贝硬编（8155 上命中 c2.qti.hevc.encoder，与 ffmpeg 硬编同路径），设备无 HEVC 编码器时自动回退 H.264；MP4 封装
- **分辨率可选**：720P / 480P（自动匹配 HAL 支持的最近尺寸）
- **动态码率**：低分辨率分析流做帧间差分运动检测，码率 1.2~3Mbps 自适应（CBR）
- **2 分钟自动分段**：单文件 ≤ 2 分钟，编码器不重启、无缝切分
- **文件命名**：`CAM<cameraID>-<录制起始时间>.mp4`，时间精确到秒（纯数字 `年-月-日-时-分-秒`），如 `CAM1-2026-10-30-22-55-03.mp4`，文件名即实现时间追溯
- **循环写入**：开启新分段前检查剩余容量，不足 1GB 时自动从各摄像头目录删除文件名最早（时间最早）的录像，直至空间达标；每个目录始终保留最新的 1 个文件
- **断电安全落盘**：分段写入 `.part` 临时文件并每 2 秒强制 `fd.sync()` 落盘（断电最多丢最近约 2 秒数据）；分段正常收尾才改名为 `.mp4`，异常断电/死机/强杀只残留 `.part`（下次启动自动清理），回放列表中出现的永远是完整可播放的文件
- **标题栏实时时间**：主界面标题"全景行车记录仪"旁显示系统实时时间（精确到秒，每秒刷新）
- **存储容量显示**：时间旁显示"已用 xx GB/总共 xx GB"，在 App 启动、开启新分段文件前（循环写入清理后）、停止录制后刷新
- **录制容错**：单路会话配置失败自动降级重试（全量流 → 去分析流 → 仅录制流）；断线重连限次退避；帧错误看门狗；单路故障不影响其它路与 App 本身
- **后台保活录制**：录制期间运行前台服务（常驻通知，camera 类型；START_STICKY 被杀自动拉起），切入后台多路采集不中断
- **多层防杀保活**：录制中切后台时自动叠加 1 像素透明窗口把进程提升到"可见"级（比前台服务更难被杀，默认开启无需开关），两条策略自动降级：悬浮窗（需"显示在其他应用上层"权限）→ 副屏 Presentation（参照高德地图"飞屏"机制，通过 DisplayManager 在仪表盘等第二块屏上显示，**无需任何权限**，1 像素全透明不拦截触摸、不影响仪表屏原 UI）；**副屏保活 Activity**：录制开始时自动将透明 Activity 启动到副屏（Display 1 仪表/副驾屏优先），使进程持有"副屏 top task"，规避部分车机厂商 FwManager 按屏幕任务列表的 inactive-kill 查杀（前台服务与悬浮窗对此类查杀无效）；配套**副屏自动开启（不依赖两套百度/原厂地图 App）**：App 启动时优先直连系统共享库 `MultiDisplay.sendMessage(2016, {"request":0})` 点亮副屏（`com.zone.service.naviservice` 被禁用也能用），共享库不可用时自动回退绑定 naviservice 的 `IDashboardBinder` 转发；副屏直接显示自己的正常界面，百度地图与 naviservice 均可禁用+ 录制期间 PARTIAL_WAKE_LOCK 防 CPU 休眠 + 引导加入电池优化白名单（每次会话最多提示一次）
- **录制会话与界面解耦（4.1）**：`RecordingManager` 由进程级 `RecordingHub` 持有，Activity 只负责预览显示——后台 Activity 被系统回收时**不再拆录制会话**，只解绑预览并把采集会话重建为「仅采集+编码」，录像连续不断段；重新进入 App 也只重绑预览面，不打断录像
- **录制看门狗（4.1）**：无障碍服务（由系统绑定，进程等级高于「可见窗口」的悬浮窗）每 5 秒巡检——只要「服务认为应在录制」而会话已丢失，就当场后台补录，无需用户点进 App
- **被杀自动恢复**：进程被系统杀死后，前台服务粘性重启并自动拉起 App，延时自动重新开录（行驶记录中断自动接续，仅在恢复点之后的画面缺失）
- **后台省电与防误报**：未录制状态下切入后台 3 秒后自动释放全部摄像头，回到前台自动重新获取；App 在后台期间的摄像头错误不再弹出气泡提示
- **延时自动录制**：开启"启动自动录制"后，App 启动延时 3 秒（等待多路摄像头就绪、避开启动期硬件负载高峰）再自动开录，避免部分 cam 因负载过高打开失败
- **开机自启**：设置中开启后，车机上电（BOOT_COMPLETED / QUICKBOOT_POWERON / 应用升级）自动打开 App；与"启动自动录制"配合实现上电即录
- **档位自动化（三个独立开关）**：「非 P 档自动开始录制」监听 R / N / D 等所有已识别的非驻车档位；「P 档自动停止录制」独立控制回 P 档是否停录；「启用前摄」在行驶档通过 ADB 强制结束原厂 `com.zone.service.dvr` 进程释放前摄（只 force-stop、不 disable，保证下次上电正常），回 P 档主动拉起原厂服务。基于车机 Vehicle HAL（详见 `VEHICLE_SIGNAL_API.md`）
- **ADB 自引导与权限自授权**：App 启动后自动尝试开启网络 ADB（127.0.0.1:5555，setprop → su 逐级降级；与车机无线 ADB 工具相同的属性序列），连通后通过 ADB shell 为本应用写入所需 AppOps（后台运行、悬浮窗、WakeLock、存储、后台 Toast、后台相机）与运行时权限（悬浮窗同时执行 `pm grant` 与 `appops set` 双写），并加入电池优化白名单；开启开机自录 / 档位录制时，会等待权限写入完成后再开始录像。若车机要求确认调试授权，App 会提示你在车机屏幕点"允许"并自动重试；设置 →「诊断与授权」可实时查看 ADB / AppOps / 档位状态、手动重试，并可导入一份已被车机认可的 ADB 私钥（PC 上授权的 adbkey）。*注：能否由普通 App 自动开启取决于车机是否放行该属性写入（或 su 可用）；若车机限制严格，需先手动开启网络 ADB 或预装为系统应用*
- **导航栏相机图标（仅后台显示、可拖动）**：App 处于前台时自动隐藏（任一 Activity 在前台即隐藏，避免遮挡预览与 Dock）；**退到后台后显示，层级高于普通应用窗口**（`TYPE_APPLICATION_OVERLAY` + `FLAG_LAYOUT_IN_SCREEN` + 不裁剪 insets + 刘海短边模式；实测车机状态栏仍在其之上，属系统层级限制）；尺寸为原版 2 倍、水平居中偏右；默认位置 = 屏宽 48%、距顶 2dp 的基准行**下移 1.5 个图标高度（≈78dp）**——贴顶会被车机状态栏盖住点不到，下移后图标整体落在状态栏下方；**长按 450ms 进入拖动模式**，松手后位置写入配置持久保存，下次后台显示沿用（拖动有**状态栏安全线**，拖不进状态栏区域；默认落点带版本号，改默认值时自动作废旧坐标）；**设置 → 系统 → 「复位悬浮图标位置」**可一键清掉拖动记录并回到状态栏下方默认点；未录制为灰白色，录制中镜头位置红点呼吸闪烁；点击回到 App。**前台判定只看用户界面 Activity**：副屏保活占位页（`ClusterKeepAliveActivity`）实现 `ForegroundNeutralActivity` 被排除，因此**录制中退到后台图标照样显示**（4.1 及之前它被算作前台，导致「录制中不显示、停止录制后才出现」的倒置）
- **无障碍保活服务**：通过 ADB 自授权启用无障碍服务（系统长期绑定，提升进程优先级）；诊断面板实时显示启用状态与服务连接状态
- **应用权限管理**：底部 Dock「权限管理」入口，读取本机所有应用列表，经 ADB 查看并修改其他应用的运行时权限（`pm grant/revoke`）与 AppOps（`appops set`）；修改失败时弹出固定尺寸、可滚动、可复制的详情对话框，完整显示命令输出与堆栈，不再被超长 Toast 截断
- **主界面 Dock**：预览区占满标题栏与底部 Dock 之间，消除大面积空白；底部 Dock 提供录制、暂停、媒体回放、权限管理、设置五个入口
- **设置分页**：设置按「画面 / 录制 / 车机 / 系统」四页分类；后台保活与导航栏图标已成为默认能力，去除相关开关

### 预览与显示
- 四路自动 2×2 宫格排布，顺序为 **CAM 1 / 2 / 3 / 0**（CAM 0 固定在右下角）；1~3 路自适应无空洞布局并缩放至一页内
- 传感器方向自动校正 + 前置镜像；车机实测旋转校准量可调
- **分档画面缩放**：单路 / 全屏 / 双路 / 三路四个独立倍率，可在设置中滑块调节（0.5~3.0），适配不同鱼眼镜头视野；恢复默认一键重置
- **预览画幅可选**：16:9 / 4:3（部分鱼眼 HAL 的完整圆画面只在 4:3 缓冲内）
- 点击任意预览格进入该路**全屏预览**，录制中切换不影响编码流；**进入放大界面后再点一下画面即返回网格主界面**（左上角返回按钮同为退出）
- 沉浸式全屏（隐藏状态栏/导航栏）；针对无手势返回的车机，各界面左上角均带半透明返回按钮

### 存储
- 支持**外挂 USB 硬盘**（targetSdk 29 + 传统存储视图直连，不依赖 SAF，Android 11 车机稳定）
- App 内**文件夹浏览器**选择存储位置：顶层列出所有挂载卷（`/proc/mounts` 解析 + 系统卷枚举双通道，兼容硬盘 UUID 随机变化如 `/storage/1F13-3D4D`），支持逐级进入/返回、新建文件夹、长按路径手动输入兜底
- 选定后自动使用其下 `Carsight/` 作为录像根目录（已存在则直接使用）
- 录像按 cameraID 分文件夹：`存储位置/Carsight/<cameraID>/CAM<cameraID>-<录制起始时间>.mp4`
- MP4 不写入旋转方向元数据（播放器自行处理画面方向）

### 回放
- 按文件夹分类两级浏览（摄像头 → 视频列表）
- **多选删除**：支持文件与文件夹勾选批量删除（二次确认）
- ExoPlayer（Media3）硬件解码播放，倍速 0.5~2x、进度条拖拽

### 设置
半透明设置面板（标准 AlertDialog，横屏/任意 ROM 均可靠）：
- 设置分四页：画面（摄像头勾选、分辨率、预览画幅、四档缩放滑块）、录制（启动自动录制、存储位置、循环阈值）、车机（开机自启、非 P 档开录 / P 档停录 / 启用前摄三个独立开关）、系统（保活调试——**调试红点画在副屏右上角**、诊断信息开关（默认关闭）、重试授权、导入密钥、复位悬浮图标位置）。诊断与授权已并入「系统」栏，不再单独设分栏。后台保活与导航栏相机图标为默认功能，不再提供开关

---

## 环境要求

| 项 | 要求 |
|---|---|
| JDK | 17 |
| Android SDK | API 34（platform 34、build-tools 34.0.0） |
| Gradle | 8.2（Wrapper 自动下载，已配置腾讯镜像） |
| AGP / Kotlin | 8.2.2 / 1.9.22（依赖自动解析，Maven 走阿里云镜像） |
| IDE | Android Studio Hedgehog 及以上（可选，命令行亦可） |

---

## 编译方法

### 方式一：Android Studio
1. 安装 Android Studio（自带 JDK 17）
2. `Open` 选择本目录（工程根目录）
3. 等待 Gradle 同步完成后，`Build > Build APK(s)`，或菜单生成签名 APK

### 方式二：命令行

前置条件：JDK 17 + Android SDK。若 SDK 未通过 `ANDROID_HOME` 指定，在本目录创建 `local.properties` 写入：

```properties
sdk.dir=<你的 Android SDK 路径>
```

```bash
# Windows
gradlew.bat assembleRelease

# Linux / macOS
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`（已用内置密钥库自动签名）

Debug 版：`gradlew.bat assembleDebug`（无需签名配置）

---

## 安装与首次配置

1. 连接车机（开启 USB 调试），安装：
   ```bash
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
2. 首次启动授予相机/存储权限
3. 点击底部 Dock 右下角设置：
   - 勾选要录制的摄像头（自动侦测列表）
   - 选择分辨率与预览画幅
   - 点击"更改"选择存储位置（外置硬盘实时列出），选定后自动建立 Carsight 目录
4. 点击底部录制按钮开始；插入车机点火自启场景可开启"启动自动录制"

---

## 签名信息

| 项 | 值 |
|---|---|
| 密钥库文件 | `mg4-release.keystore`（随发布包提供，出于安全考虑**不放入源码 zip**） |
| 别名 | `mg4cam` |
| 密钥库/密钥密码 | `mg4camera2026` |
| 有效期 | 30 年（至 2056 年） |

签名配置已写入 `app/build.gradle`，构建 release 自动签名（密钥库需位于工程根目录）。**请妥善保管密钥库**：覆盖升级必须使用同一签名。源码 zip 未包含密钥库与构建产物，如需 `assembleRelease`，请把 `mg4-release.keystore` 从发布包复制到解压后的工程根目录；仅编译 `assembleDebug` 则无需密钥库。

> 安全提示：如对外公开源码，建议将密码移出仓库（改由环境变量/gradle.properties 注入）并更换为自己的密钥库。

---

## 工程结构

```
├── README.md                # 本说明
├── VEHICLE_SIGNAL_API.md    # 车机信号接口说明
├── screenshots/             # 界面截图（main.png / settings.png）
├── settings.gradle          # 工程配置（阿里云 Maven 镜像加速）
├── build.gradle             # 顶层构建脚本（AGP 8.2.2 / Kotlin 1.9.22）
├── gradle.properties        # Gradle 全局配置
├── gradlew / gradlew.bat    # Gradle Wrapper 启动脚本（Gradle 8.2，腾讯镜像）
├── gradle/wrapper/          # Wrapper 运行时（gradle-wrapper.jar / properties）
├── mg4-release.keystore     # Release 签名密钥库（不放入源码 zip）
└── app/
    ├── build.gradle         # 模块配置（minSdk 28 / targetSdk 29 / arm64-v8a）
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/mg4/camera/
        │   ├── MainActivity.kt          # 主界面：预览网格/全屏层/存储浏览器/录制控制
        │   ├── SettingsSheet.kt         # 设置面板（勾选/分辨率/画幅/缩放滑块）
        │   ├── Prefs.kt                 # 配置持久化（SharedPreferences commit 同步落盘）
        │   ├── StorageManager.kt        # 存储卷枚举（/proc/mounts）/路径管理/分段命名
        │   ├── camera/
        │   │   ├── CameraScanner.kt     # 摄像头自动侦测（含逐 ID 兜底探测）
        │   │   ├── CameraRecorder.kt    # 单路引擎：Camera2 采集/HEVC 硬编/动态码率/会话降级
        │   │   ├── MuxerWrapper.kt      # MP4 封装与 2 分钟无缝分段
        │   │   ├── RecordingManager.kt  # 多路管理（回调切主线程、错开启动）
        │   │   └── RecordingHub.kt      # 进程级录制宿主（会话不随 Activity 销毁）
        │   ├── playback/
        │   │   ├── PlaybackActivity.kt  # 回放浏览 + 多选删除
        │   │   ├── PlayerActivity.kt    # ExoPlayer 播放（倍速/拖拽）
        │   │   └── MediaAdapter.kt      # 回放列表适配器（多选模式）
        │   ├── permissions/
        │   │   └── PermissionsActivity.kt  # 应用权限管理（经 ADB 管理其它应用权限）
        │   └── service/
        │       ├── RecordingService.kt      # 录制前台服务
        │       ├── AdbBootstrap.kt          # ADB 自引导（开启 5555 / 自授权 / auth/AppOps 双写）
        │       ├── LocalAdb.kt              # 内建轻量 ADB 客户端（socket 直连 127.0.0.1:5555）
        │       ├── ClusterSignalBridge.kt   # 副屏显示控制（naviservice 下发 request=0/1）
        │       ├── ClusterKeepAliveActivity.kt # 副屏透明顶层任务（防查杀 + 该屏不空）
        │       ├── KeepAliveOverlay.kt      # 后台保活窗口（悬浮窗 / 副屏 Presentation）
        │       ├── FloatingCameraIcon.kt    # 后台置顶相机图标（前台隐藏，长按可拖动）
        │       ├── AppForeground.kt         # App 前台/后台判定（活动实例集合，可自愈）
        │       ├── ForegroundNeutralActivity.kt # 标记接口：后台常驻 Activity 不计入前台
        │       ├── VehicleSignal.kt         # 车机 Vehicle HAL 信号（档位/车速/转向）
        │       ├── FactoryDvr.kt            # 原厂 DVR 进程接管（启用前摄场景）
        │       ├── Mg4AccessibilityService.kt # 无障碍服务（辅助 ADB 自授权）
        │       └── BootReceiver.kt          # 开机自启
        └── res/                         # Material 深色主题布局与矢量图标
```

---

## 车机适配要点（实测沉淀）

- **HAL 流组合限制**：部分 V4L2 HAL 不接受"预览+分析+编码"三路 Surface，会话配置失败时自动逐级降级（最差保录像、该路预览静止）
- **/storage 目录受限**：部分 ROM 对 `/storage` 的 `listFiles()` 返回不完整，存储浏览器顶层直接列出挂载卷并用 `/proc/mounts` 兜底
- **无输入法车机**：设置中所有数值调节均为滑块/开关，不依赖输入法
- **无返回键/手势**：全屏预览、回放、播放器左上角均有半透明返回按钮
- **预览/录像画幅**：默认 16:9；若鱼眼完整圆画面被 HAL 的 16:9 输出裁切，可在设置切到 4:3
- **配置丢失防护**：所有设置用 `commit()` 同步写盘，适应车机直接断电

---

## 副屏（仪表 / 副驾屏）显示

原厂副屏小地图是「三段式」：百度 HMI（`com.zone.hmi.navi`）渲染离线地图 → 原厂地图服务（`com.zone.service.naviservice`）转发 → 副屏 UI 显示。用 `pm disable-user` 禁用百度 navi 后，副屏一直停在"地图加载中"。

逆向两个 APK + 实机单步验证后的结论：

1. **真正决定副屏状态的是一条消息**：naviservice 经 `IDashboardBinder.sendDashboardMapActivityCreated(int)` 告知副屏「地图 Activity 是否已创建」。实测：

   | 下发值 | 副屏表现 |
   | --- | --- |
   | **0** | **副屏立即开始正常显示自己的界面** ← 本 App 采用 |
   | 1 | 副屏转入"等待地图 Surface"，等不到就黑屏 + "加载中" |

   原因：`request=1` 只是说"地图 Activity 已存在，等着收 Surface"，而真正往 Surface 里画图的是百度 HMI；HMI 被禁用后永远不会有 Surface 到来，于是黑屏转圈。`request=0` 则让副屏回到"没有地图"态，走它自己的正常界面。

2. **副屏那块屏还需要有 top task**。`dumpsys display` 显示 display 1（1280x768）原被 navi 的 `DashBoardActivity` 占用；这块屏空着时副屏 UI 同样会回到加载态，且本 App 进程也会被厂商 `FwManager` 的 inactive-kill 查杀（它按"每块屏的 top task"豁免进程）。

因此本 App 的做法：

| 手段 | 实现 |
| --- | --- |
| 副屏开启（首选·直连 4.3） | 清单声明 `<uses-library android:name="multidisplaymanager" android:required="false"/>` 等系统共享库，反射取 `com.zone.api.multidisplay.MultiDisplay.getInstance(ctx)` → 监听服务连接 → `sendMessage(2016, {"request":0})`；**不依赖 naviservice / 百度 HMI**，App 启动时自动执行一次 |
| 副屏开启（回退） | 共享库缺失或被固件限制时，仍走 v4.0 路径：绑定 `com.zone.service.naviservice`（`exported=true`、无权限限制）→ `IBinderPool.queryBinder("IDashboardBinder")` → `sendDashboardMapActivityCreated(0)` |
| 占位保活 | `ClusterKeepAliveActivity` 在副屏 Display 1 上保留一个 **1 像素全透明**顶层任务，不遮挡原 UI、不拦截触摸 |

> 为什么直连可行：naviservice 的 `DashboardImpl.sendDashboardMapActivityCreated()` 最终也只是调系统共享库 `com.zone.api.multidisplay.MultiDisplay.sendMessage(2016, json)`。本 App 声明同款共享库与权限 `zone.permission.multidisplay.MULTI_DISPLAY_NORMAL` 后用反射直接调同一通道；发送失败会按 500ms 重试 12 次，仍失败自动退回 naviservice。诊断面板会显示「通道=direct/naviservice」「副屏信号」「直连 MultiDisplay」原因。

设置 → 系统 → 副屏：

- **副屏自动开启**（默认开）：App 启动后自动下发 `request=0`；
- **「开启副屏」/「关闭副屏」**：手动下发 `request=0` / `request=1`。

手动命令验证（无需进设置页）：

```bash
adb shell dumpsys activity activities | grep -i "display #1" -A5   # display 1 的 top task 是否为 com.mg4.camera
adb logcat -s MG4KeepAlive MG4ClusterSignal                        # 落屏记录与下发记录
```


## 版本历史

| 版本 | versionCode | 主要变更 |
|---|---|---|
| 1.0~1.7 | 1~8 | 初版：多路录制/HEVC/分段/回放框架，存储与多路稳定性修复 |
| 1.8 | 9 | 修复线程崩溃（CalledFromWrongThreadException）、会话降级重试、旋转校准、内建文件夹浏览器 |
| 1.9 | 10 | 全屏预览、沉浸全屏、返回按钮、回放多选删除、存储浏览器重构 |
| 2.0 | 11 | /proc/mounts 枚举外置盘、预览自适应缩放 |
| 2.1 | 12 | 3 路小窗变换收敛修复、缩放三档分档 |
| 2.2 | 13 | 预览/编码缓冲优先 16:9；全屏/单路 contain 完整显示；双路 1.2/三路 1.8 分档 |
| 2.3 | 14 | 单路/全屏/双路/三路缩放设置化；预览画幅 16:9/4:3 选项 |
| 2.4 | 15 | 缩放设置改为滑块（无输入法车机友好） |
| 2.7 | 18 | 时间追溯改由文件名实现（CAM+ID+录制起始时间，精确到秒）；标题栏旁新增系统实时时间（精确到秒）。v2.5/v2.6 的画面烧录方案已回退（直连编码保持不变） |
| 2.8 | 19 | 统一深色 UI：主题改为纯暗色（不再跟随系统浅色模式），修复浅色模式下存储选择对话框白字白底看不清的问题 |
| 2.9 | 20 | 循环写入（剩余容量不足 1GB 自动删除最早录像）；断电安全落盘（.part 临时文件 + 周期 sync + 收尾改名，启动清理残留） |
| 3.0 | 21 | 标题栏新增存储容量显示（已用/总共，三个时机刷新）；控制栏去除重复的独立停止按钮（开始按钮录制中切换为停止） |
| 3.1 | 22 | 循环录制阈值支持在设置中自定义（固定剩余容量 GB / 总容量百分比，PR #1 合入）；分档缩放默认值调整为单路 0.8 / 全屏 0.7 / 双路 1.3 / 三路 2.0（恢复默认同步更新） |
| 3.2 | 23 | 后台保活增强（前台服务 START_STICKY 被杀自动拉起）；未录制切入后台 3 秒释放摄像头、回前台自动重新获取；后台期间不再弹错误气泡；自动录制加 3 秒延时（等待多路摄像头就绪） |
| 3.3 | 24 | 后台录制多层防杀保活：录制中切后台叠加 1 像素透明窗口（进程提升到"可见"级，设置中可开关）——悬浮窗与副屏 Presentation 双策略自动降级（副屏方式参照高德地图飞屏机制，无需悬浮窗权限）+ 录制期间 WakeLock + 电池优化白名单引导；进程被杀后服务粘性重启并自动拉起 App 恢复录制（行驶记录缺口后自动接续）；状态栏显示白色半透明圆形摄像头图标、红点呼吸闪烁（0.8 秒两态交替），通知栏持久通知实时显示录制时长；设置新增保活调试开关（开启后副屏保活点变红色呼吸闪烁，肉眼验证保活是否生效）；四路固定 2×2 宫格并显示 CAM 1/2/3/0（CAM 0 右下角）；新增开机自启、桌面悬浮摄像头图标（点击回 App）、档位自动录制（D/R 档，读取车机 Vehicle HAL 信号） |
| 3.4 | 25 | 档位自动化改为三个独立开关（非 P 档自动开录 / P 档自动停录 / 启用前摄）；新增 ADB 自引导（多策略自动开启网络 ADB 5555）和 AppOps/权限自授权，开机自录与档位录制等待权限写入完成后再开始；新增启用前摄开关（行驶档 force-stop 原厂 DVR 进程，P 档主动拉起，不 disable）；修复 ADB shell 通道缺少 `shell:` 前缀导致命令无法执行的问题 |
| 3.4.1 | 26 | 修复 ADB 协议 `WRTE` 消息字字节序错误（导致所有 shell 响应被丢弃、自授权与档位读取全失效）；修正 VHAL 属性 ID 掩码（低 16 位匹配）；档位属性改读不带 `--hal` 的 `dumpsys car_service`；授权命令超时放宽并输出诊断日志 |
| 3.4.2 | 27 | 设置菜单恢复功能分组（摄像头与画面 / 录制与存储 / 后台保活 / 车机联动 / 诊断与授权）；新增实时诊断面板显示 ADB 通道、车机授权等待、AppOps 与档位状态；ADB 调试授权需人工确认时自动等待并重试（最长 2 分钟）；支持导入已被车机认可的 ADB 私钥并立即重新授权；等待授权期间降低档位轮询频率避免反复弹框 |
| 3.4.3 | 28 | 修复 Manifest 缺少 `INTERNET` 权限导致本地 ADB socket 创建即失败（`socket failed: EPERM`，握手 0 次、自授权/档位/悬浮窗全部失效）；诊断面板 AppOps 状态改为显示具体异常类型 |
| 3.5 | 29 | 悬浮摄像头图标改为顶部导航栏常驻相机图标（录制中镜头红点闪烁）；ADB/权限幂等化（已连通不重启 adbd、权限齐全跳过重复授权）；新增 ADB 自授权无障碍服务并在诊断页显示结果；修复档位信号轮询在主线程执行导致的 `NetworkOnMainThreadException`（档位录制失效主因）及回 P 档未取消排队开录任务的问题；设置改为四页分类并移除已默认化的保活/悬浮图标开关；新增应用权限管理（经 ADB 管理其他应用权限）；主界面改为底部 Dock 样式消除空白 |
| 3.6 | 30 | 修正"右上角设置"提示为「底部 Dock 右下角设置」并同步 README；导航栏相机图标放大至原尺寸 2 倍（26dp→52dp）并右移至屏宽 48%；ADB 自授权对自身双写 `SYSTEM_ALERT_WINDOW` 运行时权限与 AppOps（任一缺失即补写）；权限管理失败提示改为固定尺寸、可滚动、可复制的详情对话框，完整显示命令输出与堆栈 |
| 3.7 | 31 | 逆向原厂地图链路（`com.zone.service.naviservice` + `com.zone.hmi.navi`）定位副屏"地图加载中"根因：禁用百度 navi 后副屏该屏没有任何 App 持有 top task；副屏占位 Activity 改为**优先落在副屏 Display 1**（原逻辑优先 Display 2，恰好绕开了真正要接管的屏），并提供「状态页 / 1 像素透明占位」两种占屏内容；新增副屏地图信号桥（绑定 naviservice → `IBinderPool.queryBinder("IDashboardBinder")` → 补发 `sendDashboardMapActivityCreated(0/1)` + `getDashboardViewState()`），设置页新增副屏开关与"测试并读取 naviservice 日志"诊断 |
| 3.8 | 32 | 新增「副屏 top 争夺诊断」：经内建 ADB 采样 `dumpsys activity activities` / `dumpsys window displays`，只在值变化时记录，输出 Display 1 顶层任务切换时间线与本 App 占屏存活状态，用于定位"闪一下又回加载中"的抢占方；占屏 Activity 补齐 onPause/onStop/onDestroy 生命周期日志；naviservice 日志探针改为三级判定（`mMultiDisplayConnected` / `MultiDisplay 已收到消息` / 未连接），修正只认单一字段导致的"未 init"误报 |
| 3.9 | 33 | 修复"点测试不再触发副屏一闪"：`start()` 幂等导致桥一旦绑定就不再重发（v3.7 那次闪烁恰是进程重启后首次绑定）；测试改为 `forceSequence()` 强制重跑 `0→1→查视图`，并新增「单步发 0 / 单步发 1 / 查视图状态」三个按钮用于把闪烁归因到具体某一帧；发送结果追加 `delivered` 与 `binderAlive`，区分"没送到"与"送到了但 naviservice 静默丢弃" |
| 4.0 | 34 | **副屏显示定型**：实机单步验证确认 `request=0` 让副屏正常显示、`request=1` 使其黑屏卡"加载中"，据此把 `ClusterSignalBridge` 固化为 `enableSecondaryScreen()`（发 0）/ `disableSecondaryScreen()`（发 1），App 启动即自动发 0，停止录制不再改动副屏状态；清理全部过程性调试功能（top 争夺探针、读 naviservice 日志、强制重跑序列、查视图状态、副屏状态页），设置页只保留「副屏自动开启」开关与「开启副屏 / 关闭副屏」两个按钮；Dock 栏录制与回放图标区分——录制改红点圆环 `ic_rec`（录制中切方块 `ic_stop`），回放改历史时钟 `ic_playback`（原两者同为 `ic_play_circle`）；**导航栏相机图标改为"前台隐藏 / 后台显示"**——新增 `AppForeground`（Activity started/stopped 计数，前台不显示图标，切到桌面才显示），后台显示时通过 `FLAG_LAYOUT_IN_SCREEN` + `setFitInsetsTypes(0)` + 刘海短边模式提升层级，并支持**长按 450ms 拖动**、松手持久保存位置；默认落点定为屏宽 48%、距顶 2dp 基准行**下移 1.5 个图标高度（≈78dp）**——车机状态栏层级高于 overlay，贴顶会被遮挡点不到；拖动时钳制在状态栏安全线以下，设置 → 系统新增**「复位悬浮图标位置」**一键回到默认点；**诊断面板改为开关控制且默认关闭**——关闭时隐藏诊断栏、停止 1.5s 轮询、把握手计数/错误/文本清零（`LocalAdb.resetDiagnostics()`），`handshakeCount` 由 Int 改 Long，避免长期运行溢出；**单路放大改为可反向切换**——全屏预览画面加点击监听，再点一下即 `exitFullscreen()` 回到网格主界面（原来只能靠左上角返回按钮退出）；**修复"从悬浮窗回 App 录像被中断 + 顶部仍显示录制中"**——根因是后台释放过摄像头后 `onResume` 无条件 `reacquireCameras()`（内部 `stopAll/releaseAll`）把后台刚重开的录制拆掉，现改为录制中跳过会话重建、`buildPreviews()` 记录重建前状态并在重建后自动续录、`onDestroy` 录制中不再停录制服务（`RecordingService.running` 静态标志供新实例判断恢复）、新增 `syncRecordingUi()` 让状态文字与实际录制状态强制对齐；**保活调试红点改到副屏**——调试模式优先副屏（占位 Activity 右上角 48dp 红点 / 副屏 Presentation），仅在无副屏时退回主屏并打警告，`showPresentation` 优先 Display 1；**诊断与授权并入系统栏**，去掉独立分栏标题 |
| 4.1 | 35 | **修复后台录像被中断的真根因**：此前 `RecordingManager` 由 MainActivity 持有，后台 Activity 被系统回收时 `onDestroy()` 直接 `releaseAll()` 把录制会话拆掉，才出现「悬浮窗还活着、录像却停了」——进程根本没死（悬浮窗由本进程 WindowManager 持有），只是承载 UI 的 Activity 被回收。现新增进程级宿主 `RecordingHub`（manager/storage 单例，只持 applicationContext），Activity 退化为纯显示器：销毁时只解绑预览并把会话重建为仅采集+编码（`CameraRecorder.detachPreviewKeepRecording`），MP4 不分段；重新进入 App 走 `buildPreviews(keepActiveRecording=true)`，同样不拆会话只重绑预览面；`RecordingService` 声明 `stopWithTask=false`，进程被强杀后粘性重启直接后台续录（`RecordingHub.resumeIfLost`），不再抢前台界面；**无障碍服务升级为录制看门狗**：`Mg4AccessibilityService` 由系统绑定（进程等级高于悬浮窗），每 5 秒巡检「服务在跑但会话丢失」并当场补录，日志 tag `MG4KeepAlive` 记录补录动作 |
| 4.2 | 36 | **修复悬浮图标显隐倒置（录制中后台不显示、停止后反而显示）**：根因在前台判定——`startRecording()` 会拉起副屏保活占位页 `ClusterKeepAliveActivity`（同进程 Activity），`AppForeground` 用裸计数器把它算作「App 在前台」，于是 MainActivity 退到后台后计数仍为 1，`isForeground` 恒为 true，`FloatingCameraIcon.show()` 直接返回 false；停止录制时占位页 finish、计数归零，图标才冒出来。修复：① `AppForeground` 改为 **Activity 实例集合（弱引用）**，由「集合是否为空」推导前后台，`onActivityDestroyed` 兜底移除，计数漂移不再可能（此前只要有一次 start/stop 不成对，图标就永久不再出现，这正是「开机几次后才出现」的间歇性来源）；② 新增标记接口 `ForegroundNeutralActivity`，副屏占位页实现它，被前台判定忽略；③ 无障碍看门狗增加**图标自愈**——每 5 秒核对「不在前台且应显示却没有窗口」，补一次 `show()`，兜住 ROM 重启 SystemUI 后静默清掉 overlay 的情况；④ 诊断面板新增「图标：显示中/未显示 前台=是/否 [活动列表]」，排查时一眼能看出是前台判定错误还是权限/窗口问题 |
| 4.3 | 37 | **修复两类后台录制回前台问题**：①「后台档位开录 3 秒后从悬浮窗进 App 预览冻结、回放正常」——根因是未录制退后台 3 秒后 `bgReleaseTask` 已 `releaseAll()` 拆掉旧 recorder，档位在后台又新建 recorder 起录（无预览面）；回前台时因 `manager.isRecording` 跳过会话重建，而原 Activity 的 TextureView 从未销毁、不再触发 `onSurfaceTextureAvailable`，画面停在被释放前的最后一帧。现新增 `CameraRecorder.startPreview(surface, token)` 按 `SurfaceTexture` 幂等去重，`RecordingManager.bindPreview(..., token)` 透传，`MainActivity.onResume` 调 `rebindVisiblePreviews()` 把网格/全屏可见预览面统一补绑（已绑同面直接跳过，不重建会话、不丢帧）；②「长时间录制后从悬浮窗进 App 预览框录制红点不显示」——Activity 被系统回收重建后新视图 `recDot` 默认 `gone`，而录制状态早已是 RECORDING 不会再回调 `onStateChanged`；新增 `RecordingManager.stateOf(id)` 查询状态，`syncRecIndicators()` 在 `onResume`/`buildPreviews` 时按真实状态恢复每格红点与全屏红点。**副屏点亮不再依赖 naviservice/百度 HMI**：`ClusterSignalBridge` 新增直连系统共享库通道（反射 `com.zone.api.multidisplay.MultiDisplay` → `sendMessage(2016, {"request":0})`，带服务连接监听与 500ms×12 重试），清单声明可选 `<uses-library>`（multidisplaymanager / com.zone.api.soa / coreservicemanager / zone.system）与 `zone.permission.multidisplay.MULTI_DISPLAY_NORMAL`；共享库不可用或失败时自动回退原 `IDashboardBinder` 转发。诊断面板新增「副屏通道」「副屏信号」「直连 MultiDisplay」状态行 |

---

## 致谢

感谢以下开发者的贡献：

- **alanpfx** <<alanpfx@users.noreply.github.com>>
