package com.mg4.camera.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * 车机信号读取（基于上汽 zone 车机 Android Automotive Vehicle HAL）。
 *
 * 上汽 zone 车机基于 Android Automotive（Vehicle HAL），车况信号可通过
 *   dumpsys car_service --hal
 * 的 "All Events" 段读取，无需任何权限或系统签名（dumpsys 为公开调试命令）。
 * 每条事件格式：
 *   Property:0x<ID>,status:N,timestamp:T,zone:0xZ,floatValues:[..],int32Values:[..]
 *
 * 本类只关心档位（GEAR_SELECTION 0x11400366）用于档位自动化，
 * 同时解析车速、转向灯、灯光供将来扩展。
 *
 * 标准 Vehicle Property ID（.)：
 * - 0x11400366 GEAR_SELECTION   档位：vendor 值 2=P/3=R/4=N/5=D（见 mapGear）
 * - 0x11400364 CURRENT_GEAR     当前档位
 * - 0x11400201 SPEED            车速 m/s
 * - 0x114004BA TURN_SIGNAL_STATE 转向灯：0 关/1 左/2 右/3 双闪
 * 注：车机 vendor 属性编号高字节为 0x21/0x25/0x28（如 0x21400201），
 *     故用"低 24 位匹配"兼容不同前缀。
 *
 * 车机实际属性 ID（P_xxx 硬编码值）：
 * - 0x21400201 P_GEAR    档位 int32Values[0]：0 -- / 1 EP / 2 P / 3 R / 4 N / 5 D
 * - 0x25400205 P_SPEED   车速 floatValues[0] × 0.1 = km/h（备选 0x28400208）
 * - 0x21400002 P_TURN    转向 int32Values[0]：1 左 / 2 右 / 3 双闪（备选 0x214004BA）
 *
 * 注意：dumpsys car_service 属 shell 权限命令，普通 App 进程直接执行会失败；
 * 需车机 adbd 以 root 运行并经 ADB(127.0.0.1:5555) shell 通道执行（见文档）。
 */
object VehicleSignal {

    /** 档位回调接口 */
    interface GearListener {
        /** @param gear 档位枚举：P/R/N/D/UNKNOWN */
        fun onGear(gear: Gear)
    }

    enum class Gear { P, R, N, D, UNKNOWN }

    private const val TAG = "MG4Vehicle"

    // 车机 VHAL 属性 ID：真实 ID 形如 0x21400201 / 0x25400205，
    // 前缀 (0x21/0x25/0x28) + 0x40 + 16 位属性码。
    // 注意：必须取【低 16 位】匹配；此前取低 24 位(0x400201)与 mask(0x00201)
    // 永不相等，导致档位/车速/转向信号即使在 ADB 正常时也全部解析失败。
    private val P_GEAR_MASK = 0x0201    // 0x21400201
    private val P_SPEED_MASK = 0x0205   // 0x25400205
    private val P_SPEED_ALT_MASK = 0x0208 // 0x28400208
    private val P_TURN_MASK = 0x0002    // 0x21400002
    private val P_TURN_ALT_MASK = 0x04BA // 0x214004BA
    // 标准 GEAR_SELECTION / CURRENT_GEAR（vendor 前缀版）仅用于诊断记录
    private val GEAR_SELECTION = 0x0366 // 0x11400366 / 0x21400366
    private val CURRENT_GEAR = 0x0364   // 0x11400364 / 0x21400364

    // 事件正则：兼容 Property:(0x...) 与 Property:0x... 两种 dumpsys 输出
    // group(2)=status（只接受 0，即有效事件），group(3)=floatValues，group(4)=int32Values
    private val EVENT_PATTERN: Pattern = Pattern.compile(
        "Property:\\s*(?:\\()?0x([0-9A-Fa-f]+)\\)?," +
                "status:\\s*(\\d+)," +
                "timestamp:\\s*\\d+," +
                "zone:\\s*0x[0-9A-Fa-f]+," +
                "floatValues:\\s*\\[([^\\]]*)\\]," +
                "int32Values:\\s*\\[([^\\]]*)\\]"
    )

