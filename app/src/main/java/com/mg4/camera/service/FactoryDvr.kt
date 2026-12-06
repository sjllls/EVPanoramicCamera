package com.mg4.camera.service

import java.util.concurrent.Executors

/**
 * 原厂行车影像服务进程控制。
 *
 * "启用前摄"开关打开后：
 * - 车辆离开 P 档（进入 R/N/D 等行驶档）时，通过 ADB 执行 force-stop
 *   结束原厂进程以释放前摄；只结束进程，不 disable 包，保证下次上电仍能正常启动。
 * - 车辆回到 P 档时，主动拉起原厂服务，恢复其驻车哨兵 / 前视能力。
 *
 * 档位回调运行在主线程，而 ADB shell 是网络操作（主线程会抛
 * NetworkOnMainThreadException），因此所有命令都投递到单线程池执行。
 */
object FactoryDvr {

    private const val TAG = "MG4FactoryDvr"
    private const val PKG = "com.zone.service.dvr"
    private const val SERVICE = "$PKG/.DvrService"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4-factory-dvr").apply { isDaemon = true }
    }

    /** 进程是否由本模块结束（只在本会话内用于避免重复操作） */
    @Volatile
    private var stoppedByUs = false

    /** 车辆当前是否处于行驶档（由 MainActivity 的档位回调维护） */
    @Volatile
    private var driving = false

    /**
     * 档位变化入口，由 MainActivity 在每次档位回调（主线程）时调用。
     * @param nonP 当前是否为非 P 档
     * @param enabled 用户是否开启"启用前摄"
     */
    fun onGear(nonP: Boolean, enabled: Boolean) {
        val changed = driving != nonP
        driving = nonP
        if (!enabled || !AdbBootstrap.adbReady || !changed) return
        executor.execute { if (nonP) stop() else wake() }
    }

    /** 权限准备完成 / 设置变更后补做一次，保证当前档位状态与开关一致 */
    fun resync(enabled: Boolean) {
        if (!AdbBootstrap.adbReady) return
        executor.execute {
            if (!enabled) {
                if (stoppedByUs) wake()
                return@execute
            }
            if (driving) stop() else if (stoppedByUs) wake()
        }
    }

    private fun stop() {
        try {
            val out = AdbBootstrap.shell("am force-stop $PKG")
            stoppedByUs = !out.contains("Error", true) && !out.contains("Exception", true)
            android.util.Log.i(TAG, "force-stop $PKG: ${out.take(80)}")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "force-stop failed: ${e.message}")
        }
    }

    private fun wake() {
        try {
            var out = AdbBootstrap.shell("am startservice --user 0 -n $SERVICE")
            // 部分 ROM 不允许从 shell 启动后台服务：退回 monkey 以 LAUNCHER 方式唤醒
            if (out.contains("Error", true) || out.contains("not found", true)) {
                out = AdbBootstrap.shell("monkey -p $PKG 1")
            }
            stoppedByUs = false
            android.util.Log.i(TAG, "wake $PKG: ${out.take(80)}")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "wake failed: ${e.message}")
        }
    }
}
