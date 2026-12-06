package com.mg4.camera.camera

import android.content.Context
import com.mg4.camera.Prefs
import com.mg4.camera.StorageManager
import com.mg4.camera.service.RecordingService

/**
 * 进程级录制宿主（单例）：录制会话不再依附于 Activity。
 *
 * 背景：此前 [RecordingManager] 由 MainActivity 持有，Activity 被系统回收时
 * `onDestroy()` 会 `releaseAll()`，于是出现"悬浮窗还在、录像却停了"的现象——
 * 进程根本没被杀（悬浮窗由本进程的 WindowManager 持有），只是承载 UI 的 Activity
 * 被回收，顺手把录制会话也拆了，当前分段被收尾。
 *
 * 现在 [RecordingManager] / [StorageManager] 都放在这里（只用 applicationContext），
 * Activity 只负责把预览 Surface 绑上去：
 *  - Activity 销毁：解绑预览（[RecordingManager.detachAllPreviewsKeepRecording]），会话保留；
 *  - 会话真的丢了（进程重启等）：无障碍服务看门狗调 [resumeIfLost] 后台补录。
 */
object RecordingHub {

    @Volatile
    private var storageRef: StorageManager? = null

    @Volatile
    private var managerRef: RecordingManager? = null

    /** 全局唯一的存储管理器（路径全部实时读 Prefs，无副本状态） */
    fun storage(context: Context): StorageManager = storageRef ?: synchronized(this) {
        storageRef ?: StorageManager(context.applicationContext).also { storageRef = it }
    }

    fun manager(context: Context): RecordingManager = managerRef ?: synchronized(this) {
        managerRef ?: RecordingManager(context.applicationContext, storage(context))
            .also { managerRef = it }
    }

    /** 只读查询，不会顺带创建实例 */
    val current: RecordingManager? get() = managerRef

    val isRecording: Boolean get() = managerRef?.isRecording == true

    /**
     * 看门狗补录：服务认为"应该正在录制"但会话已经丢了时，用设置里勾选的摄像头重新开录。
     *
     * 此时没有任何预览 Surface，会话走"分析流 + 编码流"（[CameraRecorder] 的
     * mode 0 会自动跳过空的预览面），录制照常写入外置盘。
     *
     * @return 是否真的发起了补录
     */
    fun resumeIfLost(context: Context): Boolean {
        if (!RecordingService.running) return false
        val ids = Prefs.selectedCameras(context)
        if (ids.isEmpty()) return false
        val m = manager(context)
        if (m.isRecording) return false
        android.util.Log.w("MG4KeepAlive", "录制会话丢失，看门狗发起后台补录 ids=$ids")
        return m.startAll(ids)
    }
}
