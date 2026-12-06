package com.mg4.camera.service

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * App 前台/后台判定，用于控制导航栏相机图标的显隐。
 *
 * 规则（与需求一致）：App 自身任一 Activity 处于前台时**不显示**悬浮图标；
 * 全部退到后台后再显示，且显示在最上层（首页状态栏之上）。
 *
 * 用 started/stopped 计数而不是 resumed/paused：横竖屏切换、打开设置面板等
 * 场景不会造成计数抖动，避免图标反复闪现。
 *
 * 安装方式：MainActivity.onCreate 调 [install]（幂等，只注册一次）。
 */
object AppForeground : Application.ActivityLifecycleCallbacks {

    private const val TAG = "MG4AppFg"

    /** 当前是否有本 App 的 Activity 在前台 */
    @Volatile
    var isForeground: Boolean = false
        private set

    private var started = 0
    private var installed = false

    /** 幂等注册到 Application（进程内只需一次）。 */
    @Synchronized
    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(this)
        android.util.Log.i(TAG, "activity lifecycle tracker installed")
    }

    override fun onActivityStarted(activity: Activity) {
        started++
        val was = isForeground
        isForeground = true
        if (!was) {
            android.util.Log.i(TAG, "app -> foreground, hide floating icon")
            FloatingCameraIcon.hide(activity.applicationContext)
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (started > 0) started--
        if (started == 0) {
            isForeground = false
            android.util.Log.i(TAG, "app -> background, show floating icon on top layer")
            // 注意用 applicationContext：Activity 正在销毁时其 context 不一定可用
            FloatingCameraIcon.onAppBackground(activity.applicationContext)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
