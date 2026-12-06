package com.mg4.camera.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel

/**
 * 副屏（仪表 / 副驾屏）显示控制 —— 让副屏不再依赖百度地图 com.zone.hmi.navi。
 *
 * ## 逆向结论（Exp/navi_analysis）
 *
 * 原厂副屏小地图链路是「三段式」，百度地图只是**渲染端**：
 * ```
 * com.zone.service.naviservice（原厂地图服务，未禁用）
 *   └─ DashboardImpl ──MultiDisplay.sendMessage(2016 …)──▶ 副屏 UI
 * com.zone.hmi.navi（百度 HMI，禁用后副屏卡"加载中"）
 *   └─ 经 binder 告知 naviservice「地图 Activity 已创建(request=0/1)」
 * ```
 * 客户端绑定方式照抄 `com.saic.galaxy.navi.ConnectHelper`；naviservice 的三个
 * Service 均 `exported=true` 且未设权限，普通 App 可直接绑定；AIDL 事务码取自
 * 反编译的 Proxy（`IBinderPool.queryBinder`=1，`IDashboardBinder.
 * sendDashboardMapActivityCreated`=2 写 int）。
 *
 * ## 实测结论（2026-12-06 实机单步验证，务必按此实现）
 *
 * | 下发值 | 副屏表现 |
 * | --- | --- |
 * | **0**（[REQUEST_HIDE]） | **副屏立即开始正常显示内容** ← 采用 |
 * | 1（[REQUEST_SHOW]） | 副屏转为"等待地图 Surface"，等不到就黑屏 + "加载中" |
 *
 * 原因：`request=1` 只是告诉副屏「地图 Activity 已存在，等着收 Surface」，
 * 而真正往 Surface 里画图的是百度 HMI；HMI 被禁用后永远不会有 Surface 到来，
 * 于是黑屏转圈。`request=0` 则让副屏回到"没有地图"态，走它自己的正常界面。
 *
 * 因此本类固化为两个动作：[enableSecondaryScreen]（发 0）与
 * [disableSecondaryScreen]（发 1），App 启动后自动执行一次发 0。
 */
object ClusterSignalBridge {

    private const val TAG = "MG4ClusterSignal"

    private const val NAVI_PKG = "com.zone.service.naviservice"
    private const val NAVI_CLS = "com.zone.service.naviservice.logicpaket.services.NaviService"

    /** AIDL 描述符，必须与 naviservice 内 Stub.DESCRIPTOR 完全一致 */
    private const val POOL_DESC = "com.saic.galaxy.navi.IBinderPool"
    private const val DASH_DESC = "com.saic.galaxy.navi.dashboard.IDashboardBinder"

    /** BinderPoolImpl 以「接口 simpleName」为 key */
    private const val BINDER_NAME = "IDashboardBinder"

    private const val TX_QUERY_BINDER = 1
    private const val TX_SEND_MAP_CREATED = 2

    /** 副屏显示自己的正常界面（实测唯一可用值） */
    const val REQUEST_HIDE = 0

    /** 副屏转入"等待地图 Surface"态（百度地图禁用后会黑屏卡加载中） */
    const val REQUEST_SHOW = 1

    // ---------------------------------------------------------------- 状态

    @Volatile
    var lastStatus: String = "未启动"
        private set

    @Volatile
    var dashOk: Boolean = false
        private set

    @Volatile
    var sendCount: Int = 0
        private set

    // ---------------------------------------------------------------- 内部

    private var appCtx: Context? = null
    private var dash: IBinder? = null
    private var binding = false

    /** 连上之前挂起的下发值（0/1），连上后立即执行一次 */
    @Volatile
    private var pending: Int? = null

    private val thread = HandlerThread("mg4-cluster-signal").apply { start() }
    private val handler = Handler(thread.looper)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            handler.post {
                if (service == null) {
                    lastStatus = "naviservice 未返回 binder"
                    android.util.Log.w(TAG, lastStatus)
                    return@post
                }
                dash = queryDashboardBinder(service)
                dashOk = dash != null
                if (dash == null) {
                    lastStatus = "已连 naviservice，但 queryBinder($BINDER_NAME) 为空"
                    android.util.Log.w(TAG, lastStatus)
                    return@post
                }
                val v = pending ?: REQUEST_HIDE
                pending = null
                sendMapCreated(v)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handler.post { reset("naviservice 断开") }
        }
    }

    private fun reset(why: String) {
        dash = null
        dashOk = false
        binding = false
        handler.removeCallbacksAndMessages(null)
        lastStatus = why
        android.util.Log.w(TAG, why)
    }

    /** 绑定 naviservice（幂等）。连上后若没有挂起动作，默认发 0 开启副屏 */
    @Synchronized
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (binding) return
        binding = true
        try {
            val intent = Intent().apply { setClassName(NAVI_PKG, NAVI_CLS) }
            if (!c.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                binding = false
                lastStatus = "绑定 naviservice 失败（可能已被卸载/禁用）"
                android.util.Log.w(TAG, lastStatus)
            } else {
                lastStatus = "正在连接 naviservice…"
            }
        } catch (e: Exception) {
            binding = false
            lastStatus = "绑定 naviservice 异常：${e.message}"
            android.util.Log.w(TAG, lastStatus, e)
        }
    }

    @Synchronized
    fun stop(ctx: Context) {
        val c = appCtx ?: ctx.applicationContext
        handler.removeCallbacksAndMessages(null)
        if (binding) {
            try {
                c.unbindService(conn)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "unbind failed: ${e.message}")
            }
        }
        reset("已停止")
    }

    // ---------------------------------------------------------------- 对外动作

    /** 开启副屏：下发 `request=0`，副屏恢复显示自己的正常界面（实测有效） */
    fun enableSecondaryScreen(ctx: Context) = dispatch(ctx, REQUEST_HIDE)

    /** 关闭副屏：下发 `request=1`，副屏转入等待地图 Surface（百度地图禁用时会黑屏卡加载中） */
    fun disableSecondaryScreen(ctx: Context) = dispatch(ctx, REQUEST_SHOW)

    private fun dispatch(ctx: Context, value: Int) {
        if (dash != null) {
            handler.post { sendMapCreated(value) }
        } else {
            pending = value
            lastStatus = "正在连接 naviservice（连上后下发 request=$value）…"
            start(ctx)
        }
    }

    // ---------------------------------------------------------------- binder 调用

    private fun queryDashboardBinder(poolBinder: IBinder): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(POOL_DESC)
            data.writeString(BINDER_NAME)
            if (!poolBinder.transact(TX_QUERY_BINDER, data, reply, 0)) {
                android.util.Log.w(TAG, "queryBinder transact returned false")
                null
            } else {
                reply.readException()
                reply.readStrongBinder()
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "queryBinder failed: ${e.message}")
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendMapCreated(value: Int) {
        val b = dash
        if (b == null) {
            lastStatus = "dashboard binder 不可用，未下发"
            return
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DASH_DESC)
            data.writeInt(value)
            b.transact(TX_SEND_MAP_CREATED, data, reply, 0)
            reply.readException()
            sendCount++
            lastStatus = if (value == REQUEST_HIDE) {
                "副屏已开启（request=0）"
            } else {
                "副屏已关闭（request=1）"
            }
            android.util.Log.i(TAG, "sendDashboardMapActivityCreated($value) ok, total=$sendCount")
        } catch (e: Exception) {
            lastStatus = "下发 request=$value 失败：${e.message}"
            android.util.Log.w(TAG, lastStatus)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
