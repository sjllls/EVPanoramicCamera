# MG4 车机信号读取接口说明

> 目标车机：上汽 MG4 / zone 平台 Android Automotive 车机。
> 本文记录车速、灯光、档位等车辆信号的读取方式，以及本项目据此实现的档位自动化（非 P 档自动开录 / P 档自动停录 / 前摄进程切换）。

## 1. 核心结论：需要车机 ADB(root) 通道

该车机基于 Android Automotive（Vehicle HAL），车辆信号来自 `dumpsys car_service --hal` 的 `All Events` 段。但 **`dumpsys` 是 shell 权限命令，普通三方 App 进程无权执行**。可用路径：

- 车机 `adbd` 以 root 运行且开启网络 ADB（`127.0.0.1:5555`）时，App 内置轻量 ADB 客户端（`service/LocalAdb.kt`）连接本机 adbd，经 `shell:` 通道执行 `dumpsys` 并解析；
- 首次连接需在车机屏幕授权"允许网络调试"（RSA 密钥持久化在 App 私有目录 `adbkey.p8`）；
- 无 root/ADB 环境下无法读取车况——车机未暴露 `android.car.*` SDK、ContentProvider 或 AIDL 属性接口。

> 前置条件：车机开启网络 ADB（`service.adb.tcp.port=5555`）。
> 本项目 App 启动后会通过 `service/AdbBootstrap.kt` 自动尝试开启（setprop 序列 → su 兜底 →
> 强制停启 adbd），并在连通后通过 ADB shell 为自身授予 AppOps / 运行时权限；
> 若车机 SELinux 不允许普通 App 写该属性且无可用 su，则需先手动开启网络 ADB。

读取命令：

```
dumpsys car_service --hal | sed -n '/All Events/,/Property handlers/p'
```

事件正则：

```
Property:(0x[属性ID]),status:N,timestamp:T,zone:0xZ,floatValues:[...],int32Values:[...]
```

轮询周期：本项目每秒刷新一次。

## 2. Vehicle HAL 属性事件格式

`dumpsys car_service --hal` 的 `All Events` 段落中，每条事件形如：

```
Property:0x<属性ID>,status:N,timestamp:T,zone:0xZ,floatValues:[...],int32Values:[...]
```

- `属性ID`：Vehicle Property ID（32 位整数，十六进制）
- `floatValues`：浮点值数组（车速等）
- `int32Values`：整型值数组（档位、转向灯等枚举）

解析正则是本项目的 `VehicleSignal.EVENT_PATTERN`，兼容 `Property:(0x...)` 与 `Property:0x...` 两种输出。

## 3. 关心的属性 ID（Vehicle Property ID）

该车机需关注的 Vehicle Property ID 如下（本项目取其中四项）：

| 属性 ID | 含义 | 取值所在数组 | 数值映射 |
|---|---|---|---|
| `0x21400201` | `P_GEAR` 档位 | `int32Values[0]` | 0 -- / 1 EP / 2 P / 3 R / 4 N / 5 D |
| `0x25400205` / `0x28400208` | `P_SPEED` 车速 | `floatValues[0]` | × 0.1 = km/h |
| `0x21400002` / `0x214004BA` | `P_TURN` 转向灯 | `int32Values[0]` | 0 关 / 1 左 / 2 右 / 3 双闪 |

> **前缀兼容**：车机 vendor 属性高字节为 `0x21/0x25/0x28`，本项目按「低 24 位」匹配，兼容不同前缀。
> 只接受 `status: 0` 的有效事件（过滤历史/过期值）。

### 3.1 档位数值映射

Android 标准 `GEAR_SELECTION` 为 1=N/2=R/3=D/4=P，但**上汽 zone 车机使用 vendor 自定义枚举**，以车机实测值为准：

| 数值 | 档位 | 本项目枚举 |
|---|---|---|
| 0 | `--`（未定义） | UNKNOWN |
| 1 | `EP`（扩展/工程档） | UNKNOWN |
| 2 | P（驻车） | P |
| 3 | R（倒车） | R |
| 4 | N（空档） | N |
| 5 | D（前进） | D |

> **重要**：D=5、R=3、N=4、P=2 与 AOSP 标准值不同（D/R 恰好错位），
> 以车机实测值为准。`VehicleSignal.mapGear()` 已按此映射实现。
>
> **实机抓取已确认**（P / R / N 三次抓包）：`0x21400201` 的 `int32Values[0]`
> 分别为 `2 / 3 / 4`，车速 `0x25400205` 为 `int32Values[0]`（静止为 0）。
> 档位属性在 `dumpsys car_service`（不带 `--hal`）的 `**All Events**` 段中可见；
> 带 `--hal` 的转储也包含该属性，但事件段格式一致，App 默认用不带参数的命令。

可用如下命令核对车机实际上报的档位属性与数值：

```bash
adb shell "dumpsys car_service | sed -n '/All Events/,/Property handlers/p'" | grep -i "0201\|0205\|0002"
```

### 3.2 转向灯数值映射

车机转向灯上报的字符串标识：

