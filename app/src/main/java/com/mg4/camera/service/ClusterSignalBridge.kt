package com.mg4.camera.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * 副屏（仪表 / 副驾屏）显示控制 —— 让副屏不再依赖百度地图 / 原厂 naviservice。
 *
 * ## 逆向结论（Exp/navi_analysis）
 *
 * 原厂副屏小地图链路是「三段式」，百度地图只是**渲染端**：
 * ```
 * com.zone.service.naviservice（原厂地图服务）
 *   └─ DashboardImpl ──MultiDisplay.sendMessage(2016, {"request":0})──▶ 副屏系统 UI
 * com.zone.hmi.navi（百度 HMI，禁用后副屏卡"加载中"）
 *   └─ 经 binder 告知 naviservice「地图 Activity 已创建(request=0/1)」
 * ```
 * 真正决定副屏显示态的是系统共享库 `multidisplaymanager` 暴露的
 * `com.zone.api.multidisplay.MultiDisplay`：发送消息
 * `2016 (DASHBOARD_MAP_ACTIVITY_CREATED)`，内容 `{"request":0|1}`。
 * 此前本类只能绑定 naviservice 的 `IDashboardBinder` 间接转发；一旦
 * `com.zone.service.naviservice` 也被禁用，转发链断了，副屏就永远停在"加载中"。
 *
 * ## 双通道（v4.3）
 *
 * 1. **直连系统 MultiDisplay（首选）**：清单声明
 *    `<uses-library android:name="multidisplaymanager" android:required="false"/>`
 *    后系统把共享库加入本应用 ClassLoader，再用反射调用：
 *    `MultiDisplay.getInstance(ctx)` → 监听服务连接 → `sendMessage(2016, json)`。
 *    与 naviservice 内部走的是同一条系统通道，**不依赖 naviservice / 百度 HMI 两个 App**。
 * 2. **回退 naviservice**：若共享库不存在/被 ROM 限制，保留 v4.0 的
 *    `IDashboardBinder.sendDashboardMapActivityCreated()` 路径，行为不变。
 *
 * ## 实测结论（2026-12-06 实机单步验证，务必按此实现）
 *
 * | 下发值 | 副屏表现 |
 * | --- | --- |
 * | **0**（[REQUEST_HIDE]） | **副屏立即开始正常显示内容** ← 采用 |
 * | 1（[REQUEST_SHOW]） | 副屏转为"等待地图 Surface"，等不到就黑屏 + "加载中" |
 *
 * 因此本类固化为两个动作：[enableSecondaryScreen]（发 0）与
 * [disableSecondaryScreen]（发 1），App 启动后自动执行一次发 0。
 */
object ClusterSignalBridge {

    private const val TAG = "MG4ClusterSignal"

    // ---------------- 直连系统 MultiDisplay 常量 ----------------
    private const val MD_CLASS = "com.zone.api.multidisplay.MultiDisplay"
    private const val MD_CONN_LISTENER = "com.zone.api.base.ServiceConnectionListener"
    private const val MD_MSG_LISTENER = "com.zone.api.multidisplay.MultiDisplayListener"

    /** ExportConstant.DashBoardConst.DASHBOARD_MAP_ACTIVITY_CREATED */
    private const val MSG_DASHBOARD_MAP_ACTIVITY_CREATED = 2016
    /** 副屏回执：DASHBOARD_MAP_ACTIVITY_CREATED_RECEIVED（诊断用） */
    private const val MSG_DASHBOARD_MAP_ACTIVITY_CREATED_RECEIVED = 2019
    /** 请求副屏回报视图态（诊断用，与 naviservice 的 getDashboardViewState 一致） */
    private const val MSG_DASHBOARD_VIEW_STATE = 2013

    // ---------------- naviservice 回退常量 ----------------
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

    /** 直连系统 MultiDisplay 是否成功发出过消息 */
    @Volatile
    var directOk: Boolean = false
        private set

    /** 直连通道最近一次状态/失败原因（诊断面板展示） */
    @Volatile
    var directDetail: String = "未尝试"
        private set

    /** 最近一次是走哪条通道成功下发：direct / naviservice / - */
    @Volatile
    var lastChannel: String = "-"
        private set

    // ---------------------------------------------------------------- 内部

    private var appCtx: Context? = null
    private var dash: IBinder? = null
    private var binding = false

    /** 连上 naviservice 之前挂起的下发值（0/1） */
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

    // ================================================================ 直连通道

    private val directThread = HandlerThread("mg4-cluster-multi").apply { start() }
    private val directHandler = Handler(directThread.looper)

