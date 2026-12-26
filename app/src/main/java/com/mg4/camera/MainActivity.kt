package com.mg4.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.text.format.Formatter
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import com.mg4.camera.camera.CameraRecorder
import com.mg4.camera.camera.CameraScanner
import com.mg4.camera.camera.RecordingHub
import com.mg4.camera.camera.RecordingManager
import com.mg4.camera.service.RecordingService
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity(), RecordingManager.Listener, SettingsCallback {

    companion object {
        /**
         * 旋转校准量：标准公式为 (sensor - display)。
         * 车机实测（2026-10-30）画面需再顺时针旋转 90°，故校准量由 270 修正为 0。
         * 若个别机型仍偏转，可微调此值（+90 为顺时针 90°）。
         */
        const val ROTATION_CALIBRATION = 0

        /** 未录制时切入后台：延迟多久释放摄像头（毫秒） */
        const val BG_RELEASE_DELAY_MS = 3000L

        /**
         * 自动开始录制的延时（毫秒）。
         * App 启动到获取多路摄像头信号需要一定时间，且启动期硬件负载高，
         * 立即开录有小概率导致某路 cam 无法打开而报 error，故延时等待就绪。
         */
        const val AUTO_START_DELAY_MS = 3000L

        /** 由 RecordingService 粘性重启时携带：进程被杀后自动恢复录制 */
        const val EXTRA_RESUME_RECORDING = "extra_resume_recording"
    }

    private lateinit var storage: StorageManager
    private lateinit var manager: RecordingManager

    private val previewViews = LinkedHashMap<String, TextureView>()
    private val recDots = LinkedHashMap<String, View>()
    private val labels = LinkedHashMap<String, TextView>()

    /** 每路摄像头的元数据（传感器方向 / 是否镜像），用于预览变换 */
    private val camMeta = HashMap<String, CameraScanner.Info>()

    private lateinit var btnRecord: ImageButton
    private lateinit var btnPause: ImageButton
    private lateinit var tvStatus: TextView

    private val selectedIds: List<String> get() = Prefs.selectedCameras(this)

    /** 进程被杀后由服务粘性重启拉起：就绪后延时自动恢复录制 */
    private var resumeRequested = false

    /** 本次会话是否已弹过电池优化白名单引导（避免反复打扰） */
    private var batteryPromptShown = false

    // ---------------- 全屏预览 ----------------
    private lateinit var fsOverlay: View
    private lateinit var fsPreview: TextureView
    private lateinit var fsLabel: TextView
    private lateinit var fsRecDot: View
    private var fullscreenId: String? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) {
                initIfNeeded()
            } else {
                Toast.makeText(this, R.string.need_camera_permission, Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 前台/后台追踪：App 在前台不显示导航栏相机悬浮图标，退到后台才显示
        com.mg4.camera.service.AppForeground.install(application)
        resumeRequested = intent?.getBooleanExtra(EXTRA_RESUME_RECORDING, false) ?: false
        // Activity 被系统回收后重建（从悬浮窗图标/通知回到 App 的常见路径）：
        // 录制服务仍在跑说明此前正在录制，标记强制恢复，避免录像被无声中断
        if (!resumeRequested && RecordingService.running) {
            resumeRequested = true
            android.util.Log.i(
                "MG4Lifecycle",
                "Activity 重建时录制服务仍在运行，标记强制恢复录制"
            )
        }

        storage = RecordingHub.storage(this)
        manager = RecordingHub.manager(this)
        manager.listener = this

        tvStatus = findViewById(R.id.tvStatus)
        tvStatus.text = ""
        btnRecord = findViewById(R.id.btnRecord)
        btnPause = findViewById(R.id.btnPause)

        // 副屏：App 启动即下发 request=0，让副屏直接显示自己的正常界面，
        // 不再依赖已禁用的百度地图（实测 request=1 会让副屏黑屏卡"加载中"）
        if (Prefs.clusterSignal(this)) {
            com.mg4.camera.service.ClusterSignalBridge.enableSecondaryScreen(this)
        }

        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                SettingsSheet().show(supportFragmentManager, "settings")
            } else {
                requestPermissions()
            }
        }

        findViewById<ImageButton>(R.id.btnPlayback).setOnClickListener {
            // 进入回放前先停止录制
            if (manager.isRecording) stopRecording()
            startActivity(Intent(this, com.mg4.camera.playback.PlaybackActivity::class.java))
        }

        findViewById<ImageButton>(R.id.btnPermissions).setOnClickListener {
            startActivity(Intent(this, com.mg4.camera.permissions.PermissionsActivity::class.java))
        }

        btnRecord.setOnClickListener {
            if (!manager.isRecording) startRecording() else stopRecording()
        }
        btnPause.setOnClickListener {
            if (manager.isPaused) {
                manager.resumeAll()
                tvStatus.setText(R.string.recording)
            } else if (manager.isRecording) {
                manager.pauseAll()
                tvStatus.setText(R.string.paused)
            }
        }

        // 容量显示：开新分段前 StorageManager 会触发回调（可能来自摄像头后台线程）
        storage.usageListener = {
            clockHandler.post { refreshCapacity() }
        }
        refreshCapacity()

        initFullscreenOverlay()

        // 启动引导：自动开启网络 ADB → AppOps/权限自授权；完成后再放行自动录制
        com.mg4.camera.service.AdbBootstrap.addCallback(bootstrapCallback)
        com.mg4.camera.service.AdbBootstrap.initialize(this)

        // 导航栏相机图标不在启动时显示：前台由 AppForeground 保持隐藏，
        // 首次显示由 App 退到后台（onActivityStopped 计数归零）时触发

        requestPermissions()

        // 档位监听：非 P 档自动开录 / P 档自动停录 / 前摄进程切换
        com.mg4.camera.service.VehicleSignal.addListener(gearListener)
        com.mg4.camera.service.VehicleSignal.start(this)
    }

    /** ADB/权限准备完成后：补做前摄切换与挂起的自动录制 */
    private val bootstrapCallback = object : com.mg4.camera.service.AdbBootstrap.Callback {
        override fun onReady(adbReady: Boolean) {
            com.mg4.camera.service.FactoryDvr.resync(Prefs.frontCam(this@MainActivity))
            // 自授权完成后悬浮窗权限才真正生效；前台不显示，仅在后台补一次
            if (!com.mg4.camera.service.AppForeground.isForeground) {
                com.mg4.camera.service.FloatingCameraIcon.refresh(this@MainActivity)
            }
            flushPendingAutoStart()
        }
    }

    /**
     * 档位变化回调：三个独立开关各司其职。
     * - 非 P 档自动开始录制（R / N / D 等所有已识别档位）
     * - P 档自动停止录制（与上一项独立）
     * - 启用前摄：行驶档 force-stop 原厂 DVR 进程，P 档重新拉起
     */
    private val gearListener = object : com.mg4.camera.service.VehicleSignal.GearListener {
        override fun onGear(gear: com.mg4.camera.service.VehicleSignal.Gear) {
            val startOnNonP = Prefs.gearAutoStart(this@MainActivity)
            val stopOnP = Prefs.gearAutoStopOnP(this@MainActivity)
            val frontCam = Prefs.frontCam(this@MainActivity)
            if (!startOnNonP && !stopOnP && !frontCam) return

            val isP = gear == com.mg4.camera.service.VehicleSignal.Gear.P
            val known = gear != com.mg4.camera.service.VehicleSignal.Gear.UNKNOWN
            // 前摄归属切换只在档位状态改变时执行，避免每秒重复操作
            com.mg4.camera.service.FactoryDvr.onGear(!isP && known, frontCam)

            if (isP) {
                // 回到 P 档：撤销挂起 AND 已排队的开录任务，否则 3 秒后仍会误开录
                pendingAutoForce = null
                lifecycleHandler.removeCallbacks(autoStartTask)
                gearForceStart = false
                if (stopOnP && manager.isRecording) stopRecording()
                return
            }
            if (!known || !startOnNonP) return
            if (manager.isRecording) {
                // 暂停中切入行驶档：自动恢复，不重复开一路新录制
                if (manager.isPaused) {
                    manager.resumeAll()
                    tvStatus.setText(R.string.recording)
                    updateButtons()
                }
                return
            }
            if (selectedIds.isEmpty() || !storage.hasStorage()) return
            // 非 P 档：绕过"启动自动录制"开关，但仍等待 ADB 权限写入完成
            maybeAutoStart(force = true)
        }
    }

    // -------------------------------------------------- 标题旁实时时间

    private val clockHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val clockFormat = java.text.SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", java.util.Locale.US)
    private val clockTick = object : Runnable {
        override fun run() {
            findViewById<android.widget.TextView>(R.id.tvClock)?.text =
                clockFormat.format(java.util.Date())
            clockHandler.postDelayed(this, 1000L)
        }
    }

    // ---------------- 前后台切换：未录制时后台释放摄像头 ----------------

    private val lifecycleHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 是否处于前台（用于抑制后台时的错误气泡） */
    private var resumed = false

    /** 后台释放后置 true，回到前台时据此重建摄像头会话 */
    private var camsReleased = false

    private val bgReleaseTask = Runnable {
        if (!manager.isRecording) {
            manager.stopAll()
            manager.releaseAll()
            camsReleased = true
            android.util.Log.i("MG4Lifecycle", "App 后台超过 ${BG_RELEASE_DELAY_MS / 1000} 秒且未在录制，已释放全部摄像头")
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        clockTick.run()
        // 回到前台：移除透明保活窗口（导航栏图标常驻，不隐藏）；取消后台释放；
        // 若摄像头已被释放则重新获取信号
        com.mg4.camera.service.KeepAliveOverlay.hide(this)
        lifecycleHandler.removeCallbacks(bgReleaseTask)
        if (camsReleased) {
            camsReleased = false
            if (manager.isRecording) {
                // 后台期间已由档位/恢复逻辑重新开录，此时重建会话会把录像打断，
                // 直接跳过（预览 Surface 由 TextureView 回调自行重绑）
                android.util.Log.i(
                    "MG4Lifecycle",
                    "回前台时仍在录制，跳过会话重建以避免中断录像"
                )
            } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                reacquireCameras()
            }
        }
        // 后台期间录制被重启过（例如未录制退后台 3s 后摄像头被释放，随后档位触发在后台
        // 重新开录）：当前 CameraRecorder 是新建的，没有预览面，而本 Activity 的
        // TextureView 从未销毁、不会再回调 onSurfaceTextureAvailable——不补绑的话
        // 画面就停在被释放前的最后一帧。回前台统一按当前可见预览面幂等重绑一次
        // （同一 SurfaceTexture 已经绑着的路直接跳过，不会重建会话）。
        rebindVisiblePreviews()
        // 状态文字与实际录制状态对齐（此前出现过"录像已断但顶部仍显示录制中"）
        syncRecordingUi()
    }

    /**
     * 回前台兜底：把当前可见的预览 TextureView（网格或全屏层）重新绑定到录制器。
     * 已经绑定同一 SurfaceTexture 的路由 CameraRecorder.startPreview 幂等跳过。
     */
    private fun rebindVisiblePreviews() {
        val fsId = fullscreenId
        previewViews.forEach { (id, tv) ->
            if (id == fsId) return@forEach
            if (!tv.isAvailable) return@forEach
            val st = tv.surfaceTexture ?: return@forEach
            val ps = manager.previewSizeOf(id)
            st.setDefaultBufferSize(ps.width, ps.height)
            applyTransformIfNeeded(tv, id)
            manager.bindPreview(id, Surface(st), st)
        }
        if (fsId != null && ::fsPreview.isInitialized && fsPreview.isAvailable) {
            val st = fsPreview.surfaceTexture ?: return
            val ps = manager.previewSizeOf(fsId)
            st.setDefaultBufferSize(ps.width, ps.height)
            applyTransformIfNeeded(fsPreview, fsId)
            manager.bindPreview(fsId, Surface(st), st)
        }
    }

    /** 把顶部状态文字 / 按钮 / 悬浮窗红点同步为 manager 的真实状态 */
    private fun syncRecordingUi() {
        if (manager.isRecording) {
            tvStatus.setText(R.string.recording)
        } else {
            tvStatus.text = ""
        }
        syncRecIndicators()
        updateButtons()
    }

    /**
     * 按录制器当前状态刷新每格录制红点（及全屏层红点）。
     * Activity 被系统回收后重建（长时间后台录制后从悬浮窗回来常见）：新视图默认
     * recDot=gone，而录制状态早已进入 RECORDING、不会再触发 onStateChanged，
     * 不主动对齐就会"录像在录但预览框没有红点"。
     */
    private fun syncRecIndicators() {
        previewViews.keys.forEach { id ->
            val vis = if (manager.stateOf(id) == CameraRecorder.State.RECORDING)
                View.VISIBLE else View.GONE
            recDots[id]?.visibility = vis
        }
        val fsId = fullscreenId
        if (fsId != null && ::fsRecDot.isInitialized) {
            fsRecDot.visibility = recDots[fsId]?.visibility ?: View.GONE
        }
    }

    override fun onPause() {
        resumed = false
        clockHandler.removeCallbacks(clockTick)
        // 导航栏相机图标常驻（App 存活即显示），切后台不再额外处理
        if (manager.isRecording) {
            // 录制中切后台：1 像素透明窗口（悬浮窗或副屏 Presentation）把进程
            // 提升到"可见"级，防止被杀。此为默认保活能力，不再提供开关
            com.mg4.camera.service.KeepAliveOverlay.show(this)
        } else if (!isFinishing) {
            // 未录制时切入后台：延迟 3 秒释放全部摄像头，
            // 避免车机平台主动停 cam 后 App 收不到信号而误报错误
            lifecycleHandler.postDelayed(bgReleaseTask, BG_RELEASE_DELAY_MS)
        }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // singleTask：服务粘性重启拉起时走这里，标记恢复录制
        if (intent?.getBooleanExtra(EXTRA_RESUME_RECORDING, false) == true) {
            resumeRequested = true
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                initIfNeeded()
            }
        }
    }

    /** 车机无手势返回/返回键：隐藏状态栏与导航栏，实现全屏沉浸 */
    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** 初始化全屏预览层（点击某个预览格进入） */
    private fun initFullscreenOverlay() {
        fsOverlay = findViewById(R.id.fullscreenOverlay)
        fsPreview = findViewById(R.id.fsPreview)
        fsLabel = findViewById(R.id.fsLabel)
        fsRecDot = findViewById(R.id.fsRecDot)

        fsPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                val id = fullscreenId ?: return
                val ps = manager.previewSizeOf(id)
                st.setDefaultBufferSize(ps.width, ps.height)
                applyTransformIfNeeded(fsPreview, id)
                manager.bindPreview(id, Surface(st), st)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                fullscreenId?.let { applyTransformIfNeeded(fsPreview, it) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                fullscreenId?.let {
                    manager.unbindPreview(it)
                    appliedTransformFor.remove("${it}#${System.identityHashCode(fsPreview)}")
                }
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                fullscreenId?.let { applyTransformIfNeeded(fsPreview, it) }
            }
        }

        findViewById<ImageButton>(R.id.btnFsBack).setOnClickListener { exitFullscreen() }

        // 反向切换：已进入单路放大界面后再点一下画面，直接回到网格主界面
        // （与点击预览格进入互为反向，左上角返回按钮仍然有效）
        fsPreview.setOnClickListener { exitFullscreen() }
    }

    /** 进入某路全屏预览 */
    private fun enterFullscreen(id: String) {
        if (fullscreenId == id && fsOverlay.visibility == View.VISIBLE) return
        // 若已在别的路全屏，先把旧路切回网格
        val prevId = fullscreenId
        fullscreenId = id
        if (prevId != null && prevId != id) rebindGridPreview(prevId)
        fsLabel.text = "CAM $id"
        fsRecDot.visibility = recDots[id]?.visibility ?: View.GONE
        fsOverlay.visibility = View.VISIBLE
        // 网格里该路的 TextureView 仍持有 Surface，但会话将切到全屏 Surface；
        // 全屏 TextureView 就绪后在 onSurfaceTextureAvailable 里绑定
        if (fsPreview.isAvailable) {
            val st = fsPreview.surfaceTexture ?: return
            val ps = manager.previewSizeOf(id)
            st.setDefaultBufferSize(ps.width, ps.height)
            applyPreviewTransform(fsPreview, id)
            manager.bindPreview(id, Surface(st), st)
        }
    }

    /** 退出全屏，把该路画面切回网格 TextureView */
    private fun exitFullscreen() {
        val id = fullscreenId ?: return
        fullscreenId = null
        fsOverlay.visibility = View.GONE
        rebindGridPreview(id)
    }

    /** 把某路画面重新绑定到网格里的 TextureView */
    private fun rebindGridPreview(id: String) {
        val tv = previewViews[id] ?: return
        val st = tv.surfaceTexture ?: return
        if (tv.isAvailable) {
            val ps = manager.previewSizeOf(id)
            st.setDefaultBufferSize(ps.width, ps.height)
            applyPreviewTransform(tv, id)
            manager.bindPreview(id, Surface(st), st)
        }
    }

    private fun requestPermissions() {
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.CAMERA)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)

        if (needed.isEmpty()) {
            initIfNeeded()
        } else {
            permLauncher.launch(needed.toTypedArray())
        }
    }

    private fun initIfNeeded() {
        // Activity 首次初始化 / 被回收后重建：已经在跑的录制会话保持不动
        reacquireCameras(keepActiveRecording = true)
        // 启动时不再强制设置存储位置；仅在开始录制时提示
        // 进程被杀恢复（resumeRequested）时绕过自动录制开关强制调度
        maybeAutoStart(force = resumeRequested)
        resumeRequested = false
    }

    /** （重新）采集摄像头元数据并重建预览，重新打开全部摄像头会话 */
    private fun reacquireCameras(keepActiveRecording: Boolean = false) {
        // 采集每路摄像头的传感器方向 / 镜像信息
        camMeta.clear()
        CameraScanner.detect(this).forEach { camMeta[it.id] = it }
        buildPreviews(keepActiveRecording)
    }

    /**
     * 重建预览网格。
     *
     * @param keepActiveRecording true = 只为重建 UI（Activity 被回收后重新进入），
     *        正在跑的录制会话必须原样保留——只解绑旧预览面，新 TextureView 上线后由
     *        Surface 回调重新绑定；false = 设置变更/主动重开，需要拆会话重建。
     */
    private fun buildPreviews(keepActiveRecording: Boolean = false) {
        // 重建预览会销毁全部录制会话：记录重建前是否在录，重建后自动接续，
        // 避免"回前台刷新界面把录像打断"
        val wasRecording = manager.isRecording
        val keepRecording = wasRecording && keepActiveRecording
        if (keepRecording) {
            // 录制宿主在进程级（RecordingHub），UI 重建不动会话，只把旧预览面摘掉
            manager.detachAllPreviewsKeepRecording()
        } else {
            manager.stopAll()
            manager.releaseAll()
        }
        // 重建会重置全部会话，全屏层一并复位
        fullscreenId = null
        fsOverlay.visibility = View.GONE
        val grid = findViewById<GridLayout>(R.id.gridPreviews)
        grid.removeAllViews()
        previewViews.clear()
        recDots.clear()
        labels.clear()

        // 四宫格顺序：CAM 1、2、3、0 —— CAM 0 固定最后一个格子（右下角）。
        // 其余路按数字升序；非数字 id 排末尾。
        val ids = selectedIds.sortedWith(
            compareBy<String> { (it.toIntOrNull() ?: Int.MAX_VALUE) == 0 }
                .thenBy { it.toIntOrNull() ?: Int.MAX_VALUE }
        )
        if (ids.isEmpty()) {
            Toast.makeText(this, "请在右下角设置中选择摄像头", Toast.LENGTH_SHORT).show()
            if (wasRecording) {
                // 没有可用摄像头就无法继续录制：把状态文字与服务一并收尾，避免"假录制"
                com.mg4.camera.service.RecordingService.start(this, false)
                tvStatus.text = ""
            }
            updateButtons()
            return
        }
        val density = resources.displayMetrics.density
        for (id in ids) {
            val v = layoutInflater.inflate(R.layout.item_preview, grid, false)
            val lp = GridLayout.LayoutParams()
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            lp.width = 0
            lp.height = 0
            val m = (3 * density).toInt()
            lp.setMargins(m, m, m, m)
            v.layoutParams = lp

            val tv = v.findViewById<TextureView>(R.id.preview)
            val dot = v.findViewById<View>(R.id.recDot)
            val label = v.findViewById<TextView>(R.id.label)
            label.text = "CAM $id"
            label.setTextColor(0xFFB0BEC5.toInt())
            grid.addView(v)
            previewViews[id] = tv
            recDots[id] = dot
            labels[id] = label

            // 点击预览格 -> 该路全屏预览
            v.setOnClickListener { enterFullscreen(id) }

            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    // 该路正处于全屏时，画面由全屏 TextureView 持有，网格不抢占
                    if (fullscreenId == id) return
                    val ps = manager.previewSizeOf(id)
                    st.setDefaultBufferSize(ps.width, ps.height)
                    applyTransformIfNeeded(tv, id)
                    manager.bindPreview(id, Surface(st), st)
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    if (fullscreenId == id) return
                    applyTransformIfNeeded(tv, id)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    manager.unbindPreview(id)
                    appliedTransformFor.remove("${id}#${System.identityHashCode(tv)}")
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                    // 布局与 Surface 就绪时序不确定，逐帧做尺寸守卫，保证变换最终收敛
                    if (fullscreenId != id) applyTransformIfNeeded(tv, id)
                }
            }

            // 视图尺寸变化（布局完成/格子重排）时立即重应用变换
            tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (fullscreenId != id) applyTransformIfNeeded(tv, id)
            }
        }
        // 布局完成后按 16:9 计算每格尺寸（数量多时自动缩放到一页内）。
        // doOnLayout 处理首次布局；grid.post 保证"应用设置"等重复构建时必然重算
        //（grid 已布局后 doOnLayout 不再触发）。
        grid.doOnLayout { layoutPreviews() }
        grid.post { layoutPreviews() }
        // 重建前在录制：会话已被 releaseAll 清掉，这里重新拉起录制（新分段接续）
        if (keepRecording) {
            // 会话全程没断：只对齐状态文字，新预览面由 TextureView 回调自动重绑
            tvStatus.setText(R.string.recording)
            android.util.Log.i("MG4Lifecycle", "预览重建（保留会话），录制未中断（${ids.size} 路）")
        } else if (wasRecording) {
            manager.startAll(ids)
            tvStatus.setText(R.string.recording)
            android.util.Log.i("MG4Lifecycle", "预览重建后恢复录制（${ids.size} 路）")
        }
        syncRecIndicators()
        updateButtons()
    }

    /**
     * 预览变换：按摄像头传感器方向旋转 + 前置镜像 + 缩放。
     * 全屏/单路 contain 完整显示；双路/三路 cover 按档位裁掉鱼眼黑边。
     * @return false 表示缺少摄像头元数据，未能应用（调用方应稍后重试）
     */
    private fun applyPreviewTransform(tv: TextureView, id: String): Boolean {
        // 元数据兜底：camMeta 缺失时直接查 CameraManager（此前曾在部分多路组合下
        // 因元数据缺失导致变换从未生效、画面按原始缓冲拉伸、鱼眼黑边全部外露）
        val meta = camMeta.getOrPut(id) {
            com.mg4.camera.camera.CameraScanner.infoOf(this, id) ?: return false
        }
        val vw = tv.width.toFloat()
        val vh = tv.height.toFloat()
        if (vw <= 0f || vh <= 0f) return false

        val ps = manager.previewSizeOf(id)
        val bufferW = ps.width.toFloat()
        val bufferH = ps.height.toFloat()
        @Suppress("DEPRECATION")
        val displayRot = windowManager.defaultDisplay.rotation * 90
        // 画面相对当前显示方向需要旋转的角度。
        // 标准公式为 (sensor - display)，车机实测需顺时针修正 90°（校准量 0）；
        // 若个别机型仍偏转，可微调 ROTATION_CALIBRATION。
        val rot = ((meta.sensorOrientation - displayRot + ROTATION_CALIBRATION) % 360 + 360) % 360

        // 旋转后内容的有效宽高
        val swapped = rot == 90 || rot == 270
        val contentW = if (swapped) bufferH else bufferW
        val contentH = if (swapped) bufferW else bufferH

        // 缩放策略（分档倍率在设置中由用户独立调节，Prefs 默认：
        // 单路 0.8 / 全屏 0.7 / 双路 1.3 / 三路 2.0）：
        //   全屏/单路 → contain（完整显示缓冲）为基准；双路/三路 → cover（铺满）为基准
        val n = max(previewViews.size, 1)
        val contain = fullscreenId == id || n <= 1
        val zoom = when {
            fullscreenId == id -> Prefs.zoomFullscreen(this)
            n <= 1 -> Prefs.zoomSingle(this)
            n == 2 -> Prefs.zoomDual(this)
            else -> Prefs.zoomTriple(this)
        }
        android.util.Log.i("MG4Preview", "cam=$id sensor=${meta.sensorOrientation} display=$displayRot rot=$rot buf=${bufferW}x$bufferH view=${vw}x$vh n=$n contain=$contain zoom=$zoom")

        val matrix = android.graphics.Matrix()
        val cx = vw / 2f
        val cy = vh / 2f
        // contain（min）：完整显示整个缓冲，绝不裁切画面；
        // cover（max）：铺满格子，再按档位放大裁掉鱼眼黑边（绝不拉伸）
        val base = if (contain) min(vw / contentW, vh / contentH) else max(vw / contentW, vh / contentH)
        val scale = base * zoom
        matrix.setScale(scale, scale, cx, cy)
        matrix.postRotate(rot.toFloat(), cx, cy)
        if (meta.mirror) matrix.preScale(-1f, 1f, cx, cy) // 视图空间水平镜像（旋转后仍为左右翻转）
        tv.setTransform(matrix)
        return true
    }

    /** 已应用变换的视图尺寸标记（tag -> "宽x高"），避免每帧重复计算 */
    private val appliedTransformFor = HashMap<String, String>()

    /**
     * 仅在视图尺寸变化时应用变换。
     * 布局与 Surface 就绪的时序在多路摄像头下不确定（曾导致 3 路小窗变换未生效、
     * 黑边偏大），故在每一帧回调里做尺寸守卫重应用；仅当变换真正成功时才记录
     * 标记，失败（元数据缺失等）下一帧自动重试，保证最终收敛。
     */
    private fun applyTransformIfNeeded(tv: TextureView, id: String): Boolean {
        if (tv.width <= 0 || tv.height <= 0) return false
        val key = "${tv.width}x${tv.height}"
        val tag = "${id}#${System.identityHashCode(tv)}"
        if (appliedTransformFor[tag] == key) return true
        val ok = applyPreviewTransform(tv, id)
        if (ok) appliedTransformFor[tag] = key
        return ok
    }

    /**
     * 计算 16:9 预览格布局：
     * 每格严格 16:9，在可用区域内选择能容纳的最大格径向方案（列×行），
     * 格子在单元格内居中，保证全部显示在一页内且画面不变形。
     */
    private fun layoutPreviews() {
        val grid = findViewById<GridLayout>(R.id.gridPreviews) ?: return
        val w = grid.width
        val h = grid.height
        if (w == 0 || h == 0) return
        val n = previewViews.size
        if (n == 0) return

        val density = resources.displayMetrics.density
        val margin = (3 * density).toInt()

        var bestCols = 1
        var bestW = 0
        var bestH = 0
        var bestArea = -1f
        // 四路强制 2×2 宫格：保证 CAM 0（排序后的最后一格）固定在右下角
        if (n == 4) {
            val maxW = (w - margin * 4).toFloat() / 2
            val maxH = (h - margin * 4).toFloat() / 2
            if (maxW > 0f && maxH > 0f) {
                val ih = minOf(maxH, maxW * 9f / 16f)
                bestCols = 2
                bestH = ih.toInt()
                bestW = (ih * 16f / 9f).toInt()
            }
        } else for (cols in 1..n) {
            val rows = ceil(n.toDouble() / cols).toInt()
            // 只考虑"无空洞"排布（整除或单行），避免出现
            // "最后一行只有 1 格、右侧大面积空白"的难看布局（如 3 路 2x2）
            if (rows != 1 && cols * rows != n) continue
            val maxW = (w - margin * 2 * cols).toFloat() / cols
            val maxH = (h - margin * 2 * rows).toFloat() / rows
            if (maxW <= 0f || maxH <= 0f) continue
            // 在 maxW × maxH 内取最大 16:9 格
            val ih = minOf(maxH, maxW * 9f / 16f)
            val iw = ih * 16f / 9f
            val area = iw * ih * n // n 个格子的总有效画面面积
            if (area > bestArea) {
                bestArea = area
                bestCols = cols
                bestH = ih.toInt()
                bestW = iw.toInt()
            }
        }
        if (bestW <= 0 || bestH <= 0) return

        // 关键：GridLayout 的列数必须与选中方案一致（XML 里写死 2 会导致多出的格子
        // 被挤到下一行、超出容器被裁剪成扁条）
        grid.columnCount = bestCols
        for (i in 0 until grid.childCount) {
            val child = grid.getChildAt(i)
            val lp = child.layoutParams as? GridLayout.LayoutParams ?: continue
            lp.width = bestW
            lp.height = bestH
            lp.setMargins(margin, margin, margin, margin)
            lp.setGravity(Gravity.CENTER)
            child.layoutParams = lp
        }
        grid.requestLayout()
        // 格子尺寸变化后重新应用画面变换（旋转/缩放依赖视图尺寸）。
        // requestLayout 是异步的，post 到下一轮布局完成后再计算；
        // 之后仍由 onSurfaceTextureUpdated 的守卫逐帧兜底收敛
        appliedTransformFor.clear()
        grid.post {
            previewViews.forEach { (id, tv) ->
                if (fullscreenId != id) applyTransformIfNeeded(tv, id)
            }
        }
    }

    // -------------------------------------------------- App 内存储位置选择

    /**
     * 存储位置选择：内建文件夹浏览器。
     * 顶层直接列出所有已挂载存储卷（自动识别外置硬盘，UUID 随机变化无影响），
     * 支持进入子目录、返回上级、当前目录下新建文件夹，并提供手动输入路径兜底。
     * 注意：部分系统目录（如 /storage）受限制无法 listFiles 枚举，
     * 故顶层用 StorageManager.listVolumes() 的实时枚举结果，不依赖 File.listFiles。
     * 选定后实际使用 <所选目录>/Carsight 作为录像根目录。
     */
    private fun showStorageDialog() {
        val ctx = this

        // 当前浏览目录；null = 顶层（列出所有挂载卷）
        var current: File? = null
        var navRows: List<Pair<String, File?>> = emptyList()

        val listView = android.widget.ListView(ctx).apply {
            // 显式深色背景：即使系统为浅色模式，对话框内列表也保持深色可读
            setBackgroundColor(0xFF1A1F26.toInt())
            divider = null
        }
        val adapter = android.widget.ArrayAdapter<String>(ctx, R.layout.item_dialog_row)
        listView.adapter = adapter

        val tvPath = TextView(ctx).apply {
            setPadding(64, 24, 64, 16)
            setTextIsSelectable(false)
            setTextColor(0xFFFFFFFF.toInt())
        }

        fun freeBytesOf(f: File): Long = try {
            android.os.StatFs(f.absolutePath).availableBytes
        } catch (_: Exception) {
            f.usableSpace
        }

        fun dirsOf(d: File): List<File> = try {
            d.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != "self" }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        fun refresh() {
            adapter.clear()
            val rows = ArrayList<Pair<String, File?>>()
            val cur = current
            if (cur == null) {
                tvPath.text = "请选择存储设备"
                val vols = storage.listVolumes()
                if (vols.isEmpty()) {
                    rows.add("（未检测到存储设备，长按本行下方路径可手动输入）" to null)
                }
                vols.forEach { vol ->
                    rows.add("▸  ${vol.label}  ${vol.path}（可用 ${Formatter.formatFileSize(ctx, vol.freeBytes)}）"
                            to File(vol.path))
                }
            } else {
                tvPath.text = "当前：${cur.absolutePath}" +
                        "\n可用空间 ${Formatter.formatFileSize(ctx, freeBytesOf(cur))}"
                val parent = cur.parentFile
                if (parent != null && cur.absolutePath != "/") {
                    rows.add("←  返回上级" to null)
                }
                var dirs = dirsOf(cur)
                // 系统限制目录（/、/storage、/mnt）可能只能列出不完整内容：
                // 无条件并入所有挂载卷，确保外置硬盘一定可见
                if (cur.absolutePath in listOf("/", "/storage", "/mnt")) {
                    storage.listVolumes()
                        .filter { it.path.startsWith(cur.absolutePath) || cur.absolutePath == "/" }
                        .forEach { vol ->
                            if (dirs.none { it.absolutePath == File(vol.path).absolutePath }) {
                                dirs = dirs + File(vol.path)
                            }
                        }
                }
                dirs.forEach { rows.add("▸  ${it.name}" to it) }
                if (rows.size == if (parent != null && cur.absolutePath != "/") 1 else 0) {
                    rows.add("（无子文件夹）" to null)
                }
            }
            navRows = rows
            rows.forEach { adapter.add(it.first) }
            adapter.notifyDataSetChanged()
        }

        fun goUp() {
            val cur = current ?: return
            val p = cur.parentFile
            current = when {
                p == null -> null
                p.absolutePath == "/" -> null
                else -> p
            }
            refresh()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val row = navRows.getOrNull(position) ?: return@setOnItemClickListener
            if (row.first.startsWith("←")) {
                goUp()
            } else if (row.second != null) {
                current = row.second
                refresh()
            }
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("选择录像存储位置")
            .setView(ScrollView(ctx).apply {
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(tvPath)
                    addView(listView, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 600))
                })
            })
            .setPositiveButton("使用此文件夹") { _, _ ->
                val dir = current
                if (dir == null) {
                    Toast.makeText(ctx, "请先进入要使用的文件夹", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                storage.setSelectedPath(dir.absolutePath)
                if (storage.hasStorage()) {
                    Toast.makeText(ctx, "录像将保存到：${storage.selectedPath()}", Toast.LENGTH_LONG).show()
                    maybeAutoStart()
                } else {
                    Toast.makeText(ctx, "该路径不可写，请检查硬盘是否挂载", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("新建文件夹", null)
            .create()

        // 中性按钮默认会关闭对话框，这里拦截：新建后停留在浏览器内
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val dir = current
                if (dir == null) {
                    Toast.makeText(ctx, "请先进入一个存储设备再新建文件夹", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val input = EditText(ctx).apply {
                    hint = "新文件夹名称"
                    isSingleLine = true
                    setTextColor(0xFFFFFFFF.toInt())
                    setHintTextColor(0xFF90A4AE.toInt())
                }
                AlertDialog.Builder(ctx)
                    .setTitle("在 ${dir.name} 下新建文件夹")
                    .setView(input)
                    .setPositiveButton("创建") { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isEmpty()) return@setPositiveButton
                        val nd = File(dir, name)
                        if (nd.isDirectory) {
                            Toast.makeText(ctx, "文件夹已存在", Toast.LENGTH_SHORT).show()
                            current = nd
                            refresh()
                        } else if (nd.mkdirs()) {
                            Toast.makeText(ctx, "已创建：${nd.absolutePath}", Toast.LENGTH_SHORT).show()
                            current = nd
                            refresh()
                        } else {
                            Toast.makeText(ctx, "创建失败：该位置不可写", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        // 手动输入路径兜底（长按路径文字进入，避免干扰新手用户）
        tvPath.setOnLongClickListener {
            val input = EditText(ctx).apply {
                hint = "例如 /storage/1F13-3D4D"
                isSingleLine = true
                setText(current?.absolutePath ?: "")
                setTextColor(0xFFFFFFFF.toInt())
                setHintTextColor(0xFF90A4AE.toInt())
            }
            AlertDialog.Builder(ctx)
                .setTitle("手动输入路径")
                .setView(input)
                .setPositiveButton("确定") { _, _ ->
                    val p = input.text.toString().trim()
                    if (p.isNotEmpty()) {
                        val f = File(p)
                        if (f.isDirectory) {
                            current = f
                            refresh()
                        } else Toast.makeText(ctx, "目录不存在：$p", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }

        dialog.show()
        refresh()
    }

    // -------------------------------------------------- 录制控制

    private fun startRecording() {
        if (selectedIds.isEmpty()) {
            Toast.makeText(this, "请在设置中选择摄像头", Toast.LENGTH_SHORT).show()
            return
        }
        if (!storage.hasStorage()) {
            Toast.makeText(this, "请先设置录像存储位置", Toast.LENGTH_SHORT).show()
            showStorageDialog()
            return
        }
        maybeRequestBatteryExemption()
        // 清理上次异常断电/死机残留的 .part 临时分段（未正常收尾、不可播放）
        storage.cleanupIncomplete()
        manager.startAll(selectedIds)
        RecordingService.start(this, true)
        // 副屏保活 Activity：进程持有副屏 top task，规避厂商 FwManager 的
        // inactive-kill（前台服务/Presentation 均无效，必须持有屏幕任务）。
        // 同时：副屏一旦有 top task 就不再停在"地图加载中"（百度 navi 被禁用后
        // 副屏没有任何 App 持有任务，是其卡加载中的根因）。默认开启
        com.mg4.camera.service.ClusterKeepAliveActivity.start(this)
        // 协议层：确保副屏保持"已开启"（request=0）。录制开始只是一次兜底重发，
        // 真正的开启时机是 App 启动（见 onCreate）
        if (Prefs.clusterSignal(this)) {
            com.mg4.camera.service.ClusterSignalBridge.enableSecondaryScreen(this)
        }
        tvStatus.setText(R.string.recording)
        updateButtons()
    }

    /**
     * 引导加入电池优化白名单（每次 App 会话最多提示一次）：
     * 部分车机 ROM 会对后台应用做电池优化式查杀，白名单可显著降低录制中被杀概率
     */
    private fun maybeRequestBatteryExemption() {
        if (batteryPromptShown) return
        batteryPromptShown = true
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {}
        }
    }

    private fun stopRecording() {
        manager.stopAll()
        com.mg4.camera.service.ClusterKeepAliveActivity.stop()
        // 注意：不在这里关闭副屏（request=1 会让副屏黑屏卡加载中），
        // 副屏状态由用户显式点「关闭副屏」或退出 App 时决定
        com.mg4.camera.service.KeepAliveOverlay.hide(this)
        RecordingService.start(this, false)
        tvStatus.text = ""
        updateButtons()
        // 停止录制后刷新容量显示（最后一个分段此刻刚完成落盘）
        refreshCapacity()
    }

    // -------------------------------------------------- 标题旁存储容量

    /** 刷新"已用 xx GB/总共 xx GB"显示（需在主线程调用） */
    private fun refreshCapacity() {
        val tv = findViewById<android.widget.TextView>(R.id.tvCapacity) ?: return
        val u = storage.usage()
        tv.text = if (u == null) {
            "" // 未设置存储位置时不显示
        } else {
            val gb = 1024.0 * 1024.0 * 1024.0
            String.format(
                java.util.Locale.US, "已用 %.1f GB/总共 %.1f GB",
                u.usedBytes / gb, u.totalBytes / gb
            )
        }
    }

    /** 档位触发录制：绕过"启动自动录制"开关的强制标志 */
    private var gearForceStart = false

    /**
     * 因 ADB/权限尚未写入完成而挂起的自动录制。
     * null=无挂起；true=强制开录（档位触发/进程恢复）；false=常规启动自动录制。
     */
    private var pendingAutoForce: Boolean? = null

    private fun maybeAutoStart(force: Boolean = false) {
        if (!force && !Prefs.autoStart(this)) return
        if (manager.isRecording) return
        if (selectedIds.isEmpty() || !storage.hasStorage()) return
        // 权限（悬浮窗/后台/存储）写入完毕前不开始录像，
        // 否则被杀恢复、档位切换等场景可能在保护未生效时就开始录
        if (!com.mg4.camera.service.AdbBootstrap.ready) {
            if (force || pendingAutoForce == null) pendingAutoForce = force
            android.util.Log.i("MG4Auto", "auto start pending: waiting for adb/appops bootstrap")
            return
        }
        if (force) gearForceStart = true
        scheduleAutoStart()
    }

    /** bootstrap 完成后补执行挂起的自动录制 */
    private fun flushPendingAutoStart() {
        val force = pendingAutoForce ?: return
        pendingAutoForce = null
        maybeAutoStart(force = force)
    }

    private fun scheduleAutoStart() {
        // 延时自动开录：等待多路摄像头就绪、避开启动期硬件负载高峰
        lifecycleHandler.removeCallbacks(autoStartTask)
        lifecycleHandler.postDelayed(autoStartTask, AUTO_START_DELAY_MS)
        Toast.makeText(
            this,
            "等待摄像头就绪，${AUTO_START_DELAY_MS / 1000} 秒后自动开始录制",
            Toast.LENGTH_SHORT
        ).show()
    }

    private val autoStartTask = Runnable {
        val allowed = gearForceStart || Prefs.autoStart(this)
        gearForceStart = false
        if (allowed && !manager.isRecording &&
            selectedIds.isNotEmpty() && storage.hasStorage()
        ) {
            startRecording()
        }
    }

    private fun updateButtons() {
        val recording = manager.isRecording
        // 未录制：红点圆环（录制图标）；录制中：方块（停止图标）
        btnRecord.setImageResource(if (recording) R.drawable.ic_stop else R.drawable.ic_rec)
        btnPause.alpha = if (recording) 0.9f else 0.35f
        // 导航栏相机图标：录制中镜头红点闪烁
        com.mg4.camera.service.FloatingCameraIcon.setRecording(recording)
    }

    // ---------------- RecordingManager.Listener ----------------

    override fun onStateChanged(cameraId: String, state: CameraRecorder.State) {
        val vis = if (state == CameraRecorder.State.RECORDING) View.VISIBLE else View.GONE
        recDots[cameraId]?.visibility = vis
        // 全屏层同步录制指示灯
        if (cameraId == fullscreenId && ::fsRecDot.isInitialized) {
            fsRecDot.visibility = vis
        }
        updateButtons()
    }

    override fun onError(cameraId: String, message: String) {
        // 回调可能来自摄像头/编码线程，必须切回主线程才能更新 UI
        runOnUiThread {
            // App 在后台时（如平台回收 cam 期间）不弹气泡，避免误导用户；
            // 回前台重建会话后自然恢复
            if (resumed) {
                Toast.makeText(this, "CAM $cameraId: $message", Toast.LENGTH_SHORT).show()
            }
            // 在对应预览格上标注错误状态，其它路不受影响
            labels[cameraId]?.let {
                it.text = "CAM $cameraId ⚠"
                it.setTextColor(0xFFFF5252.toInt())
            }
        }
    }

    // ---------------- SettingsCallback ----------------

    override fun onSettingsApplied() {
        com.mg4.camera.service.FactoryDvr.resync(Prefs.frontCam(this))
        buildPreviews()
        maybeAutoStart()
    }

    override fun onStorageChangeRequested() {
        showStorageDialog()
    }

    override fun onDestroy() {
        lifecycleHandler.removeCallbacks(bgReleaseTask)
        lifecycleHandler.removeCallbacks(autoStartTask)
        pendingAutoForce = null
        com.mg4.camera.service.AdbBootstrap.removeCallback(bootstrapCallback)
        com.mg4.camera.service.VehicleSignal.removeListener(gearListener)
        com.mg4.camera.service.VehicleSignal.stop()
        // 不在此处隐藏相机悬浮图标：onStop 已把它切到后台显示状态，
        // onDestroy 再 hide 会把刚显示的图标打掉（退到桌面后图标应常驻）
        // 仅解绑 naviservice，不下发 request=1 —— 副屏状态保持不动
        com.mg4.camera.service.ClusterSignalBridge.stop(this)
        val wasRecordingAtDestroy = manager.isRecording
        // 录音宿主已上移到进程级（RecordingHub）：Activity 只是"显示器"。
        // 录制中销毁（系统回收后台 Activity 的常见情形）：只解绑预览并把会话重建为
        // 仅采集+编码，录像继续写盘、前台服务与保活窗口都保留。此前这里直接
        // releaseAll() + hide()，于是出现"悬浮窗还在、录像却停了"——进程根本没死，
        // 只是 Activity 被回收，顺带把录制会话和保活窗口一起拆了。
        manager.listener = null
        if (wasRecordingAtDestroy) {
            manager.detachAllPreviewsKeepRecording()
        } else {
            com.mg4.camera.service.KeepAliveOverlay.hide(this)
            manager.releaseAll()
            RecordingService.start(this, false)
        }
        super.onDestroy()
    }
}