```
"<<< 左转" / "右转 >>>" / "双闪" / "< 左转" / "右转 >"
```

标准 `TURN_SIGNAL_STATE`：0 关 / 1 左 / 2 右 / 3 双闪。

## 4. 本项目实现

- `app/src/main/java/com/mg4/camera/service/LocalAdb.kt`
  - 轻量 ADB 协议客户端：连 `127.0.0.1:5555`，A_CNXN/A_AUTH(RSA)/A_OPEN(shell:)/A_WRTE
  - RSA 私钥持久化在 App 私有目录 `adbkey.p8`，首次连接需车机授权"允许网络调试"
- `app/src/main/java/com/mg4/camera/service/VehicleSignal.kt`
  - 经 ADB shell 执行 `dumpsys car_service`，截取 `All Events` 段（ADB 不可用时退回本地 exec）；
    轮询在独立后台线程执行（主线程做 ADB socket 会抛 `NetworkOnMainThreadException`，
    曾被诊断面板捕获，是档位始终 UNKNOWN 的主因）；通道就绪时每秒轮询，
    等待调试授权时降为每 10 秒一次，避免反复弹授权框
  - 回 P 档时同步取消已排队的延时开录任务，避免切回 P 档后误开录
  - 正则解析 `Property:` 事件（只取 status=0），更新档位 / 车速 / 转向灯
  - 档位变化时通过 `GearListener` 回调主线程
  - `lastRaw` / `lastEventDump` 供设置面板「诊断与授权」实时显示
- `MainActivity` 注册 `GearListener`，档位变化按三个**彼此独立**的开关处理：
  - **非 P 档自动开始录制**（默认关）：R / N / D 等所有已识别的非驻车档位均触发，
    延时 3 秒自动开录（绕过"启动自动录制"开关）；
  - **P 档自动停止录制**（默认关）：挂回 P 档时停止当前录制，与上一项互不依赖；
  - **启用前摄**（默认关）：行驶档通过 ADB `am force-stop com.zone.service.dvr`
    结束原厂进程释放前摄（不 disable，保证下次上电正常），回 P 档 `am startservice`
    主动拉起原厂服务。
- 自动录制（启动自录 / 档位触发 / 进程恢复）均等待 `AdbBootstrap` 权限写入完成后再执行。
- 触发录制沿用「延时 3 秒自动开录」机制，避开摄像头就绪前的硬件负载高峰。

## 5. 相关系统能力对照

| 系统能力 | 作用 | 本项目对应 |
|---|---|---|
| `BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `MY_PACKAGE_REPLACED` 广播 | 开机自启 | 已实现 `service/BootReceiver.kt` |
| 前台服务（foregroundServiceType=camera） | 后台录制保活 | 已实现 |
| `SYSTEM_ALERT_WINDOW` 权限 | 导航栏常驻相机图标 | 已实现 `service/FloatingCameraIcon.kt`（顶部导航栏常驻，录制中镜头红点闪烁，点击回 App），由 `AdbBootstrap` 经 ADB 自动授予 |
| 网络 ADB 自引导 + AppOps 自授权 | 后台保活 / 悬浮窗 / 文件写入 | 已实现 `service/AdbBootstrap.kt`（ADB 已连通时不重启 adbd、权限齐全时跳过重复授权）；车机要求人工确认时最长等待 2 分钟并自动重试；支持导入已授权 ADB 私钥。**必须声明 `android.permission.INTERNET`**，否则 socket 创建即抛 `EPERM`，所有 ADB 通道功能失效 |
| 档位驱动的原厂 DVR 进程交接 | 启用前摄 | 已实现 `service/FactoryDvr.kt`（行驶档 force-stop，P 档 startservice） |
| 无障碍服务（AccessibilityService） | 后台进程优先级 | 已实现 `service/Mg4AccessibilityService.kt`，由 ADB 写入 `enabled_accessibility_services` / `accessibility_enabled` 自授权；诊断页显示启用与连接状态 |
| 应用权限管理 | 管理其他应用权限 | 已实现 `permissions/PermissionsActivity.kt`（应用列表 + `dumpsys package` / `appops get` 读取，`pm grant/revoke` / `appops set` 修改） |

## 6. 实机验证建议

```bash
# 1. 核对车机实际档位属性 ID 与数值
adb shell "dumpsys car_service | sed -n '/All Events/,/Property handlers/p'" | grep -iE "0201|0205|0002|04ba"

# 2. 观察 ADB 引导 / 授权终态与本项目解析结果（logcat）
adb logcat -s MG4AdbBoot MG4LocalAdb MG4Vehicle

# 2b. 不开 logcat 时，可在 App 设置 →「诊断与授权」直接看通道、授权、AppOps 与档位状态

# 3. 测试：设置中开启"非 P 档自动开始录制" → 挂 D/R/N 档 → 应延时 3 秒自动开录；
#    开启"P 档自动停止录制"后挂回 P 档 → 自动停止（两项互不影响）
# 4. 测试"启用前摄"：挂行驶档后原厂 com.zone.service.dvr 进程应消失，
#    挂回 P 档后应重新出现
```
