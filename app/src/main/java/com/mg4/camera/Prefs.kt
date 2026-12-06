package com.mg4.camera

import android.content.Context

/** 全局配置存取 */
object Prefs {
    private const val NAME = "mg4_camera"
    private const val KEY_CAMERAS = "selected_cameras"
    private const val KEY_RES = "resolution"
    private const val KEY_AUTO = "auto_start"
    private const val KEY_AUTO_BOOT = "auto_boot"
    private const val KEY_GEAR_TRIGGER = "gear_trigger"
    /** 非 P 档自动开始录制（独立开关，监听除 P 档外的所有档位） */
    private const val KEY_GEAR_START = "gear_nonp_start"
    /** 挂入 P 档自动停止录制（独立开关） */
    private const val KEY_GEAR_STOP_P = "gear_p_stop"
    /** 启用前摄：行驶档强制结束原厂 DVR 进程，P 档恢复 */
    private const val KEY_FRONT_CAM = "front_cam_enable"
    private const val KEY_DEBUG_BLINK = "debug_blink"
    private const val KEY_CLUSTER_SIGNAL = "cluster_signal"
    private const val KEY_CLUSTER_DISPLAY = "cluster_display"
    private const val KEY_DIAG = "diag_enabled"
    private const val KEY_STORAGE = "storage_path"
    private const val KEY_ZOOM_SINGLE = "zoom_single"
    private const val KEY_ZOOM_FULLSCREEN = "zoom_fullscreen"
    private const val KEY_ZOOM_DUAL = "zoom_dual"
    private const val KEY_ZOOM_TRIPLE = "zoom_triple"
    private const val KEY_ASPECT = "preview_aspect"
    private const val KEY_LOOP_MODE = "loop_mode"
    private const val KEY_LOOP_GB = "loop_fixed_gb"
    private const val KEY_LOOP_PCT = "loop_percent"
    /** 导航栏相机悬浮图标的落点（长按拖动后保存；-100000 表示未设置，用默认位置） */
    private const val KEY_FLOAT_ICON_X = "float_icon_x"
    private const val KEY_FLOAT_ICON_Y = "float_icon_y"
    private const val NO_FLOAT_POS = -100000

    const val RES_720 = 0
    const val RES_480 = 1

    /** 预览/录像画幅：16:9（默认）/ 4:3（部分鱼眼 HAL 的完整圆画面在 4:3 缓冲内） */
    const val ASPECT_169 = 0
    const val ASPECT_43 = 1

    /** 循环录制模式：固定剩余容量（GB）/ 总容量百分比 */
    const val LOOP_FIXED = "fixed"
    const val LOOP_PERCENT = "percent"

    /** 单路/全屏/双路/三路缩放默认值（实测标定） */
    const val DEFAULT_ZOOM_SINGLE = 0.8f
    const val DEFAULT_ZOOM_FULLSCREEN = 0.7f
    const val DEFAULT_ZOOM_DUAL = 1.3f
    const val DEFAULT_ZOOM_TRIPLE = 2.0f