    @Volatile
    private var md: Any? = null
    @Volatile
    private var mdReady = false
    @Volatile
    private var mdListened = false
    @Volatile
    private var mdSendMethod: java.lang.reflect.Method? = null
    private var mdPending: Int? = null
    private var mdRetryCount = 0
    private var mdProxyRefs: MutableList<Any> = ArrayList()

    private val directRetryTask = object : Runnable {
        override fun run() {
            val v = mdPending ?: return
            if (sendDirect(v)) {
                mdPending = null
                mdRetryCount = 0
                return
            }
            if (mdRetryCount < 12) {
                mdRetryCount++
                directHandler.postDelayed(this, 500L)
            } else {
                val v2 = mdPending ?: return
                mdPending = null
                directDetail = "$directDetail（重试失败）"
                lastStatus = "直连失败：${directDetail.take(40)}"
                android.util.Log.w(TAG, "direct channel failed, fallback to naviservice: $directDetail")
                appCtx?.let { dispatchNavi(it, v2, note = "直连重试失败，回退 naviservice") }
            }
        }
    }

    /**
     * 建立直连对象（幂等）。返回 true 表示共享库可用并已取得 MultiDisplay 实例。
     * 失败原因写入 [directDetail]，由 [dispatch] 决定回退 naviservice。
     */
    @Synchronized
    private fun ensureDirect(ctx: Context): Boolean {
        if (md != null) return true
        appCtx = ctx.applicationContext
        return try {
            val cls = Class.forName(MD_CLASS)
            val inst: Any? = try {
                cls.getMethod("getInstance", Context::class.java).invoke(null, ctx.applicationContext)
            } catch (_: NoSuchMethodException) {
                cls.getMethod("getInstance").invoke(null)
            }
            if (inst == null) {
                directDetail = "MultiDisplay.getInstance 返回 null"
                android.util.Log.w(TAG, directDetail)
                return false
            }
            md = inst
            mdReady = true
            registerMdListener(cls, inst)
            subscribeMdMessages(cls, inst)
            directDetail = "已取得 MultiDisplay 实例"
            true
        } catch (e: ClassNotFoundException) {
            directDetail = "共享库 multidisplaymanager 不可用（${e.javaClass.simpleName}）"
            android.util.Log.w(TAG, directDetail)
            false
        } catch (e: Throwable) {
            val cause = if (e is InvocationTargetException) e.targetException ?: e else e
            directDetail = "初始化失败 ${cause.javaClass.simpleName}: ${cause.message}"
            android.util.Log.w(TAG, directDetail)
            false
        }
    }

