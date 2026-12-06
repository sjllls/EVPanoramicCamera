package com.mg4.camera.service

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 后台录制保活：录制中切到后台时，让进程持有一个"可见"窗口，
 * 系统将 oom_adj 提升至可见进程级别，比仅靠前台服务更难被杀。
 *
 * 两条策略（自动降级，均只需 1 像素透明窗口）：
 * 1. 悬浮窗 TYPE_APPLICATION_OVERLAY —— 需要"显示在其他应用上层"权限，
 *    多数车机 ROM 没有权限设置入口，通常走不通；
 * 2. 副屏 Presentation —— 参照高德地图"飞屏"的实现方式
 *    （com.autonavi.amapauto.multiscreen.presentation.PresentationMapView）：
 *    通过 DisplayManager 找到仪表盘/副驾等第二块物理屏，
 *    在上面显示一个 1×1 全透明、不可触摸不可聚焦的窗口。
 *    Presentation 独占一块物理屏，不叠加在其他应用窗口上，
 *    因此【不需要任何权限】；进程同样被判定为"可见"级。
 *    1 像素 + 全透明 + 不拦截触摸，对仪表屏原有 UI 无任何干扰。
 *
 * 调试模式（Prefs.debugBlink）：保活窗口内容改为 48px 红色呼吸闪烁点，
 * 肉眼可判断窗口是否真的上屏（副屏红点闪 = 保活生效）。
 *
 * 调试：adb logcat -s MG4KeepAlive 可查看命中策略与副屏信息。
 */
object KeepAliveOverlay {

    private const val TAG = "MG4KeepAlive"

    /** 调试模式红点尺寸（普通模式 1 像素，肉眼不可见） */
    private const val DEBUG_DOT_SIZE = 48

    private var overlayView: View? = null
    private var presentation: KeepAlivePresentation? = null

    fun granted(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    /** 是否存在可用的副屏（Presentation 保活无需悬浮窗权限） */
    fun hasSecondaryDisplay(ctx: Context): Boolean = secondaryDisplays(ctx).isNotEmpty()

    private fun secondaryDisplays(ctx: Context): List<Display> = try {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.displays.filter { it.displayId != Display.DEFAULT_DISPLAY }
    } catch (e: Exception) {
        android.util.Log.w(TAG, "list displays failed: ${e.message}")
        emptyList()
    }

    @Synchronized
    fun show(ctx: Context) {
        if (overlayView != null || presentation != null) return
        val debug = com.mg4.camera.Prefs.debugBlink(ctx)
        // 调试模式：红色呼吸点必须落在**副屏**右上角。
        // 主屏悬浮窗（TYPE_APPLICATION_OVERLAY）会画在主屏右上角，因此调试时优先副屏：
        //   1) 副屏占位 Activity 已在画红点 -> 直接复用，不重复叠加
        //   2) 副屏 Presentation（无需权限）
        //   3) 都没有才退回主屏悬浮窗（打警告日志，便于判断副屏是否真的没被占用）
        if (debug) {
            if (ClusterKeepAliveActivity.alive) {
                android.util.Log.i(TAG, "debug dot already drawn by cluster activity, skip extra window")
                return
            }
            if (showPresentation(ctx, true)) return
            if (granted(ctx) && showOverlay(ctx, true)) {
                android.util.Log.w(TAG, "debug dot fell back to MAIN screen (no secondary display)")
                return
            }
            return
        }
        // 策略 1：悬浮窗（有权限时优先，窗口叠加更独立于 Activity 生命周期）
        if (granted(ctx) && showOverlay(ctx, false)) return
        // 策略 2：副屏 Presentation（无需权限）
        showPresentation(ctx, false)
    }

    /**
     * 保活窗口内容：普通模式 1×1 全透明；调试模式 48px 红点 + 呼吸闪烁动画。
     * 两种模式均不可触摸、不抢焦点。
     * 供悬浮窗 / 副屏 Presentation / 副屏 Activity（ClusterKeepAliveActivity）共用。
     */
    fun createContentView(ctx: Context, debug: Boolean): View = View(ctx).apply {
        if (debug) {
            background = android.graphics.drawable.ShapeDrawable(
                android.graphics.drawable.shapes.OvalShape()
            ).apply { paint.color = 0xFFFF3B30.toInt() } // 红点
            val anim = android.view.animation.AlphaAnimation(1f, 0.1f).apply {
                duration = 500
                repeatMode = android.view.animation.Animation.REVERSE
                repeatCount = android.view.animation.Animation.INFINITE
            }
            startAnimation(anim)
        } else {
            setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun showOverlay(ctx: Context, debug: Boolean): Boolean = try {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = createContentView(ctx, debug)
        val size = if (debug) DEBUG_DOT_SIZE else 1
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.END
        wm.addView(v, lp)
        overlayView = v
        android.util.Log.i(TAG, "keep-alive overlay shown (debug=$debug)")
        true
    } catch (e: Exception) {
        android.util.Log.w(TAG, "show overlay failed: ${e.message}")
        overlayView = null
        false
    }

    private fun showPresentation(ctx: Context, debug: Boolean): Boolean {
        // 优先副屏 Display 1（仪表/副驾屏），其余按 displayId 升序兜底
        val displays = secondaryDisplays(ctx).sortedBy { if (it.displayId == 1) 0 else it.displayId }
        if (displays.isEmpty()) {
            android.util.Log.w(TAG, "no secondary display, keep-alive degraded to foreground service only")
            return false
        }
        for (d in displays) {
            try {
                val p = KeepAlivePresentation(ctx, d, debug)
                p.show()
                presentation = p
                val pt = android.graphics.Point()
                d.getRealSize(pt)
                android.util.Log.i(
                    TAG,
                    "keep-alive presentation shown on display ${d.displayId} \"${d.name}\" " +
                            "${pt.x}x${pt.y} (debug=$debug)"
                )
                return true
            } catch (e: Exception) {
                // 副屏可能是系统私有屏（FLAG_PRIVATE），创建失败则尝试下一块
                android.util.Log.w(TAG, "presentation on display ${d.displayId} failed: ${e.message}")
            }
        }
        return false
    }

    @Synchronized
    fun hide(ctx: Context) {
        overlayView?.let { v ->
            overlayView = null
            try {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeView(v)
                android.util.Log.i(TAG, "keep-alive overlay removed")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "hide overlay failed: ${e.message}")
            }
        }
        presentation?.let { p ->
            presentation = null
            try {
                p.dismiss()
                android.util.Log.i(TAG, "keep-alive presentation dismissed")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "dismiss presentation failed: ${e.message}")
            }
        }
    }

    /**
     * 副屏 1×1 全透明保活窗口（Presentation 本质是显示在指定 Display 上的 Dialog）。
     * 由 Activity 上下文创建；MainActivity 在回前台/停止录制/销毁时调用 hide()。
     */
    private class KeepAlivePresentation(
        context: Context,
        display: Display,
        private val debug: Boolean
    ) : Presentation(context, display) {

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(createContentView(context, debug))
            window?.let { w ->
                val size = if (debug) DEBUG_DOT_SIZE else 1
                val lp = w.attributes
                lp.width = size
                lp.height = size
                lp.format = PixelFormat.TRANSLUCENT
                lp.gravity = Gravity.TOP or Gravity.END
                // 不抢焦点、不拦截触摸、不占满屏：完全不影响仪表屏原 UI
                lp.flags = lp.flags or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                w.attributes = lp
            }
        }
    }
}
