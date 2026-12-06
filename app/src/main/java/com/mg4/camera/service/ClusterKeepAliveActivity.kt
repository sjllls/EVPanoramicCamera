package com.mg4.camera.service

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.View

/**
 * 副屏保活 Activity —— 针对"zone"平台厂商 FwManager 的 inactive-kill 查杀。
 *
 * 日志证据（2026-11-11 实测）：
 *   ResControllerService|FwManager: findTopTask() ... displayId=1 topRunningTask=com.zone.hmi.navi
 *   ResControllerService|FwManager: getInactiveProcessAboveTime
 *       recentAppArrayList=[com.desay.xadb, com.mg4.camera]
 *       topAppProcessArrayList=[com.zone.hmi.launcher, com.zone.hmi.navi]
 *   ResControllerService|FwManager: removeTask packageName=com.mg4.camera taskId=703 reason=inactive-kill
 *
 * 规律：该服务按"每块屏幕的 top task"豁免进程，不持有任何屏幕 top task
 * 的 App 一律进入 inactive 名单超时杀掉——前台服务 / Presentation / WakeLock
 * 都无效（按 task 列表杀，与 oom_adj 无关）。
 *
 * 对策：把本 Activity 启动到空闲副屏（本机 Display 2 为 2560x1440 HDMI，
 * mHasContent=false 完全空闲；displayId 大者先试），进程随即持有
 * "副屏 top task"，进入 topAppProcessArrayList 豁免名单，规避查杀。
 * Activity 透明无内容，对副屏原 UI 无干扰；调试模式显示红点闪烁。
 */
class ClusterKeepAliveActivity : Activity() {

    companion object {
        private const val TAG = "MG4KeepAlive"

        @Volatile
        private var instance: ClusterKeepAliveActivity? = null

        /**
         * 启动副屏保活 Activity。必须在 App 处于前台时调用
         * （如开始录制时），后台启动会被 ROM 拦截。
         * @return 是否成功在某块副屏上启动
         */
        fun start(ctx: Context): Boolean {
            if (instance != null) return true
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            // displayId 大者先试：本机 Display 2（2560x1440）空闲无内容，
            // Display 1（1280x768）是仪表盘（navi 占用），尽量不打扰
            val displays = dm.displays
                .filter { it.displayId != Display.DEFAULT_DISPLAY }
                .sortedByDescending { it.displayId }
            for (d in displays) {
                try {
                    val opts = ActivityOptions.makeBasic().setLaunchDisplayId(d.displayId)
                    ctx.startActivity(
                        Intent(ctx, ClusterKeepAliveActivity::class.java)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            ),
                        opts.toBundle()
                    )
                    android.util.Log.i(
                        TAG, "cluster keep-alive activity launched on display ${d.displayId}"
                    )
                    return true
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "launch on display ${d.displayId} failed: ${e.message}")
                }
            }
            android.util.Log.w(TAG, "no display accepted cluster keep-alive activity")
            return false
        }

        /** 停止录制时结束副屏保活 Activity */
        fun stop() {
            try {
                instance?.finish()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "stop cluster activity failed: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        // 调试模式：副屏显示红色呼吸闪烁点，肉眼确认本 Activity 存活
        val debug = com.mg4.camera.Prefs.debugBlink(this)
        val content: View = KeepAliveOverlay.createContentView(this, debug)
        setContentView(content)
        android.util.Log.i(TAG, "cluster keep-alive activity created (display=$display, debug=$debug)")
    }

    override fun onDestroy() {
        if (instance == this) instance = null

        super.onDestroy()
    }
}
