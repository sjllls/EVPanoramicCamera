package com.mg4.camera.service

import android.app.AppOpsManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * 启动引导：自动开启网络 ADB（127.0.0.1:5555），随后通过 ADB shell 为本应用
 * 授予后台保活 / 悬浮窗 / 文件写入 / 相机等 AppOps 与运行时权限。
 *
 * 幂等原则：
 * 1. ADB 已在监听（ping 成功）时不执行任何 setprop / adbd 重启，避免断联；
 * 2. 所需权限已全部具备时跳过重复授权（每条 ADB 命令都要重新 RSA 握手，
 *    无条件全量授权会产生十几次无谓握手并拖慢启动）；
 * 3. 只补齐缺失的权限项。
 *
 * 权限写入完成（或整体超时）后才回调 onReady，调用方据此延迟自动录制，
 * 避免"录像已经开始但悬浮窗/后台权限尚未生效"导致的早期被杀或写盘失败。
 */
object AdbBootstrap {

    private const val TAG = "MG4AdbBoot"
    private const val PORT = 5555
    /** 无障碍服务组件（通过 ADB 写入安全设置完成自授权） */
    private const val ACCESSIBILITY_SERVICE =
        "com.mg4.camera/com.mg4.camera.service.Mg4AccessibilityService"

    // 每条命令都要重新握手（RSA），首次 pm grant/appops 也需要时间，超时过短会误判失败
    private const val GRANT_TIMEOUT_MS = 6000

    interface Callback {
        /** @param adbReady ADB 通道是否真正可用（false 表示已超时放行，录制不再等待） */
        fun onReady(adbReady: Boolean)
    }

    private val callbacks = java.util.Collections.synchronizedList(mutableListOf<Callback>())
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 权限写入是否已经结束（成功/失败/超时均视为 ready） */
    @Volatile
    var ready: Boolean = false
        private set

    /** ADB 通道是否可用 */
    @Volatile
    var adbReady: Boolean = false
        private set

    /** 最近一次状态描述（便于诊断，不落盘） */
    @Volatile
    var lastStatus: String = "未启动"
        private set

    /** 无障碍服务自授权结果（诊断面板显示） */
    @Volatile
    var accessibilityStatus: String = "未检查"
        private set

    private var started = false
    private var generation = 0

    @Synchronized
    fun initialize(context: Context) {
        if (started) return
        started = true
        val gen = ++generation
        val ctx = context.applicationContext
        LocalAdb.init(ctx)
        android.util.Log.i(TAG, "bootstrap start, pkg=${ctx.packageName}")
        Thread({
            try {
                run(ctx, gen)
            } catch (e: Throwable) {
                if (gen != generation) return@Thread
                lastStatus = "引导异常: ${e.message}"
                android.util.Log.e(TAG, "bootstrap failed: ${e.message}")
            } finally {
                if (gen != generation) return@Thread
                ready = true
                // 用户常用 *:E 抓日志，这里固定输出一条 E 级终态，便于直接确认授权结果
                val overlay = try { Settings.canDrawOverlays(ctx) } catch (_: Exception) { false }
                android.util.Log.e(
                    TAG, "FINAL | $lastStatus | adbReady=$adbReady | authPending=" +
                            "${LocalAdb.authorizationPending} | overlay=$overlay | " +
                            "handshakes=${LocalAdb.handshakeCount} | adbErr=${LocalAdb.lastError} | " +
                            "a11y=$accessibilityStatus"
                )
                mainHandler.post {
                    callbacks.toList().forEach { it.onReady(adbReady) }
                    callbacks.clear()
                }
            }
        }, "mg4-adb-bootstrap").start()
    }

    /** 重新执行引导（导入密钥 / 车机点了授权之后调用） */
    @Synchronized
    fun retry(context: Context) {
        started = false
        ready = false
        adbReady = false
        lastStatus = "重新尝试授权"
        initialize(context)
    }

    fun addCallback(cb: Callback) {
        if (ready) {
            mainHandler.post { cb.onReady(adbReady) }
        } else {
            callbacks.add(cb)
        }
    }

    fun removeCallback(cb: Callback) {
        callbacks.remove(cb)
    }

    /** 供即时命令使用（必须在后台线程调用；网络操作禁止在主线程执行） */
    fun shell(command: String, timeoutMs: Int = GRANT_TIMEOUT_MS): String =
        LocalAdb.shell(command, timeoutMs)