    /** 监听系统 MultiDisplay 服务连接：连上后补发挂起的 request */
    private fun registerMdListener(cls: Class<*>, inst: Any) {
        if (mdListened) return
        try {
            val m = cls.methods.firstOrNull {
                it.name == "registerServiceConnectListener" && it.parameterTypes.size == 1
            } ?: run {
                android.util.Log.w(TAG, "registerServiceConnectListener method not found")
                return
            }
            val lCls = m.parameterTypes[0]
            if (!lCls.isInterface) {
                android.util.Log.w(TAG, "listener type is not interface: ${lCls.name}")
                return
            }
            val proxy = Proxy.newProxyInstance(
                lCls.classLoader ?: javaClass.classLoader,
                arrayOf(lCls)
            ) { _, method, _ ->
                when (method.name) {
                    "onServiceConnected" -> {
                        android.util.Log.i(TAG, "MultiDisplay service connected")
                        directHandler.post {
                            val v = mdPending
                            if (v != null) {
                                mdRetryCount = 0
                                directHandler.removeCallbacks(directRetryTask)
                                directHandler.post(directRetryTask)
                            }
                        }
                    }
                    "onServiceDisconnected" -> {
                        android.util.Log.w(TAG, "MultiDisplay service disconnected")
                    }
                }
                null
            }
            m.invoke(inst, proxy)
            mdProxyRefs.add(proxy)
            mdListened = true
            android.util.Log.i(TAG, "MultiDisplay connect listener registered")
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "register listener failed: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 订阅副屏回执消息（2019 等），同时进一步确保系统服务完成绑定 */
    private fun subscribeMdMessages(cls: Class<*>, inst: Any) {
        try {
            val m = cls.methods.firstOrNull {
                it.name == "subscribeMessage" && it.parameterTypes.size == 2
            } ?: return
            val lCls = m.parameterTypes[0]
            if (!lCls.isInterface) return
            val proxy = Proxy.newProxyInstance(
                lCls.classLoader ?: javaClass.classLoader,
                arrayOf(lCls)
            ) { _, method, args ->
                if (method.name == "onMessageReceived" && args != null && args.size >= 2) {
                    android.util.Log.i(
                        TAG,
                        "MultiDisplay onMessageReceived id=${args[0]} data=${args[1]}"
                    )
                }
                null
            }
            val ids = arrayListOf(
                MSG_DASHBOARD_MAP_ACTIVITY_CREATED,
                MSG_DASHBOARD_MAP_ACTIVITY_CREATED_RECEIVED,
                MSG_DASHBOARD_VIEW_STATE
            )
            m.invoke(inst, proxy, ids)
            mdProxyRefs.add(proxy)
            android.util.Log.i(TAG, "MultiDisplay subscribed messages $ids")
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "subscribeMessage failed: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 直接调用 MultiDisplay.sendMessage(2016, {"request":v})；成功返回 true */
    private fun sendDirect(value: Int): Boolean {
        val inst = md ?: return false
        try {
            var m = mdSendMethod
            if (m == null) {
                m = Class.forName(MD_CLASS).methods.firstOrNull {
                    it.name == "sendMessage" && it.parameterTypes.size == 2
                }
                if (m == null) {
                    directDetail = "未找到 MultiDisplay.sendMessage(int, String)"
                    android.util.Log.w(TAG, directDetail)
                    return false
                }
                mdSendMethod = m
            }
            val payload = "{\"request\":$value}"
            val r = m.invoke(inst, MSG_DASHBOARD_MAP_ACTIVITY_CREATED, payload)
            val ok = when (r) {
                is Boolean -> r
                else -> true   // void / 返回值不明确时按已发出处理，失败会以异常或 false 体现
            }
            if (ok) {
                sendCount++
                directOk = true
                lastChannel = "direct"
                directDetail = "sendMessage 成功（累计 $sendCount 次）"
                lastStatus = if (value == REQUEST_HIDE) {
                    "副屏已开启（直连 request=0）"
                } else {
                    "副屏已关闭（直连 request=1）"
                }
                android.util.Log.i(TAG, "direct sendMessage(2016, $payload) ok, total=$sendCount")
            } else {
                directDetail = "sendMessage 返回 false（系统服务未就绪）"
                android.util.Log.w(TAG, directDetail)
            }
            return ok
        } catch (e: Throwable) {
            val cause = if (e is InvocationTargetException) e.targetException ?: e else e
            directDetail = "sendMessage 异常 ${cause.javaClass.simpleName}: ${cause.message}"
            android.util.Log.w(TAG, directDetail)
            return false
        }
    }

    private fun dispatchDirect(ctx: Context, value: Int): Boolean {
        if (!ensureDirect(ctx)) return false
        mdPending = value
        mdRetryCount = 0
        directHandler.removeCallbacks(directRetryTask)
        if (sendDirect(value)) {
            mdPending = null
            return true
        }
        directDetail = "正在等待系统服务连接：$directDetail"
        lastStatus = "正在直连系统 MultiDisplay（request=$value）…"
        directHandler.postDelayed(directRetryTask, 300L)
        return true
    }

    // ================================================================ naviservice 回退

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
                lastStatus = "直连不可用且绑定 naviservice 失败（可能已被卸载/禁用）"
                android.util.Log.w(TAG, lastStatus)
            } else {
                if (!lastStatus.contains("request=")) lastStatus = "正在连接 naviservice…"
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
        directHandler.removeCallbacks(directRetryTask)
        mdPending = null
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
        val c = ctx.applicationContext
        appCtx = c
        // 1) 首选直连系统 MultiDisplay：不依赖 naviservice / 百度 HMI
        if (dispatchDirect(c, value)) return
        // 2) 共享库不可用时保持 v4.0 行为：走 naviservice 转发
        dispatchNavi(c, value, note = "直连不可用(${directDetail})，回退 naviservice")
    }

    private fun dispatchNavi(ctx: Context, value: Int, note: String) {
        lastChannel = "naviservice"
        if (dash != null) {
            lastStatus = "$note → 下发 request=$value"
            handler.post { sendMapCreated(value) }
        } else {
            pending = value
            lastStatus = "$note（连上后下发 request=$value）"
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
            lastChannel = "naviservice"
            lastStatus = if (value == REQUEST_HIDE) {
                "副屏已开启（naviservice request=0）"
            } else {
                "副屏已关闭（naviservice request=1）"
            }
            android.util.Log.i(TAG, "navi sendDashboardMapActivityCreated($value) ok, total=$sendCount")
        } catch (e: Exception) {
            lastStatus = "下发 request=$value 失败：${e.message}"
            android.util.Log.w(TAG, lastStatus)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
