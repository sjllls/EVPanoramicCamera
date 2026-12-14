package com.mg4.camera.service

import android.animation.ObjectAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import com.mg4.camera.MainActivity
import com.mg4.camera.Prefs

/**
 * 导航栏相机悬浮图标。
 *
 * 显隐规则（v4.0 修订）：
 * - **App 在前台时不显示**（任何本 App Activity 处于前台即隐藏，见 [AppForeground]）
 * - **App 退到后台时显示，且窗口置顶**（`TYPE_APPLICATION_OVERLAY` + 全屏布局 + 不裁剪 insets，
 *   压在首页状态栏之上）
 *
 * 位置：
 * - 默认 = 屏宽 48%，垂直从基准行（距顶 2dp）**下移 1.5 个图标高度（≈78dp）**。
 *   实测车机状态栏的层级高于 TYPE_APPLICATION_OVERLAY，贴顶摆放会被状态栏盖住点不到，
 *   下移后图标整体落在状态栏下方
 * - **长按 450ms 进入拖动模式**，松手后位置写入 Prefs，下次后台显示沿用该位置
 *
 * 形态：
 * - 未录制：灰白相机图标
 * - 录制中：相机图标 + 镜头处红点呼吸闪烁
 * - 点击图标回到 App
 *
 * 权限：TYPE_APPLICATION_OVERLAY 需"显示在其他应用上层"，由 ADB 自授权写入；
 * 无权限时静默降级（不显示图标），不影响录制与其它功能。
 */
object FloatingCameraIcon {

    private const val TAG = "MG4FloatIcon"

    /** 图标与红点直径 */
    private const val ICON_DP = 52f
    private const val DOT_DP = 14f

    /** 默认水平位置：屏宽 48%（顶部导航栏居中偏右） */
    private const val DEFAULT_X_RATIO = 0.48f

    /** 默认垂直位置：距屏幕顶 2dp 的基准行 */
    private const val DEFAULT_Y_DP = 2f

    /**
     * 默认位置从基准行**下移 1.5 个图标高度**（52dp × 1.5 ≈ 78dp）。
     * 车机状态栏压在 TYPE_APPLICATION_OVERLAY 之上，贴顶摆放会被状态栏盖住导致点不到，
     * 下移 1.5 个图标高度后图标整体落在状态栏下方，可靠可点。
     */
    private const val DOWN_ICON_RATIO = 1.5f

    /** 长按进入拖动的时长 */
    private const val LONG_PRESS_MS = 450L

    private var iconView: View? = null
    private var windowManager: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var dot: View? = null
    private var blink: ObjectAnimator? = null
    private var recording = false

    /** 拖动状态日志用 */
    @Volatile
    var lastPos: String = "-"
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 是否已授予悬浮窗权限 */
    fun granted(ctx: Context): Boolean =
        android.provider.Settings.canDrawOverlays(ctx)

    fun isShowing(): Boolean = iconView != null

    /** 更新录制状态：录制中镜头红点闪烁，否则隐藏红点。可在任意线程调用。 */
    fun setRecording(value: Boolean) {
        recording = value
        mainHandler.post { applyState() }
    }

    private fun applyState() {
        val d = dot ?: return
        blink?.cancel()
        if (recording) {
            d.visibility = View.VISIBLE
            blink = ObjectAnimator.ofFloat(d, "alpha", 1f, 0.15f).apply {
                duration = 700
                repeatCount = ObjectAnimator.INFINITE
                repeatMode = ObjectAnimator.REVERSE
                start()
            }
        } else {
            d.visibility = View.GONE
            d.alpha = 1f
        }
    }

    /**
     * 显示悬浮图标。重复调用幂等。
     * App 在前台时直接返回 false（前台不显示图标）。
     */
    @Synchronized
    fun show(ctx: Context): Boolean {
        if (AppForeground.isForeground) {
            android.util.Log.i(
                TAG,
                "skip show: app still foreground (active=${AppForeground.activeNames()})"
            )
            return false
        }
        if (iconView != null) {
            mainHandler.post { applyState() }
            return true
        }
        if (!granted(ctx)) {
            android.util.Log.w(TAG, "skip show: overlay permission not granted")
            return false
        }
        // 默认落点变更后作废旧坐标记录（避免沿用贴顶被状态栏遮挡的位置）
        Prefs.migrateFloatIconPosOnce(ctx)
        return try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = ctx.resources.displayMetrics

            val iconSize = (ICON_DP * dm.density).toInt()
            val dotSize = (DOT_DP * dm.density).toInt()
            val slop = ViewConfiguration.get(ctx).scaledTouchSlop
            // 状态栏安全线：拖动时不允许把图标拖进状态栏区域（进了就点不到）
            val statusBarPx = statusBarHeightPx(ctx)
            val minY = if (statusBarPx > 0) statusBarPx + (2 * dm.density).toInt()
            else (26 * dm.density).toInt()

            val iv = ImageView(ctx).apply {
                setImageResource(com.mg4.camera.R.drawable.ic_nav_camera)
                scaleType = ImageView.ScaleType.FIT_CENTER
                alpha = 0.92f
            }
            val redDot = View(ctx).apply {
                background = android.graphics.drawable.ShapeDrawable(
                    android.graphics.drawable.shapes.OvalShape()
                ).apply { paint.color = 0xFFFF3B30.toInt() }
                visibility = if (recording) View.VISIBLE else View.GONE
            }
            val box = FrameLayout(ctx).apply {
                addView(iv, FrameLayout.LayoutParams(iconSize, iconSize))
                addView(redDot, FrameLayout.LayoutParams(dotSize, dotSize).apply {
                    gravity = Gravity.CENTER
                    // 镜头位于图标中央略偏下；红点叠加在镜头上
                    topMargin = (1 * dm.density).toInt()
                })
            }

            val lp = WindowManager.LayoutParams(
                iconSize, iconSize,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START

                val saved = Prefs.floatIconPos(ctx)
                if (saved != null) {
                    // 拖动过：沿用用户位置（分辨率变化时做边界收敛）
                    x = saved.first.coerceIn(-iconSize / 2, dm.widthPixels - iconSize / 2)
                    y = saved.second.coerceIn(minY, dm.heightPixels - iconSize)
                } else {
                    // 未拖动：屏宽 48%，从基准行（2dp）下移 1.5 个图标高度，避开状态栏
                    x = (dm.widthPixels * DEFAULT_X_RATIO).toInt()
                    y = ((DEFAULT_Y_DP * dm.density).toInt() +
                            (DOWN_ICON_RATIO * iconSize).toInt())
                        .coerceIn(minY, dm.heightPixels - iconSize)
                }

                // 置顶要点：允许覆盖状态栏/刘海区域，避免被系统栏裁剪
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // 0 = 不因任何系统栏 insets 收缩窗口，图标才真正"压在状态栏之上"
                    setFitInsetsTypes(0)
                }
            }

