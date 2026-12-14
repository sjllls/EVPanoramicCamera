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
 * 副屏顶层任务 Activity —— 两个职责：
 *
 * ## 1. 规避 inactive-kill 查杀
 *
 * 日志证据（2026-11-11 实测）：
 * ```
 * ResControllerService|FwManager: findTopTask() ... displayId=1 topRunningTask=com.zone.hmi.navi
 * ResControllerService|FwManager: removeTask packageName=com.mg4.camera taskId=703 reason=inactive-kill
 * ```
 * 该服务按「每块屏幕的 top task」豁免进程，不持有任何屏幕 top task 的 App
 * 一律进入 inactive 名单超时杀掉——前台服务 / Presentation / WakeLock 都无效。
 *
 * ## 2. 让副屏脱离百度地图
 *
 * 禁用 `com.zone.hmi.navi_v` 后，副屏（Display 1）原本由 navi 的
 * `DashBoardActivity` 持有 top task；这块屏一旦空了，副屏 UI 就停在"地图加载中"。
 * 副屏显示内容的真正开关是 [ClusterSignalBridge] 下发的 `request=0`（实测有效），
 * 本 Activity 只负责在那块屏上保留一个**透明**顶层任务：不遮挡原 UI、
 * 不拦截触摸，同时让该屏始终"有主"，规避厂商按屏幕任务列表的查杀。
 *
 * 目标屏由 `Prefs.clusterDisplay` 指定（-1 = 自动：Display 1 优先，
 * 失败再退到 displayId 更大的空闲屏）。
 *
 * ## 3. 不参与前台判定
 *
 * 实现 [ForegroundNeutralActivity]：本页随录制启停，但**不是用户界面**。
 * 若被 [AppForeground] 计入"App 在前台"，录制中退到后台时悬浮图标会被判定为
 * "仍在前台"而不再显示，停止录制后才突然出现（v4.2 修复的倒置现象）。
 *
 * 调试：`adb logcat -s MG4KeepAlive MG4ClusterSignal`。
 */
class ClusterKeepAliveActivity : Activity(), ForegroundNeutralActivity {

    companion object {
        private const val TAG = "MG4KeepAlive"

        @Volatile
        private var instance: ClusterKeepAliveActivity? = null

        /** 上次成功落屏的 displayId，便于日志排查 */
        @Volatile
        var lastDisplayId: Int = -1
            private set

        /** 副屏占位 Activity 是否存活（调试红点已由它绘制时，[KeepAliveOverlay] 跳过重复窗口） */
        val alive: Boolean
            get() = instance != null

        /**
         * 启动副屏占位 Activity。必须在 App 处于前台时调用
         * （如开始录制时），后台启动会被 ROM 拦截。
         *
         * @return 是否成功在某块副屏上启动
         */
        fun start(ctx: Context): Boolean {
            if (instance != null) return true
            for (d in candidateDisplays(ctx)) {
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
                    lastDisplayId = d.displayId
                    android.util.Log.i(
                        TAG, "cluster activity launched on display ${d.displayId} \"${d.name}\""
                    )
                    return true
                } catch (e: Exception) {
                    android.util.Log.w(
                        TAG, "launch on display ${d.displayId} failed: ${e.message}"
                    )
                }
            }
            android.util.Log.w(TAG, "no secondary display accepted cluster activity")
            return false
        }

        /**
         * 候选副屏顺序：
         * 1. 用户指定屏（`Prefs.clusterDisplay >= 0`）优先；
         * 2. 否则 Display 1（本机副屏/仪表，1280x768，原被百度 navi 占用）优先；
         * 3. 其余非主屏按 displayId 降序兜底（本机 Display 2 = 2560x1440 HDMI）。
         */
        private fun candidateDisplays(ctx: Context): List<Display> {
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val secondary = try {
                dm.displays.filter { it.displayId != Display.DEFAULT_DISPLAY }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "list displays failed: ${e.message}")
                return emptyList()
            }
            if (secondary.isEmpty()) return emptyList()
            val byId = secondary.associateBy { it.displayId }
            val preferred = com.mg4.camera.Prefs.clusterDisplay(ctx)
            val order = LinkedHashSet<Int>()
            if (preferred >= 0) order.add(preferred)
            order.add(1)
            secondary.map { it.displayId }.sortedDescending().forEach { order.add(it) }
            return order.mapNotNull { byId[it] }
        }

        /** 停止录制时结束副屏占位 Activity */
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
        val debug = com.mg4.camera.Prefs.debugBlink(this)
        setContentView(buildContent(debug))
        android.util.Log.i(
            TAG, "cluster activity created (display=${display?.displayId}, debug=$debug)"
        )
    }

    /**
     * 窗口内容：
     * - 普通模式：全屏透明（不遮挡副屏原 UI、不拦截触摸）
     * - 调试模式：全屏透明 + **右上角 48px 红点呼吸闪烁**（放在副屏上，肉眼确认保活生效）
     */
    private fun buildContent(debug: Boolean): View {
        val root = android.widget.FrameLayout(this)
        root.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        if (debug) {
            val dot = KeepAliveOverlay.createContentView(this, true)
            val density = resources.displayMetrics.density
            val size = (48 * density).toInt()
            val margin = (12 * density).toInt()
            val lp = android.widget.FrameLayout.LayoutParams(
                size, size,
                android.view.Gravity.TOP or android.view.Gravity.END
            ).apply {
                topMargin = margin
                marginEnd = margin
            }
            root.addView(dot, lp)
        }
        return root
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        super.onDestroy()
    }
}