    private fun run(ctx: Context, gen: Int) {
        // 1. ADB 已在监听：直接复用，绝不重启 adbd（重启会断掉 PC 与车机的连接）
        val alreadyOn = LocalAdb.ping()
        if (alreadyOn) {
            adbReady = true
            android.util.Log.i(TAG, "network adb already listening, reuse without restart")
        }

        if (gen != generation) return

        // 2. 未监听：先看端口属性。端口已经是 5555 时不再 setprop / 停启服务，
        //    这种情况多半是 ADB 密钥未获车机确认，等待用户点"允许"即可。
        if (!alreadyOn) {
            val port = currentPort()
            if (port == PORT) {
                lastStatus = "网络 ADB 已配置但未连通，等待调试授权"
                android.util.Log.i(TAG, "port=5555 set but adb not reachable, wait for auth")
            } else {
                lastStatus = "尝试开启网络 ADB"
                android.util.Log.i(TAG, "network adb not configured, enabling...")
                enableNetworkAdb()
            }
        }

        // adbd 要求人工确认时，给车机屏幕留一段时间让用户点“允许”，
        // 期间周期性重试；用户点完即可自动继续，无需重启 App。
        if (!adbReady && LocalAdb.authorizationPending) {
            for (i in 1..24) {
                if (gen != generation) return
                lastStatus = "等待车机确认调试授权（$i/24，请在屏幕点“允许”）"
                android.util.Log.i(TAG, lastStatus)
                Thread.sleep(5000)
                if (LocalAdb.ping()) {
                    adbReady = true
                    break
                }
            }
        }
        if (gen != generation) return

        if (!adbReady) {
            lastStatus = if (LocalAdb.authorizationPending)
                "ADB 授权被拒（车机未点允许），已放行录制"
            else "网络 ADB 不可用（已放行录制）"
            android.util.Log.w(TAG, lastStatus)
            accessibilityStatus = if (accessibilityEnabled(ctx)) "已启用（系统设置）" else "未启用（ADB 不可用）"
            return
        }

        // 3. 权限幂等：全部具备则跳过，否则只补缺失项
        val missing = missingPermissions(ctx)
        if (missing.isEmpty()) {
            lastStatus = "ADB 就绪，权限已具备（跳过重复授权）"
            accessibilityStatus = accessibilityState(ctx)
            android.util.Log.i(TAG, lastStatus)
        } else {
            lastStatus = "补齐 ${missing.size} 项权限"
            val applied = grantPermissions(ctx, missing)
            val overlay = try { Settings.canDrawOverlays(ctx) } catch (_: Exception) { false }
            accessibilityStatus = accessibilityState(ctx)
            lastStatus = "ADB 就绪，权限 $applied/${missing.size}，悬浮窗=${if (overlay) "已授权" else "未授权"}，" +
                    "无障碍=${accessibilityStatus}"
            android.util.Log.i(TAG, lastStatus)
        }
    }

    /**
     * 开启网络 ADB：依次尝试普通身份 setprop → root su 重试 → 强制停启 adbd。
     * 仅在端口属性 ≠ 5555 时调用，避免对已运行的 adbd 造成断联。
     */
    private fun enableNetworkAdb() {
        // 1. 普通身份：借 sh -c 执行 setprop（车机若放行该属性写权限即成功）
        runPropSequence(asRoot = false)
        if (waitAdb(1200)) {
            reportSuccess("setprop")
            return
        }

        // 2. 端口没写进去：换 su 提权重试同一套指令
        if (currentPort() != PORT) {
            runPropSequence(asRoot = true)
            if (waitAdb(1200)) {
                reportSuccess("su + setprop")
                return
            }
        }

        // 3. 端口已写入但 adbd 未监听：强制 stop/start
        if (currentPort() == PORT) {
            exec("setprop", "ctl.stop", "adbd")
            Thread.sleep(400)
            exec("setprop", "ctl.start", "adbd")
            if (waitAdb(2000)) {
                reportSuccess("ctl.stop/start adbd")
                return
            }
        }
        lastStatus = "网络 ADB 开启失败（属性或 su 不可用）"
    }

    private fun reportSuccess(method: String) {
        lastStatus = "网络 ADB 已开启（$method）"
        android.util.Log.i(TAG, lastStatus)
        adbReady = true
    }

