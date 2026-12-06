package com.mg4.camera.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mg4.camera.Prefs

/**
 * 开机自启接收器。
 *
 * 监听三个 action（覆盖正常开机与车机快速上电场景）：
 * - BOOT_COMPLETED：正常开机
 * - QUICKBOOT_POWERON：车机快速上电（部分厂商用此代替 BOOT_COMPLETED）
 * - MY_PACKAGE_REPLACED：App 升级重启后恢复自启
 *
 * 开关由设置面板"开机自启"控制（Prefs.autoBoot，默认关闭）。
 * 拉起 MainActivity 后，若同时开启"启动自动录制"，则延时自动开录。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        if (!Prefs.autoBoot(context)) return

        try {
            val i = Intent(context, com.mg4.camera.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            android.util.Log.i("MG4Boot", "auto-start on $action")
        } catch (e: Exception) {
            android.util.Log.w("MG4Boot", "auto-start failed: ${e.message}")
        }
    }
}
