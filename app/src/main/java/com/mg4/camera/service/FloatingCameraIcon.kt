package com.mg4.camera.service

import android.animation.ObjectAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import com.mg4.camera.MainActivity

/**
 * 导航栏悬浮相机图标。
 *
 * 位置：屏幕顶部导航栏（状态栏所在行）居中偏右，与车机状态栏图标同一行，
 * 不再是可拖动的桌面悬浮球。
 *
 * 逻辑：只要 App 进程存活就一直显示（前后台都显示），不随切后台/回前台隐藏：
 * - 未录制：灰白色相机图标
 * - 录制中：相机图标 + 镜头处红点呼吸闪烁
 * 点击图标回到 App。
 *
 * 权限：TYPE_APPLICATION_OVERLAY 需"显示在其他应用上层"，由 ADB 自授权写入；
 * 无权限时静默降级（不显示图标），不影响录制与其它功能。
 */
object FloatingCameraIcon {

    private const val TAG = "MG4FloatIcon"

    private var iconView: View? = null
    private var windowManager: WindowManager? = null
    private var dot: View? = null
    private var blink: ObjectAnimator? = null
    private var recording = false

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
     * @return 是否成功显示（无权限/失败返回 false）
     */
    @Synchronized
    fun show(ctx: Context): Boolean {
        if (iconView != null) {
            mainHandler.post { applyState() }
            return true
        }
        if (!granted(ctx)) return false
        return try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = ctx.resources.displayMetrics

            // 顶部导航栏行：图标 52dp（原 26dp 的 2 倍），镜头红点 14dp 同步放大
            val iconSize = (52 * dm.density).toInt()
            val dotSize = (14 * dm.density).toInt()

            val iv = ImageView(ctx).apply {
                setImageResource(com.mg4.camera.R.drawable.ic_nav_camera)
                scaleType = ImageView.ScaleType.FIT_CENTER
                alpha = 0.92f
                setOnClickListener { openApp(ctx) }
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
                setOnClickListener { openApp(ctx) }
            }

            val lp = WindowManager.LayoutParams(
                iconSize, iconSize,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                // 顶部导航栏居中偏右：屏宽 48% 处（原 38%，整体右移约 10% 屏宽）
                gravity = Gravity.TOP or Gravity.START
                x = (dm.widthPixels * 0.48f).toInt()
                y = (2 * dm.density).toInt()
            }

            wm.addView(box, lp)
            iconView = box
            windowManager = wm
            dot = redDot
            mainHandler.post { applyState() }
            android.util.Log.i(TAG, "nav camera icon shown")
            true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "show failed: ${e.message}")
            iconView = null
            false
        }
    }

    /** 权限到位后调用（重复调用幂等） */
    fun refresh(ctx: Context) {
        if (!granted(ctx)) return
        if (!show(ctx)) return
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