    // 轮询必须在后台线程执行：readDump() 经 ADB socket 读取车机信号，
    // 在主线程调用会抛 NetworkOnMainThreadException，导致档位永远 UNKNOWN。
    private val pollThread = android.os.HandlerThread("mg4-vehicle-poll").apply { start() }
    private val pollHandler = Handler(pollThread.looper)
    /** 仅用于把档位回调切回主线程（调用方要操作 UI / 录制） */
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollTask: Runnable? = null
    private var polling = false

    private val listeners = java.util.Collections.synchronizedList(
        mutableListOf<GearListener>()
    )

    @Volatile
    var lastGear: Gear = Gear.UNKNOWN
        private set

    @Volatile
    var lastSpeed: Float = 0f
        private set

    @Volatile
    var lastTurn: Int = 0
        private set

    /** 供调试：最近一次解析到的原始信号文本 */
    @Volatile
    var lastRaw: String = ""
        private set

    /** 供实机诊断：最近一次 All Events 里出现的全部属性 ID 与值（截断） */
    @Volatile
    var lastEventDump: String = ""
        private set

    fun addListener(l: GearListener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: GearListener) {
        listeners.remove(l)
    }

    private var appContext: Context? = null

    /** 开始轮询车机信号（周期 1 秒） */
    @Synchronized
    fun start(ctx: Context) {
        appContext = ctx.applicationContext
        // 准备 ADB RSA 密钥（持久化在 App 私有目录，首次连接需车机授权）
        LocalAdb.init(ctx)
        if (polling) return
        polling = true
        val task = object : Runnable {
            override fun run() {
                pollOnce()
                // 等待车机调试授权时不要每秒握手，否则会反复弹出授权框
                val delay = when {
                    LocalAdb.authorizationPending -> 10000L
                    !AdbBootstrap.adbReady -> 5000L
                    else -> 1000L
                }
                pollHandler.postDelayed(this, delay)
            }
        }
        pollTask = task
        pollHandler.post(task)
    }

    @Synchronized
    fun stop() {
        polling = false
        pollTask?.let { pollHandler.removeCallbacks(it) }
        pollTask = null
    }

    private var diagTick = 0

    private fun pollOnce() {
        try {
            val text = readDump()
            if (text.isEmpty()) {
                maybeLogDiag("empty dumpsys; adbErr=${LocalAdb.lastError}")
                return
            }
            parse(text)
            maybeLogDiag("parsed: $lastRaw")
        } catch (e: Exception) {
            maybeLogDiag("poll failed: ${e.message}; adbErr=${LocalAdb.lastError}")
            android.util.Log.w(TAG, "poll failed: ${e.message}")
        }
    }

    /** 每 10 秒输出一次诊断（logcat -s MG4Vehicle 可见），便于实机排查 */
    private fun maybeLogDiag(msg: String) {
        if (++diagTick % 10 != 1) return
        android.util.Log.i(TAG, "DIAG $msg | boot=${AdbBootstrap.lastStatus} " +
                "adbReady=${AdbBootstrap.adbReady} events=[${lastEventDump.take(500)}]")
    }