    /** 车机无线 ADB 工具使用的完整命令序列 */
    private fun runPropSequence(asRoot: Boolean) {
        val commands = if (!asRoot) listOf(
            "setprop sys.usb.config none",
            "setprop service.adb.tcp.port $PORT",
            "setprop sys.usb.config adb",
            "setprop ctl.restart adbd"
        ) else listOf(
            "setprop sys.usb.config none",
            "setprop service.adb.tcp.port $PORT",
            "setprop sys.usb.config adb",
            "stop adbd",
            "start adbd"
        )
        val su = if (asRoot) resolveSu() ?: return else null
        for (cmd in commands) {
            val out = if (su == null) exec("sh", "-c", cmd) else exec(su, "-c", cmd)
            android.util.Log.d(TAG, "enable[$asRoot] $cmd -> ${out.take(80)}")
        }
    }

    /** 探测可用的 su（多路径，以 `id` 输出 uid=0 为准） */
    private fun resolveSu(): String? {
        for (candidate in arrayOf("su", "/magisk/.core/bin/su", "/system/sbin/su", "/debug_ramdisk/su")) {
            try {
                val out = exec(candidate, "-c", "id")
                if (out.contains("uid=0")) return candidate
            } catch (_: Throwable) {}
        }
        return null
    }

    /** 读取 service.adb.tcp.port（反射优先，失败退回 getprop） */
    private fun currentPort(): Int {
        val raw = try {
            val clazz = Class.forName("android.os.SystemProperties")
            val get = clazz.getDeclaredMethod("get", String::class.java, String::class.java)
            get.isAccessible = true
            get.invoke(null, "service.adb.tcp.port", "")?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }.ifEmpty { exec("getprop", "service.adb.tcp.port") }
        return raw.trim().toIntOrNull() ?: -1
    }