            // 点击 / 长按拖动：不设 OnClickListener，统一在 onTouch 里区分
            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var dragging = false
            var longPressFired = false

            val longPress = Runnable {
                dragging = true
                longPressFired = true
                box.alpha = 1f
                android.util.Log.i(TAG, "long press -> drag mode on")
            }

            box.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = lp.x
                        startY = lp.y
                        dragging = false
                        longPressFired = false
                        box.alpha = 0.92f
                        mainHandler.postDelayed(longPress, LONG_PRESS_MS)
                        true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (!dragging && !longPressFired &&
                            Math.hypot(dx.toDouble(), dy.toDouble()) > slop
                        ) {
                            // 未满长按时先移动：取消长按计时（当作普通滑动，不拖窗）
                            mainHandler.removeCallbacks(longPress)
                        }
                        if (dragging) {
                            val nx = (startX + dx).toInt()
                                .coerceIn(-iconSize / 2, dm.widthPixels - iconSize / 2)
                            val ny = (startY + dy).toInt()
                                .coerceIn(minY, dm.heightPixels - iconSize)
                            lp.x = nx
                            lp.y = ny
                            try {
                                wm.updateViewLayout(v, lp)
                            } catch (e: Exception) {
                                android.util.Log.w(TAG, "drag update failed: ${e.message}")
                            }
                        }
                        true
                    }

                    MotionEvent.ACTION_UP -> {
                        mainHandler.removeCallbacks(longPress)
                        box.alpha = 0.92f
                        if (dragging) {
                            dragging = false
                            Prefs.setFloatIconPos(ctx, lp.x, lp.y)
                            lastPos = "${lp.x},${lp.y}"
                            android.util.Log.i(TAG, "drag end, saved pos=${lp.x},${lp.y}")
                        } else {
                            val dist = Math.hypot(
                                (ev.rawX - downRawX).toDouble(),
                                (ev.rawY - downRawY).toDouble()
                            )
                            if (dist <= slop) openApp(ctx)
                        }
                        true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPress)
                        dragging = false
                        box.alpha = 0.92f
                        true
                    }

                    else -> false
                }
            }

            wm.addView(box, lp)
            iconView = box
            windowManager = wm
            layoutParams = lp
            dot = redDot
            lastPos = "${lp.x},${lp.y}"
            mainHandler.post { applyState() }
            android.util.Log.i(
                TAG,
                "nav camera icon shown at ${lp.x},${lp.y} (size=$iconSize, top-layer)"
            )
            true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "show failed: ${e.message}")
            iconView = null
            layoutParams = null
            false
        }
    }

    /** 权限到位后调用（重复调用幂等）。App 在前台时不会显示。 */
    fun refresh(ctx: Context) {
        if (AppForeground.isForeground) return
        if (!granted(ctx)) return
        show(ctx)
    }

    /** App 回到前台：隐藏图标 */
    fun onAppForeground(ctx: Context) {
        hide(ctx)
    }

    /** App 退到后台：显示图标（无权限时静默失败） */
    fun onAppBackground(ctx: Context) {
        refresh(ctx)
    }

    /** 读系统状态栏高度；车机未暴露该资源时返回 0（调用方用 26dp 兜底） */
    private fun statusBarHeightPx(ctx: Context): Int = try {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
    } catch (e: Exception) {
        0
    }

    /**
     * 复位到默认位置（状态栏下方的默认落点），并清除拖动记录。
     * 若图标正在后台显示，会重建窗口让新位置立即生效。
     */
    @Synchronized
    fun resetPosition(ctx: Context) {
        Prefs.clearFloatIconPos(ctx)
        val visible = iconView != null
        hide(ctx)
        if (visible && !AppForeground.isForeground) show(ctx)
        lastPos = "reset"
        android.util.Log.i(TAG, "position reset to default")
    }

    private fun openApp(ctx: Context) {
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            ctx.startActivity(intent)
            android.util.Log.i(TAG, "open app via nav icon click")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "open app failed: ${e.message}")
        }
    }

    @Synchronized
    fun hide(ctx: Context) {
        val v = iconView ?: return
        iconView = null
        dot = null
        layoutParams = null
        blink?.cancel()
        blink = null
        try {
            (windowManager ?: ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .removeView(v)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "hide failed: ${e.message}")
        }
        windowManager = null
    }
}
