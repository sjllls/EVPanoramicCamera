package com.mg4.camera

import android.app.Activity
import android.app.AppOpsManager
import android.app.Dialog
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import com.mg4.camera.camera.CameraScanner

interface SettingsCallback {
    fun onSettingsApplied()
    fun onStorageChangeRequested()
}

/**
 * 设置面板：勾选录制相机 ID、选择分辨率、存储位置、启动自动录制开关。
 *
 * 使用标准居中 DialogFragment（而非 BottomSheet）——
 * BottomSheet 在车机/手机横屏 + 厂商 ROM 下会把内容布局到屏幕外导致无法点击，
 * 标准 AlertDialog 在任意方向和 ROM 下均可靠（与存储选择对话框一致）。
 */
class SettingsSheet : DialogFragment() {

    private val diagHandler = Handler(Looper.getMainLooper())
    private var diagRunnable: Runnable? = null

    companion object {
        private const val REQ_IMPORT_KEY = 4231
    }

    override fun onDismiss(dialog: DialogInterface) {
        diagRunnable?.let { diagHandler.removeCallbacks(it) }
        diagRunnable = null
        super.onDismiss(dialog)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT_KEY || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val ctx = context ?: return
        try {
            val text = ctx.contentResolver.openInputStream(uri)?.use {
                String(it.readBytes(), Charsets.UTF_8)
            } ?: ""
            if (com.mg4.camera.service.LocalAdb.importPrivateKey(ctx, text)) {
                Toast.makeText(ctx, "密钥已导入，正在重新授权", Toast.LENGTH_SHORT).show()
                com.mg4.camera.service.AdbBootstrap.retry(ctx)
            } else {
                Toast.makeText(ctx, "密钥无效：${com.mg4.camera.service.LocalAdb.lastError}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(ctx, "读取密钥失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val v = LayoutInflater.from(ctx).inflate(R.layout.sheet_settings, null)

        // 分页切换：画面 / 录制 / 车机 / 系统，避免长列表拖动
        val tabs = arrayOf(
            v.findViewById<Button>(R.id.tabImage),
            v.findViewById<Button>(R.id.tabRecord),
            v.findViewById<Button>(R.id.tabVehicle),
            v.findViewById<Button>(R.id.tabSystem)
        )
        val pages = arrayOf(
            v.findViewById<android.view.View>(R.id.pageImage),
            v.findViewById<android.view.View>(R.id.pageRecord),
            v.findViewById<android.view.View>(R.id.pageVehicle),
            v.findViewById<android.view.View>(R.id.pageSystem)
        )
        fun selectPage(index: Int) {
            tabs.forEachIndexed { i, b ->
                b.setBackgroundColor(
                    if (i == index) 0xFFE53935.toInt() else 0xFF1A1F26.toInt()
                )
                b.setTextColor(
                    if (i == index) 0xFFFFFFFF.toInt() else 0xFFB0BEC5.toInt()
                )
            }
            pages.forEachIndexed { i, p -> p.visibility = if (i == index) android.view.View.VISIBLE else android.view.View.GONE }
            v.findViewById<ScrollView>(R.id.pagesScroll).scrollTo(0, 0)
        }
        tabs.forEachIndexed { i, b -> b.setOnClickListener { selectPage(i) } }
        selectPage(0)

        val list = v.findViewById<android.widget.LinearLayout>(R.id.cameraList)

        // 存储位置显示与更改入口
        val tvStorage = v.findViewById<TextView>(R.id.tvStoragePath)
        tvStorage.text = Prefs.storagePath(ctx) ?: "未设置（开始录制时会提示）"
        v.findViewById<Button>(R.id.btnStorage).setOnClickListener {
            (activity as? SettingsCallback)?.onStorageChangeRequested()
            dismiss()
        }

        val detected = CameraScanner.detect(ctx)
        val selected = Prefs.selectedCameras(ctx).toHashSet()
        val boxes = LinkedHashMap<String, CheckBox>()

        if (detected.isEmpty()) {
            val tv = TextView(ctx)
            tv.text = "未检测到任何摄像头"
            tv.setTextColor(Color.WHITE)
            list.addView(tv)
        }
        for (info in detected) {
            val cb = CheckBox(ctx).apply {
                text = "CAM ${info.id}（${info.label}）"
                isChecked = info.id in selected
                setTextColor(Color.WHITE)
            }
            boxes[info.id] = cb
            list.addView(cb)
        }

        val rb720 = v.findViewById<RadioButton>(R.id.rb720)
        val rb480 = v.findViewById<RadioButton>(R.id.rb480)
        if (Prefs.resolution(ctx) == Prefs.RES_480) rb480.isChecked = true else rb720.isChecked = true

        // 预览画幅：16:9 / 4:3（完整鱼眼）
        val rbAspect169 = v.findViewById<RadioButton>(R.id.rbAspect169)
        val rbAspect43 = v.findViewById<RadioButton>(R.id.rbAspect43)
        if (Prefs.aspect(ctx) == Prefs.ASPECT_43) rbAspect43.isChecked = true else rbAspect169.isChecked = true

        // 画面缩放滑块（0.5~3.0，步进 0.1；部分车机无输入法，故不用文本框）
        val sbSingle = v.findViewById<SeekBar>(R.id.sbZoomSingle)
        val sbFs = v.findViewById<SeekBar>(R.id.sbZoomFullscreen)
        val sbDual = v.findViewById<SeekBar>(R.id.sbZoomDual)
        val sbTriple = v.findViewById<SeekBar>(R.id.sbZoomTriple)
        val tvSingle = v.findViewById<TextView>(R.id.tvZoomSingle)
        val tvFs = v.findViewById<TextView>(R.id.tvZoomFullscreen)
        val tvDual = v.findViewById<TextView>(R.id.tvZoomDual)
        val tvTriple = v.findViewById<TextView>(R.id.tvZoomTriple)

        fun zoomToProgress(f: Float): Int = Math.round((f - 0.5f) / 0.1f).coerceIn(0, 25)
        fun progressToZoom(p: Int): Float = (0.5f + p * 0.1f).coerceIn(0.5f, 3.0f)
        fun fmt(f: Float): String = String.format(java.util.Locale.US, "%.1f", f)

        fun bindZoom(sb: SeekBar, tv: TextView, value: Float) {
            sb.progress = zoomToProgress(value)
            tv.text = fmt(value)
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                    tv.text = fmt(progressToZoom(progress))
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        bindZoom(sbSingle, tvSingle, Prefs.zoomSingle(ctx))
        bindZoom(sbFs, tvFs, Prefs.zoomFullscreen(ctx))
        bindZoom(sbDual, tvDual, Prefs.zoomDual(ctx))
        bindZoom(sbTriple, tvTriple, Prefs.zoomTriple(ctx))

        // 循环录制阈值：固定容量（GB）或总容量百分比（无输入法车机，滑块调节）
        val rbLoopFixed = v.findViewById<RadioButton>(R.id.rbLoopFixed)
        val rbLoopPercent = v.findViewById<RadioButton>(R.id.rbLoopPercent)
        val sbLoop = v.findViewById<SeekBar>(R.id.sbLoop)
        val tvLoop = v.findViewById<TextView>(R.id.tvLoop)

        if (Prefs.loopMode(ctx) == Prefs.LOOP_PERCENT) rbLoopPercent.isChecked = true else rbLoopFixed.isChecked = true

        val fixedToProgress: (Int) -> Int = { it - 1 }   // 1..50 GB -> 0..49
        val progressToFixed: (Int) -> Int = { it + 1 }   // 0..49 -> 1..50 GB
        val pctToProgress: (Int) -> Int = { it - 5 }     // 5..50 %  -> 0..45
        val progressToPct: (Int) -> Int = { it + 5 }     // 0..45 -> 5..50 %

        fun refreshLoop() {
            if (rbLoopPercent.isChecked) {
                sbLoop.max = 45
                sbLoop.progress = pctToProgress(Prefs.loopPercent(ctx))
                tvLoop.text = Prefs.loopPercent(ctx).toString() + " %"
            } else {
                sbLoop.max = 49
                sbLoop.progress = fixedToProgress(Prefs.loopFixedGb(ctx))
                tvLoop.text = Prefs.loopFixedGb(ctx).toString() + " GB"
            }
        }
        refreshLoop()
        rbLoopFixed.setOnClickListener { if (!rbLoopFixed.isChecked) rbLoopFixed.isChecked = true; refreshLoop() }
        rbLoopPercent.setOnClickListener { if (!rbLoopPercent.isChecked) rbLoopPercent.isChecked = true; refreshLoop() }
        sbLoop.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                if (rbLoopPercent.isChecked) {
                    tvLoop.text = progressToPct(progress).toString() + " %"
                } else {
                    tvLoop.text = progressToFixed(progress).toString() + " GB"
                }
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        v.findViewById<Button>(R.id.btnZoomReset).setOnClickListener {
            bindZoom(sbSingle, tvSingle, Prefs.DEFAULT_ZOOM_SINGLE)
            bindZoom(sbFs, tvFs, Prefs.DEFAULT_ZOOM_FULLSCREEN)
            bindZoom(sbDual, tvDual, Prefs.DEFAULT_ZOOM_DUAL)
            bindZoom(sbTriple, tvTriple, Prefs.DEFAULT_ZOOM_TRIPLE)
            rbAspect169.isChecked = true
            rbLoopFixed.isChecked = true
            refreshLoop()
        }

        val swAuto = v.findViewById<Switch>(R.id.swAutoStart)
        swAuto.isChecked = Prefs.autoStart(ctx)

        // 开机自启（BOOT_COMPLETED / 车机 QUICKBOOT_POWERON）
        val swAutoBoot = v.findViewById<Switch>(R.id.swAutoBoot)
        swAutoBoot.isChecked = Prefs.autoBoot(ctx)

        // 桌面悬浮摄像头图标与后台保活已改为默认功能，不再提供开关

        // 档位自动化：三个彼此独立的开关
        val swGearStart = v.findViewById<Switch>(R.id.swGearStart)
        swGearStart.isChecked = Prefs.gearAutoStart(ctx)
        val swGearStopP = v.findViewById<Switch>(R.id.swGearStopP)
        swGearStopP.isChecked = Prefs.gearAutoStopOnP(ctx)
        val swFrontCam = v.findViewById<Switch>(R.id.swFrontCam)
        swFrontCam.isChecked = Prefs.frontCam(ctx)

        // 后台录制保活已改为默认功能（悬浮窗/副屏双策略自动降级）

        // 保活调试：开启后副屏透明点变红色呼吸闪烁点，肉眼验证保活窗口是否上屏
        val swDebugBlink = v.findViewById<Switch>(R.id.swDebugBlink)
        swDebugBlink.isChecked = Prefs.debugBlink(ctx)
        val btnOverlayPerm = v.findViewById<Button>(R.id.btnOverlayPerm)
        if (!com.mg4.camera.service.KeepAliveOverlay.granted(ctx) &&
            !com.mg4.camera.service.KeepAliveOverlay.hasSecondaryDisplay(ctx)
        ) {
            btnOverlayPerm.visibility = Button.VISIBLE
            btnOverlayPerm.setOnClickListener {
                try {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:${ctx.packageName}")
                        )
                    )
                } catch (_: Exception) {
                    Toast.makeText(ctx, "请到系统设置中授予\"显示在其他应用上层\"权限", Toast.LENGTH_LONG).show()
                }
            }
        }

        // 副屏（仪表/副驾屏）：开启=下发 request=0（副屏显示自己的正常界面），
        // 关闭=下发 request=1（副屏转入等待地图 Surface，百度地图禁用时会黑屏卡加载中）
        val swClusterSignal = v.findViewById<Switch>(R.id.swClusterSignal)
        swClusterSignal.isChecked = Prefs.clusterSignal(ctx)
        v.findViewById<Button>(R.id.btnClusterOn).setOnClickListener {
            com.mg4.camera.service.ClusterSignalBridge.enableSecondaryScreen(ctx)
            Toast.makeText(ctx, "已开启副屏", Toast.LENGTH_SHORT).show()
        }
        v.findViewById<Button>(R.id.btnClusterOff).setOnClickListener {
            com.mg4.camera.service.ClusterSignalBridge.disableSecondaryScreen(ctx)
            Toast.makeText(ctx, "已关闭副屏", Toast.LENGTH_SHORT).show()
        }

        // 悬浮图标位置复位：拖动把图标拖进状态栏后一键救回（拖动本身也有状态栏安全线）
        v.findViewById<Button>(R.id.btnResetFloatIcon).setOnClickListener {
            com.mg4.camera.service.FloatingCameraIcon.resetPosition(ctx)
            Toast.makeText(ctx, "已复位到状态栏下方默认位置", Toast.LENGTH_SHORT).show()
        }

        // 诊断区：默认**关闭**——关闭时不刷新、不统计、不显示，
        // 避免 1.5s 轮询在长时间运行中累积（计数与文本会一直增长）
        val tvDiag = v.findViewById<TextView>(R.id.tvDiag)
        val swDiag = v.findViewById<Switch>(R.id.swDiag)
        fun opState(name: String): String {
          return try {
            val mgr = ctx.getSystemService(AppOpsManager::class.java)
            // 部分车机 ROM 的字符串 checkOpNoThrow 实现会抛 IllegalArgumentException，
            // 改用隐藏 API stringToOp 取 int op code，再调用公开的整数重载。
            val m = AppOpsManager::class.java.getDeclaredMethod("stringToOp", String::class.java)
            m.isAccessible = true
            val op = m.invoke(null, name) as Int
            if (op < 0) return "N/A"
            val check = AppOpsManager::class.java.getDeclaredMethod(
                "checkOpNoThrow", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, String::class.java
            )
            check.isAccessible = true
            val mode = check.invoke(
                mgr, op, android.os.Process.myUid(), ctx.packageName
            ) as Int
            when (mode) {
                AppOpsManager.MODE_ALLOWED -> "allow"
                AppOpsManager.MODE_IGNORED -> "ignore"
                AppOpsManager.MODE_DEFAULT -> "default"
                else -> "denied"
            }
          } catch (e: Throwable) { "err:${e.javaClass.simpleName}" }
        }
        fun refreshDiag() {
            val boot = com.mg4.camera.service.AdbBootstrap
            val adb = com.mg4.camera.service.LocalAdb
            val overlay = try {
                android.provider.Settings.canDrawOverlays(ctx)
            } catch (_: Exception) { false }
            tvDiag.text = buildString {
                append("引导：").append(boot.lastStatus).append('\n')
                append("ADB：").append(if (boot.adbReady) "就绪" else "未就绪")
                    .append("  握手 ").append(adb.handshakeCount).append(" 次\n")
                append("授权等待：").append(if (adb.authorizationPending) "是（请在车机点“允许”）" else "否").append('\n')
                if (adb.lastError.isNotEmpty()) append("错误：").append(adb.lastError.take(90)).append('\n')
                append("悬浮窗权限：").append(if (overlay) "已授予" else "未授予").append('\n')
                // 前台判定是图标显隐的唯一开关：若"前台=是"却看不到 App 界面，
                // 说明有常驻 Activity（如副屏占位页）被误算进前台（v4.2 已排除）
                append("图标：")
                    .append(if (com.mg4.camera.service.FloatingCameraIcon.isShowing()) "显示中" else "未显示")
                    .append("  前台=")
                    .append(if (com.mg4.camera.service.AppForeground.isForeground) "是" else "否")
                    .append(" [")
                    .append(com.mg4.camera.service.AppForeground.activeNames())
                    .append("]\n")
                append("AppOps：ALERT=").append(opState("SYSTEM_ALERT_WINDOW"))
                    .append("  RUN_BG=").append(opState("RUN_IN_BACKGROUND")).append('\n')
                append("无障碍：").append(com.mg4.camera.service.AdbBootstrap.accessibilityState(ctx))
                    .append("（服务").append(if (com.mg4.camera.service.Mg4AccessibilityService.connected)
                        "已连接" else "未连接").append("）\n")
                append("档位：").append(com.mg4.camera.service.VehicleSignal.lastRaw.take(90)).append('\n')
                append("副屏：Display ").append(com.mg4.camera.service.ClusterKeepAliveActivity.lastDisplayId)
                    .append("  通道=").append(com.mg4.camera.service.ClusterSignalBridge.lastChannel)
                    .append('\n')
                append("副屏信号：").append(com.mg4.camera.service.ClusterSignalBridge.lastStatus.take(80))
                    .append('\n')
                // 直连系统 MultiDisplay 通道状态：不依赖 naviservice 的关键路径
                append("直连 MultiDisplay：")
                    .append(com.mg4.camera.service.ClusterSignalBridge.directDetail.take(80))
            }
        }
        fun stopDiagTick() {
            diagRunnable?.let { diagHandler.removeCallbacks(it) }
            diagRunnable = null
        }

        fun applyDiag(enabled: Boolean) {
            if (enabled) {
                tvDiag.visibility = View.VISIBLE
                refreshDiag()
                stopDiagTick()
                val tick = object : Runnable {
                    override fun run() {
                        if (!isAdded) return
                        refreshDiag()
                        diagHandler.postDelayed(this, 1500L)
                    }
                }
                diagRunnable = tick
                diagHandler.postDelayed(tick, 1500L)
            } else {
                // 关闭即停止刷新并把之前的数据清零（计数、错误、文本全部归零）
                stopDiagTick()
                tvDiag.text = ""
                tvDiag.visibility = View.GONE
                com.mg4.camera.service.LocalAdb.resetDiagnostics()
            }
        }

        swDiag.isChecked = Prefs.diagEnabled(ctx)
        applyDiag(swDiag.isChecked)
        swDiag.setOnCheckedChangeListener { _, checked ->
            Prefs.setDiagEnabled(ctx, checked)
            applyDiag(checked)
        }

        v.findViewById<Button>(R.id.btnRetryAuth).setOnClickListener {
            com.mg4.camera.service.AdbBootstrap.retry(ctx)
            Toast.makeText(ctx, "已重新开始授权流程", Toast.LENGTH_SHORT).show()
            if (swDiag.isChecked) refreshDiag()
        }
        v.findViewById<Button>(R.id.btnImportKey).setOnClickListener {
            try {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    },
                    REQ_IMPORT_KEY
                )
            } catch (e: Exception) {
                Toast.makeText(ctx, "无法打开文件选择器：${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        v.findViewById<Button>(R.id.btnApply).setOnClickListener {
            // 相机勾选为空（或未检测到摄像头）时保留原选择，其余设置照常保存
            val chosen = boxes.filter { it.value.isChecked }.keys
            val toSave: Collection<String> = if (chosen.isEmpty()) {
                Prefs.selectedCameras(ctx)
            } else {
                chosen
            }
            val okCameras = Prefs.setSelectedCameras(ctx, toSave)
            val okRes = Prefs.setResolution(ctx, if (rb480.isChecked) Prefs.RES_480 else Prefs.RES_720)
            val okAuto = Prefs.setAutoStart(ctx, swAuto.isChecked) &&
                    Prefs.setAutoBoot(ctx, swAutoBoot.isChecked) &&
                    Prefs.setDebugBlink(ctx, swDebugBlink.isChecked)
            val okGear = Prefs.setGearAutoStart(ctx, swGearStart.isChecked) &&
                    Prefs.setGearAutoStopOnP(ctx, swGearStopP.isChecked) &&
                    Prefs.setFrontCam(ctx, swFrontCam.isChecked)
            // 副屏：启动时自动开启
            val okCluster = Prefs.setClusterSignal(ctx, swClusterSignal.isChecked)

            // 画面缩放：直接取滑块值（0.5~3.0，步进 0.1）
            val okZoom = Prefs.setZoomSingle(ctx, progressToZoom(sbSingle.progress)) &&
                    Prefs.setZoomFullscreen(ctx, progressToZoom(sbFs.progress)) &&
                    Prefs.setZoomDual(ctx, progressToZoom(sbDual.progress)) &&
                    Prefs.setZoomTriple(ctx, progressToZoom(sbTriple.progress))
            val okAspect = Prefs.setAspect(
                ctx,
                if (rbAspect43.isChecked) Prefs.ASPECT_43 else Prefs.ASPECT_169
            )
            val loopMode = if (rbLoopPercent.isChecked) Prefs.LOOP_PERCENT else Prefs.LOOP_FIXED
            val okLoop = Prefs.setLoopMode(ctx, loopMode) &&
                    (if (rbLoopPercent.isChecked) Prefs.setLoopPercent(ctx, progressToPct(sbLoop.progress))
                     else Prefs.setLoopFixedGb(ctx, progressToFixed(sbLoop.progress)))

            if (okCameras && okRes && okAuto && okGear && okCluster && okZoom && okAspect && okLoop) {
                Toast.makeText(ctx, "设置已保存", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "设置保存失败，请重试", Toast.LENGTH_LONG).show()
            }
            (activity as? SettingsCallback)?.onSettingsApplied()
            dismiss()
        }

        // 包一层 ScrollView，横屏高度不足时可滚动
        val scroll = ScrollView(ctx)
        scroll.addView(v)

        return AlertDialog.Builder(ctx)
            .setTitle("设置")
            .setView(scroll)
            .create()
    }
}