    private fun sp(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun selectedCameras(ctx: Context): List<String> =
        sp(ctx).getStringSet(KEY_CAMERAS, null)?.filterNotNull()?.sorted() ?: emptyList()

    fun setSelectedCameras(ctx: Context, ids: Collection<String>): Boolean =
        sp(ctx).edit().putStringSet(KEY_CAMERAS, HashSet(ids)).commit()

    fun resolution(ctx: Context): Int = sp(ctx).getInt(KEY_RES, RES_720)

    fun setResolution(ctx: Context, res: Int): Boolean =
        sp(ctx).edit().putInt(KEY_RES, res).commit()

    fun autoStart(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_AUTO, false)

    /**
     * 档位自动录制触发模式（旧版设置，保留兼容读取；新版由两个独立开关替代）。
     * GEAR_OFF/D/R/DR 仅用于迁移旧配置，UI 不再展示。
     */
    const val GEAR_OFF = 0
    const val GEAR_D = 1
    const val GEAR_R = 2
    const val GEAR_DR = 3

    fun setAutoStart(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_AUTO, value).commit()

    /** 开机自启：车机上电后自动打开 App */
    fun autoBoot(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_AUTO_BOOT, false)

    fun setAutoBoot(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_AUTO_BOOT, value).commit()

    /**
     * 档位自动开始录制（旧版单一模式，保留兼容；新版请用 gearAutoStart / gearAutoStopOnP）。
     */
    fun gearTrigger(ctx: Context): Int = sp(ctx).getInt(KEY_GEAR_TRIGGER, GEAR_OFF)

    fun setGearTrigger(ctx: Context, value: Int): Boolean =
        sp(ctx).edit().putInt(KEY_GEAR_TRIGGER, value).commit()

    /**
     * 非 P 档自动开始录制：挂入 R / N / D 等所有非驻车档位时自动开录。
     * 首次读取时把旧版「档位自动录制 = D/R/D+R」配置迁移为开启。
     */
    fun gearAutoStart(ctx: Context): Boolean {
        val sp = sp(ctx)
        if (!sp.contains(KEY_GEAR_START) && sp.getInt(KEY_GEAR_TRIGGER, GEAR_OFF) != GEAR_OFF) {
            sp.edit().putBoolean(KEY_GEAR_START, true).apply()
            return true
        }
        return sp.getBoolean(KEY_GEAR_START, false)
    }

    fun setGearAutoStart(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_GEAR_START, value).commit()

    /**
     * P 档自动停止录制：与「非 P 档自动开始录制」彼此独立，
     * 关闭后即使切回 P 档也保持当前录制状态（手动录制场景）。
     * 迁移旧版「档位自动录制 ≠ 关闭」配置时默认开启。
     */
    fun gearAutoStopOnP(ctx: Context): Boolean {
        val sp = sp(ctx)
        if (!sp.contains(KEY_GEAR_STOP_P) && sp.getInt(KEY_GEAR_TRIGGER, GEAR_OFF) != GEAR_OFF) {
            sp.edit().putBoolean(KEY_GEAR_STOP_P, true).apply()
            return true
        }
        return sp.getBoolean(KEY_GEAR_STOP_P, false)
    }

    fun setGearAutoStopOnP(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_GEAR_STOP_P, value).commit()

    /**
     * 启用前摄：通过 ADB 在行驶档强制结束原厂 com.zone.service.dvr 进程（force-stop，
     * 不 disable），P 档时主动重新拉起，恢复原厂哨兵/前视能力。
     */
    fun frontCam(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_FRONT_CAM, false)

    fun setFrontCam(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_FRONT_CAM, value).commit()

    /**
     * 保活调试模式：开启后，保活窗口（悬浮窗/副屏）中的透明像素
     * 变为 48px 红色呼吸闪烁点，肉眼可判断保活窗口是否真的上屏。
     * 仅用于实机调试，日常使用请关闭。
     */
    fun debugBlink(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_DEBUG_BLINK, false)

    fun setDebugBlink(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_DEBUG_BLINK, value).commit()

    // ---------------- 副屏（仪表/副驾屏）显示 ----------------

    /**
     * 副屏自动开启（默认开启）：App 启动时向原厂 naviservice 下发 `request=0`，
     * 让副屏直接显示自己的正常界面，不再依赖已禁用的百度地图
     * com.zone.hmi.navi（实测 `request=1` 会让副屏黑屏卡"加载中"）。
     */
    fun clusterSignal(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_CLUSTER_SIGNAL, true)

    fun setClusterSignal(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_CLUSTER_SIGNAL, value).commit()

    /**
     * 副屏占位 Activity 的目标屏 id：
     * -1 = 自动（Display 1 优先，失败退到其它非主屏）；
     * >= 0 = 强制指定。
     */
    fun clusterDisplay(ctx: Context): Int = sp(ctx).getInt(KEY_CLUSTER_DISPLAY, -1)

    fun setClusterDisplay(ctx: Context, value: Int): Boolean =
        sp(ctx).edit().putInt(KEY_CLUSTER_DISPLAY, value).commit()

    // ---------------- 诊断面板（默认关闭，避免长期轮询） ----------------

    /**
     * 诊断栏显示开关，**默认关闭**：关闭时不刷新、不统计，诊断栏隐藏；
     * 关闭动作会把已有统计清零。仅在排障时临时打开。
     */
    fun diagEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_DIAG, false)

    fun setDiagEnabled(ctx: Context, value: Boolean): Boolean =
        sp(ctx).edit().putBoolean(KEY_DIAG, value).commit()

    /** 录像存储根目录（直连路径，如 /storage/1F13-3D4D） */    fun storagePath(ctx: Context): String? = sp(ctx).getString(KEY_STORAGE, null)

    fun setStoragePath(ctx: Context, path: String): Boolean =
        sp(ctx).edit().putString(KEY_STORAGE, path).commit()

    // ---------------- 预览缩放（单路/全屏/双路/三路独立设置，用户可调） ----------------

    private fun zoom(ctx: Context, key: String, def: Float): Float =
        try {
            sp(ctx).getFloat(key, def).coerceIn(0.5f, 3.0f)
        } catch (_: Exception) {
            def
        }

    private fun setZoom(ctx: Context, key: String, v: Float): Boolean =
        sp(ctx).edit().putFloat(key, v.coerceIn(0.5f, 3.0f)).commit()

    /** 单路预览缩放 */
    fun zoomSingle(ctx: Context): Float = zoom(ctx, KEY_ZOOM_SINGLE, DEFAULT_ZOOM_SINGLE)