    /** 执行 dumpsys car_service --hal，截取 All Events 段 */
    private fun readDump(): String {
        // 优先走 ADB 通道（车机 adbd root），失败则退回本地 exec（部分车机 App 有权限）
        val ctx = appContext
        var raw: String? = null
        if (ctx != null) {
            try {
                // dumpsys car_service 全量输出可达数百 KB，经 ADB 通道传输需更长超时。
                // 实测车机的 `dumpsys car_service`（不带 --hal）即包含 **All Events** 段，
                // 故直接用该命令；若某些版本 --hal 才有数据，再退回带参形式。
                var out = LocalAdb.shell(
                    "dumpsys car_service | sed -n '/All Events/,/Property handlers/p'", 10000
                )
                if (!out.contains("Property")) {
                    out = LocalAdb.shell(
                        "dumpsys car_service --hal | sed -n '/All Events/,/Property handlers/p'", 10000
                    )
                }
                if (out.contains("Property")) raw = out
            } catch (e: Exception) {
                android.util.Log.d(TAG, "adb shell failed, fallback to exec: ${e.message}")
            }
        }
        if (raw == null) {
            val proc = Runtime.getRuntime().exec(
                arrayOf("sh", "-c", "dumpsys car_service --hal 2>/dev/null || dumpsys car_service")
            )
            raw = StringBuilder().apply {
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    var inEvents = false
                    lines.forEach { line ->
                        when {
                            line.contains("All Events") -> inEvents = true
                            line.contains("Property handlers") -> inEvents = false
                            inEvents -> append(line).append('\n')
                        }
                    }
                }
            }.toString()
            proc.destroy()
        }
        return raw
    }

    /** 解析事件文本，更新档位/车速/转向灯，并通知档位变化 */
    private fun parse(text: String) {
        var gear: Gear? = null
        var speed: Float? = null
        var turn: Int? = null
        val eventDump = StringBuilder()
        val m = EVENT_PATTERN.matcher(text)
        while (m.find()) {
            // 只接受 status=0 的有效事件（VHAL 历史事件中 status≠0 为无效/过期）
            if (m.group(2) != "0") continue
            val id = try { Integer.parseInt(m.group(1), 16) } catch (_: Exception) { continue }
            val code = id and 0x0000FFFF // 低 16 位属性码
            if (eventDump.length < 2000) {
                eventDump.append(String.format(java.util.Locale.US, "0x%08X", id))
                    .append(" int=[").append(m.group(4)).append("] float=[")
                    .append(m.group(3)).append("]\n")
            }
            when (code) {
                P_GEAR_MASK -> {
                    val ints = m.group(4).split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val raw = ints.firstOrNull()?.toIntOrNull()
                    gear = mapGear(raw)
                }
                P_SPEED_MASK, P_SPEED_ALT_MASK -> {
                    val floats = m.group(3).split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    // VHAL 原始值单位 0.1 km/h，×0.1 得 km/h
                    speed = floats.firstOrNull()?.toFloatOrNull()?.times(0.1f)
                }
                P_TURN_MASK, P_TURN_ALT_MASK -> {
                    val ints = m.group(4).split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    turn = ints.firstOrNull()?.toIntOrNull()
                }
            }
        }
        lastEventDump = eventDump.toString()
        lastRaw = "gear=$gear speed=$speed turn=$turn"
        var changed = false
        if (gear != null && gear != lastGear) {
            lastGear = gear
            changed = true
        }
        if (speed != null) lastSpeed = speed
        if (turn != null) lastTurn = turn
        if (changed) {
            android.util.Log.i(TAG, "gear changed -> $gear")
            // 回调切主线程，调用方要操作 UI/录制
            mainHandler.post {
                listeners.toList().forEach { it.onGear(lastGear) }
            }
        }
    }

    /**
     * 档位数值映射 —— 上汽 zone 车机 vendor 枚举（实测值，非 AOSP 标准）：
     *   0:--  1:EP  2:P  3:R  4:N  5:D
     * 上汽 zone 车机 vendor 枚举与 AOSP GEAR_SELECTION（1=N/2=R/3=D/4=P）不同，
     * 以实测车机值为准：D=5、R=3、N=4、P=2。
     * 1=EP 为工程/驻车扩展档，按 UNKNOWN 处理。
     */
    private fun mapGear(raw: Int?): Gear = when (raw) {
        5 -> Gear.D
        3 -> Gear.R
        4 -> Gear.N
        2 -> Gear.P
        else -> Gear.UNKNOWN
    }
}
