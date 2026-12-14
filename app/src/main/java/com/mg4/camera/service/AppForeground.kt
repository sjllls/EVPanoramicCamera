package com.mg4.camera.service

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Collections
import java.util.WeakHashMap

/**
 * App 前台/后台判定，用于控制导航栏相机图标的显隐。
 *
 * 规则（与需求一致）：App 自身任一**用户界面** Activity 处于前台时不显示悬浮图标；
 * 全部退到后台后再显示，且显示在最上层（首页状态栏之上）。
 *
 * 两点关键实现（v4.2 修订）：
 *
 * 1. **用活动实例集合而不是计数器**：以前用 `started++ / started--`，只要有一次
 *    回调不成对（Activity 未走 onStop 就被销毁、生命周期在异常路径被跳过），
 *    计数就永久偏移，`isForeground` 会一直停在 true —— 图标再也不出现。
 *    改为 `Set<Activity>`（弱引用），前后台状态由"集合是否为空"直接推导，
 *    天然自愈；onDestroy 也会兜底移除。
 *
 * 2. **排除 [ForegroundNeutralActivity]**：副屏保活占位页 [ClusterKeepAliveActivity]
 *    随录制启停，若计入前台集合，会造成"录制中不显示图标、停止后反而显示"的倒置。
 *    这类页面只是后台常驻窗口，不代表用户在 App 界面里。
 *
 * 用 started/stopped 而不是 resumed/paused：横竖屏切换、打开设置面板等
 * 场景不会造成状态抖动，避免图标反复闪现。
 *
 * 安装方式：MainActivity.onCreate 调 [install]（幂等，只注册一次）。
 */
object AppForeground : Application.ActivityLifecycleCallbacks {

    private const val TAG = "MG4AppFg"

    /** 当前是否有本 App 的用户界面 Activity 在前台 */
    @Volatile
    var isForeground: Boolean = false
        private set

    /** 当前处于 started 状态的用户界面 Activity（弱引用，避免持有已销毁实例） */
    private val activeActivities: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    private var installed = false

    /** 诊断用：当前计入前台的 Activity 类名，便于在设置面板里核对 */
    @Synchronized
    fun activeNames(): String {
        val names = activeActivities.map { it.javaClass.simpleName }.sorted()
        return if (names.isEmpty()) "-" else names.joinToString(",")
    }

    /** 幂等注册到 Application（进程内只需一次）。 */
    @Synchronized
    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(this)
        android.util.Log.i(TAG, "activity lifecycle tracker installed")
    }

    @Synchronized
    override fun onActivityStarted(activity: Activity) {
        if (activity is ForegroundNeutralActivity) {
            android.util.Log.i(
                TAG,
                "${activity.javaClass.simpleName} is foreground-neutral, keep icon state untouched"
            )
            return
        }
        activeActivities.add(activity)
        if (!isForeground) {
            isForeground = true
            android.util.Log.i(TAG, "app -> foreground, hide floating icon")
            FloatingCameraIcon.hide(activity.applicationContext)
        }
    }

    @Synchronized
    override fun onActivityStopped(activity: Activity) {
        if (activity is ForegroundNeutralActivity) return
        activeActivities.remove(activity)
        applyBackgroundIfEmpty(activity)
    }

    /**
     * 兜底：个别 ROM 上 Activity 可能没走 onStop 就被销毁（异常退出、任务被清），
     * 若不移除，集合永远不会空，图标也就永远不出现。
     */
    @Synchronized
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is ForegroundNeutralActivity) return
        if (activeActivities.remove(activity)) applyBackgroundIfEmpty(activity)
    }

    private fun applyBackgroundIfEmpty(activity: Activity) {
        if (activeActivities.isNotEmpty()) return
        if (!isForeground) return
        isForeground = false
        android.util.Log.i(
            TAG,
            "app -> background, show floating icon on top layer " +
                    "(active=${activeNames()})"
        )
        // 注意用 applicationContext：Activity 正在销毁时其 context 不一定可用
        FloatingCameraIcon.onAppBackground(activity.applicationContext)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
}
