package com.mg4.camera.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * 无障碍服务：由系统长期绑定，提升进程优先级，作为后台录制防杀的最后一层保障。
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
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        android.util.Log.i("MG4A11y", "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不处理任何事件，仅保持系统绑定
    }

    override fun onInterrupt() {
        android.util.Log.w("MG4A11y", "accessibility service interrupted")
    }

    override fun onDestroy() {
        connected = false
        super.onDestroy()
    }
}