    private fun waitAdb(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        do {
            if (LocalAdb.ping()) {
                adbReady = true
                return true
            }
            Thread.sleep(250)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private fun exec(vararg command: String): String = try {
        val p = Runtime.getRuntime().exec(command)
        val out = BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() }
        p.waitFor(3, TimeUnit.SECONDS)
        out
    } catch (e: Exception) {
        android.util.Log.d(TAG, "exec ${command.firstOrNull()} failed: ${e.message}")
        ""
    }

    // -------------------------------------------------- 权限幂等检测

    /** 需要写 ADB 的权限命令集合（key 用于本地状态检查） */
    private enum class Perm {
        CAMERA, STORAGE_READ, STORAGE_WRITE,
        OP_RUN_BG, OP_RUN_ANY_BG, OP_ALERT, OP_WAKE_LOCK,
        OP_STORAGE_WRITE, OP_STORAGE_READ, OP_TOAST, OP_CAMERA,
        BATTERY_WHITELIST, ACCESSIBILITY
    }

    private fun opAllowed(opName: String): Boolean {
        val mgr = ctxAppOps ?: return false
        return try {
            val m = AppOpsManager::class.java.getDeclaredMethod("stringToOp", String::class.java)
            m.isAccessible = true
            val op = m.invoke(null, opName) as Int
            if (op < 0) return false
            val check = AppOpsManager::class.java.getDeclaredMethod(
                "checkOpNoThrow", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, String::class.java
            )
            check.isAccessible = true
            val mode = check.invoke(mgr, op, android.os.Process.myUid(), pkgName) as Int
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile
    private var ctxAppOps: AppOpsManager? = null
    @Volatile
    private var pkgName: String = "com.mg4.camera"

    private fun missingPermissions(ctx: Context): List<Perm> {
        ctxAppOps = ctx.getSystemService(AppOpsManager::class.java)
        pkgName = ctx.packageName
        val missing = ArrayList<Perm>()
        fun granted(perm: String) = android.content.pm.PackageManager.PERMISSION_GRANTED ==
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, perm)

        if (!granted(android.Manifest.permission.CAMERA)) missing += Perm.CAMERA
        if (!granted(android.Manifest.permission.READ_EXTERNAL_STORAGE)) missing += Perm.STORAGE_READ
        if (!granted(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) missing += Perm.STORAGE_WRITE
        if (!opAllowed("RUN_IN_BACKGROUND")) missing += Perm.OP_RUN_BG
        if (!opAllowed("RUN_ANY_IN_BACKGROUND")) missing += Perm.OP_RUN_ANY_BG
        // SYSTEM_ALERT_WINDOW 同时受运行时权限与 AppOps 控制：任一缺失都补写
        val saPermGranted = granted(android.Manifest.permission.SYSTEM_ALERT_WINDOW)
        if (!Settings.canDrawOverlays(ctx) || !saPermGranted) missing += Perm.OP_ALERT
        if (!opAllowed("WAKE_LOCK")) missing += Perm.OP_WAKE_LOCK
        if (!opAllowed("WRITE_EXTERNAL_STORAGE")) missing += Perm.OP_STORAGE_WRITE
        if (!opAllowed("READ_EXTERNAL_STORAGE")) missing += Perm.OP_STORAGE_READ
        if (!opAllowed("TOAST_WINDOW")) missing += Perm.OP_TOAST
        if (!opAllowed("CAMERA")) missing += Perm.OP_CAMERA
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isIgnoringBatteryOptimizations(ctx.packageName)) missing += Perm.BATTERY_WHITELIST
        if (!accessibilityEnabled(ctx)) missing += Perm.ACCESSIBILITY
        return missing
    }

    /** 无障碍服务是否已由系统启用（本地检查，不依赖 ADB） */
    private fun accessibilityEnabled(ctx: Context): Boolean = try {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        val on = Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        on == 1 && enabled.contains(ACCESSIBILITY_SERVICE, ignoreCase = true)
    } catch (_: Exception) {
        false
    }

    /** 供诊断面板显示的无障碍服务状态 */
    fun accessibilityState(ctx: Context): String = when {
        accessibilityEnabled(ctx) -> "已启用"
        !adbReady -> "未启用（ADB 不可用）"
        else -> "未启用"
    }

    /** 通过 ADB shell 为本应用补齐缺失权限（每个命令独立执行，个别 ROM 不支持的 op 不影响其余） */
    private fun grantPermissions(ctx: Context, missing: List<Perm>): Int {
        val pkg = ctx.packageName
        val commands = ArrayList<String>()
        for (p in missing) when (p) {
            Perm.CAMERA -> commands += "pm grant $pkg android.permission.CAMERA"
            Perm.STORAGE_READ -> commands += "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE"
            Perm.STORAGE_WRITE -> commands += "pm grant $pkg android.permission.WRITE_EXTERNAL_STORAGE"
            Perm.OP_RUN_BG -> commands += "appops set $pkg RUN_IN_BACKGROUND allow"
            Perm.OP_RUN_ANY_BG -> commands += "appops set $pkg RUN_ANY_IN_BACKGROUND allow"
            Perm.OP_ALERT -> {
                // 双写：pm grant 负责运行时权限，appops 负责ROM侧的显示上层开关
                commands += "pm grant $pkg android.permission.SYSTEM_ALERT_WINDOW"
                commands += "appops set $pkg SYSTEM_ALERT_WINDOW allow"
            }
            Perm.OP_WAKE_LOCK -> commands += "appops set $pkg WAKE_LOCK allow"
            Perm.OP_STORAGE_WRITE -> commands += "appops set $pkg WRITE_EXTERNAL_STORAGE allow"
            Perm.OP_STORAGE_READ -> commands += "appops set $pkg READ_EXTERNAL_STORAGE allow"
            Perm.OP_TOAST -> commands += "appops set $pkg TOAST_WINDOW allow"
            Perm.OP_CAMERA -> commands += "appops set $pkg CAMERA allow"
            Perm.BATTERY_WHITELIST -> commands += "dumpsys deviceidle whitelist +$pkg"
            Perm.ACCESSIBILITY -> {
                // 无障碍服务自授权：写入安全设置并启用（adb shell 具备 WRITE_SECURE_SETTINGS）
                commands += "settings put secure enabled_accessibility_services $ACCESSIBILITY_SERVICE"
                commands += "settings put secure accessibility_enabled 1"
            }
        }

        var ok = 0
        for (cmd in commands) {
            try {
                val out = LocalAdb.shell(cmd, GRANT_TIMEOUT_MS)
                val lower = out.lowercase()
                // 命令失败时 adbd 会通过 STDERR 返回文本，视为失败
                if (!lower.contains("error") && !lower.contains("unknown") &&
                    !lower.contains("denied") && !lower.contains("exception") &&
                    !lower.contains("bad") && !lower.contains("usage") &&
                    !lower.contains("not allowed")
                ) ok++
                android.util.Log.i(TAG, "grant [$ok] $cmd -> ${out.take(120)}")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "grant failed: $cmd -> ${e.message}")
            }
        }
        android.util.Log.i(TAG, "appops/permissions applied: $ok/${commands.size}")
        return ok
    }
}