    fun setZoomSingle(ctx: Context, v: Float): Boolean = setZoom(ctx, KEY_ZOOM_SINGLE, v)

    /** 全屏预览缩放 */
    fun zoomFullscreen(ctx: Context): Float = zoom(ctx, KEY_ZOOM_FULLSCREEN, DEFAULT_ZOOM_FULLSCREEN)

    fun setZoomFullscreen(ctx: Context, v: Float): Boolean = setZoom(ctx, KEY_ZOOM_FULLSCREEN, v)

    /** 双路预览缩放 */
    fun zoomDual(ctx: Context): Float = zoom(ctx, KEY_ZOOM_DUAL, DEFAULT_ZOOM_DUAL)

    fun setZoomDual(ctx: Context, v: Float): Boolean = setZoom(ctx, KEY_ZOOM_DUAL, v)

    /** 三路及以上预览缩放 */
    fun zoomTriple(ctx: Context): Float = zoom(ctx, KEY_ZOOM_TRIPLE, DEFAULT_ZOOM_TRIPLE)

    fun setZoomTriple(ctx: Context, v: Float): Boolean = setZoom(ctx, KEY_ZOOM_TRIPLE, v)

    // ---------------- 预览画幅 ----------------

    fun aspect(ctx: Context): Int = sp(ctx).getInt(KEY_ASPECT, ASPECT_169)

    fun setAspect(ctx: Context, value: Int): Boolean =
        sp(ctx).edit().putInt(KEY_ASPECT, value).commit()

    // ---------------- 循环录制阈值（固定剩余容量 / 总容量百分比） ----------------

    /** 循环录制模式，默认固定容量 1GB（与旧版行为一致） */
    fun loopMode(ctx: Context): String =
        sp(ctx).getString(KEY_LOOP_MODE, LOOP_FIXED) ?: LOOP_FIXED

    fun setLoopMode(ctx: Context, mode: String): Boolean =
        sp(ctx).edit().putString(KEY_LOOP_MODE, mode).commit()

    /** 固定容量阈值（GB），范围 1~50 */
    fun loopFixedGb(ctx: Context): Int =
        sp(ctx).getInt(KEY_LOOP_GB, 1).coerceIn(1, 50)

    fun setLoopFixedGb(ctx: Context, gb: Int): Boolean =
        sp(ctx).edit().putInt(KEY_LOOP_GB, gb.coerceIn(1, 50)).commit()

    /** 百分比阈值（录像卷总容量的百分比），范围 5~50 */
    fun loopPercent(ctx: Context): Int =
        sp(ctx).getInt(KEY_LOOP_PCT, 10).coerceIn(5, 50)

    fun setLoopPercent(ctx: Context, pct: Int): Boolean =
        sp(ctx).edit().putInt(KEY_LOOP_PCT, pct.coerceIn(5, 50)).commit()

    // ---------------- 导航栏相机悬浮图标位置（长按拖动保存） ----------------

    /** 用户拖动后的图标左上角坐标；null 表示未拖动过，使用内置默认位置 */
    fun floatIconPos(ctx: Context): Pair<Int, Int>? {
        val s = sp(ctx)
        val x = s.getInt(KEY_FLOAT_ICON_X, NO_FLOAT_POS)
        val y = s.getInt(KEY_FLOAT_ICON_Y, NO_FLOAT_POS)
        return if (x == NO_FLOAT_POS || y == NO_FLOAT_POS) null else x to y
    }

    fun setFloatIconPos(ctx: Context, x: Int, y: Int): Boolean =
        sp(ctx).edit().putInt(KEY_FLOAT_ICON_X, x).putInt(KEY_FLOAT_ICON_Y, y).commit()

    /** 复位到默认位置（清除拖动记录） */
    fun clearFloatIconPos(ctx: Context): Boolean =
        sp(ctx).edit().remove(KEY_FLOAT_ICON_X).remove(KEY_FLOAT_ICON_Y).commit()

    /**
     * 默认落点版本：改默认位置时自增。旧版本保存的位置记录随之作废，
     * 避免升级后仍沿用"贴屏幕顶、被状态栏挡住"的旧坐标。
     */
    private const val KEY_FLOAT_ICON_REV = "float_icon_rev"
    private const val FLOAT_ICON_REV = 2

    fun migrateFloatIconPosOnce(ctx: Context) {
        val s = sp(ctx)
        if (s.getInt(KEY_FLOAT_ICON_REV, 0) >= FLOAT_ICON_REV) return
        s.edit()
            .remove(KEY_FLOAT_ICON_X)
            .remove(KEY_FLOAT_ICON_Y)
            .putInt(KEY_FLOAT_ICON_REV, FLOAT_ICON_REV)
            .commit()
    }
}
