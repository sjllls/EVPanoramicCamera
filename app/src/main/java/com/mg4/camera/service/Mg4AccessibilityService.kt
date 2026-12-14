package com.mg4.camera.service

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.mg4.camera.camera.RecordingHub

/**
 * 无障碍服务：由系统长期绑定，既是进程优先级的"锚"，也是录制的最后一道看门狗。
 *
 * 为什么它能保活：AccessibilityService 由系统进程绑定持有，进程 oom_adj 被压到
 * 系统服务级（通常 100 以下），等级高于"可见窗口"（悬浮窗 ≈ PERCEPTIBLE/200），
 * 更高于普通前台服务。所以录制进程挂上它以后，LMK 基本不会挑它开刀。
 *
 * 为什么还需要看门狗：无障碍服务救得了"进程不被杀"，救不了"录制会话丢了"
 * （进程被 ROM 强杀后粘性重启、Activity 被回收重建、相机热插拔等）。这里每 5 秒
 * 巡检一次——只要 [RecordingService.running] 表示"应该在录制"，而
 * [RecordingHub.isRecording] 已经是 false，就当场后台补录，不需要用户进 App。
 *
 * 服务不读取任何窗口内容、不执行自动点击，仅在连接时记录状态；
 * 授权通过 ADB shell 写入系统安全设置完成（见 AdbBootstrap.Perm.ACCESSIBILITY），
 * 诊断面板显示是否真正启用。
 */
class Mg4AccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var connected: Boolean = false
            private set

        /** 看门狗巡检间隔（毫秒）：录制丢失后最多这么久补上 */
        private const val WATCHDOG_INTERVAL_MS = 5_000L
    }

    private val handler = Handler(Looper.getMainLooper())

    private val watchdog = object : Runnable {
        override fun run() {
            try {
                if (RecordingService.running && !RecordingHub.isRecording) {
                    RecordingHub.resumeIfLost(this@Mg4AccessibilityService)
                }
                // 悬浮图标自愈：部分车机 ROM 在重启 SystemUI / 上电后会清掉已 addView 的
                // overlay 窗口，而 App 收不到任何回调，表现为"后台一直没有图标"。
                // 只要当前不在前台、权限在、图标又不在，就补一次（show 幂等）。
                if (!AppForeground.isForeground && !FloatingCameraIcon.isShowing()) {
                    FloatingCameraIcon.refresh(this@Mg4AccessibilityService)
                }
            } catch (e: Exception) {
                android.util.Log.w("MG4A11y", "watchdog 异常: ${e.message}")
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        android.util.Log.i("MG4A11y", "accessibility service connected，启动录制看门狗")
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不处理任何事件，仅保持系统绑定
    }

    override fun onInterrupt() {
        android.util.Log.w("MG4A11y", "accessibility service interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        android.util.Log.w("MG4A11y", "accessibility service unbind（系统解绑，等待重连）")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        handler.removeCallbacks(watchdog)
        super.onDestroy()
    }
}
