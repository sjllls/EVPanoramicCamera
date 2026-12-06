package com.mg4.camera.permissions

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mg4.camera.R
import com.mg4.camera.service.AdbBootstrap
import java.util.concurrent.Executors

/**
 * 应用权限管理（参考 PermissionManagerX 的思路）。
 *
 * 通过本机 ADB shell  channel：
 * - 应用列表来自 PackageManager.getInstalledPackages（本地，无需特权）
 * - 权限状态来自 `dumpsys package <pkg>` 与 `appops get <pkg>`
 * - 授权/撤销用 `pm grant|revoke <pkg> <perm>` 与 `appops set <pkg> <OP> allow|deny`
 *
 * 所有 ADB 调用都在后台线程执行（主线程网络会抛 NetworkOnMainThreadException）。
 */
class PermissionsActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var tvTitle: TextView
    private lateinit var tvAdb: TextView
    private lateinit var tvHint: TextView
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mg4-perm").apply { isDaemon = true }
    }
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var currentPackage: String? = null

    private data class AppItem(val label: String, val pkg: String, val system: Boolean)
    private data class PermItem(
        val name: String, val kind: Kind, var granted: Boolean
    ) {
        enum class Kind { MANIFEST, APPOP }
    }

    private val apps = ArrayList<AppItem>()
    private val perms = ArrayList<PermItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions)
        recycler = findViewById(R.id.recycler)
        tvTitle = findViewById(R.id.tvTitle)
        tvAdb = findViewById(R.id.tvAdbState)
        tvHint = findViewById(R.id.tvHint)
        recycler.layoutManager = LinearLayoutManager(this)
        findViewById<View>(R.id.btnBack).setOnClickListener {
            if (currentPackage != null) showAppList() else finish()
        }
        tvAdb.text = if (AdbBootstrap.adbReady) "ADB 已连接" else "ADB 未连接（权限修改不可用）"
        showAppList()
        loadApps()
    }

    private fun showAppList() {
        currentPackage = null
        tvTitle.text = "权限管理"
        tvHint.text = "点击应用查看并修改其运行时权限与 AppOps（通过本机 ADB）"
        recycler.adapter = AppAdapter()
    }

    private fun showPermList(pkg: String, label: String) {
        currentPackage = pkg
        tvTitle.text = label
        tvHint.text = "绿色=已允许，灰色=未允许；点击可切换"
        recycler.adapter = PermAdapter()
        loadPerms(pkg)
    }

    // ---------------- 应用列表 ----------------

    private fun loadApps() {
        executor.execute {
            val pm = packageManager
            val list = ArrayList<AppItem>()
            val infos = pm.getInstalledPackages(0)
            for (info in infos) {
                val label = try { info.applicationInfo?.loadLabel(pm)?.toString() } catch (_: Exception) { null }
                    ?: info.packageName
                val sys = info.applicationInfo?.let {
                    (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                } ?: false
                list += AppItem(label, info.packageName, sys)
            }
            // 用户应用在前，系统应用在后；同类按标签排序
            list.sortWith(compareBy<AppItem> { it.system }.thenBy { it.label.lowercase() })
            mainHandler.post {
                apps.clear()
                apps.addAll(list)
                recycler.adapter?.notifyDataSetChanged()
            }
        }
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val label: TextView = v.findViewById(R.id.tvAppLabel)
            val pkg: TextView = v.findViewById(R.id.tvAppPkg)
        }

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false))

        override fun onBindViewHolder(h: VH, pos: Int) {
            val a = apps[pos]
            h.label.text = a.label
            h.pkg.text = a.pkg + if (a.system) "（系统）" else ""
            h.itemView.setOnClickListener { showPermList(a.pkg, a.label) }
        }

        override fun getItemCount() = apps.size
    }

    // ---------------- 权限详情 ----------------

    private fun loadPerms(pkg: String) {
        executor.execute {
            val result = ArrayList<PermItem>()
            if (!AdbBootstrap.adbReady) {
                mainHandler.post {
                    Toast.makeText(this@PermissionsActivity, "ADB 未连接，无法读取权限", Toast.LENGTH_LONG).show()
                }
                return@execute
            }
            // 1. 运行时权限：解析 dumpsys package <pkg> 的 granted=true/false 行
            try {
                val dump = AdbBootstrap.shell("dumpsys package $pkg", 12000)
                val granted = HashSet<String>()
                val requested = HashSet<String>()
                var inPerm = false
                for (line in dump.lines()) {
                    val t = line.trim()
                    if (t.startsWith("runtime permissions:") || t.startsWith("requested permissions:")) {
                        inPerm = true
                        continue
                    }
                    if (inPerm) {
                        if (t.isEmpty()) continue
                        if (t.startsWith("User ") || t.startsWith("Install permissions:") ||
                            t.startsWith(" dormant") || t.startsWith(" flags:")
                        ) { inPerm = false; continue }
                        val perm = t.substringBefore(":").trim()
                        if (perm.startsWith("android.permission.")) {
                            requested += perm
                            if (t.contains("granted=true")) granted += perm
                        }
                    }
                }
                for (p in requested.sorted()) result += PermItem(p, PermItem.Kind.MANIFEST, p in granted)
            } catch (e: Exception) {
                android.util.Log.w("MG4Perm", "dumpsys package failed: ${e.message}")
            }

            // 2. AppOps：解析 appops get <pkg> 的输出
            try {
                val dump = AdbBootstrap.shell("appops get $pkg", 12000)
                for (line in dump.lines()) {
                    val t = line.trim()
                    if (t.isEmpty() || t.startsWith("Uid ") || t.contains(":")) continue
                    val parts = t.split(Regex("\\s+"))
                    if (parts.size >= 2) {
                        val op = parts[0]
                        val mode = parts[1]
                        result += PermItem(op, PermItem.Kind.APPOP,
                            mode.equals("allow", true) || mode.equals("allow;", true))
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("MG4Perm", "appops get failed: ${e.message}")
            }

            mainHandler.post {
                perms.clear()
                perms.addAll(result)
                recycler.adapter?.notifyDataSetChanged()
            }
        }
    }

    private fun togglePerm(item: PermItem, pos: Int) {
        val pkg = currentPackage ?: return
        executor.execute {
            val cmd = when (item.kind) {
                PermItem.Kind.MANIFEST -> if (item.granted)
                    "pm revoke $pkg ${item.name}" else "pm grant $pkg ${item.name}"
                PermItem.Kind.APPOP -> "appops set $pkg ${item.name} ${if (item.granted) "deny" else "allow"}"
            }
            val out = try { AdbBootstrap.shell(cmd, 8000) } catch (e: Exception) { e.message ?: "" }
            val ok = !out.contains("error", true) && !out.contains("unknown", true) &&
                    !out.contains("denied", true) && !out.contains("exception", true)
            mainHandler.post {
                if (ok) {
                    item.granted = !item.granted
                    recycler.adapter?.notifyItemChanged(pos)
                    Toast.makeText(this, "已更新：${item.name}", Toast.LENGTH_SHORT).show()
                } else {
                    showPermErrorDialog(cmd, out)
                }
            }
        }
    }

    /** 提取最像根因的一行，避免长堆栈把对话框顶部占满 */
    private fun failureReason(out: String): String {
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val keys = listOf("Unknown permission", "IllegalArgumentException",
            "Permission denial", "SecurityException", "denied", "Error")
        val reason = keys.asSequence()
            .mapNotNull { key -> lines.firstOrNull { it.contains(key, true) } }
            .firstOrNull()
            ?: lines.firstOrNull()
            ?: "无错误输出"
        return reason.take(160)
    }

    /** 用固定尺寸 + 可滚动详情替代超长 Toast，保证堆栈完整可见、可复制 */
    private fun showPermErrorDialog(cmd: String, out: String) {
        val view = layoutInflater.inflate(R.layout.dialog_perm_error, null)
        view.findViewById<TextView>(R.id.tvErrSummary).text =
            "命令：$cmd\n失败原因：${failureReason(out)}\n完整输出（可滚动）："
        view.findViewById<TextView>(R.id.tvErrDetail).text = out.ifEmpty { "(命令无输出)" }

        val dialog = AlertDialog.Builder(this).setView(view).create()
        val dm = resources.displayMetrics
        dialog.window?.let { w ->
            val lp = w.attributes
            lp.width = (dm.widthPixels * 0.86f).toInt()
            lp.height = (dm.heightPixels * 0.62f).toInt()
            w.attributes = lp
        }
        dialog.show()

        view.findViewById<Button>(R.id.btnCopyDetail).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("权限修改错误", "$cmd\n$out"))
            Toast.makeText(this, "详情已复制", Toast.LENGTH_SHORT).show()
        }
        view.findViewById<Button>(R.id.btnCloseError).setOnClickListener { dialog.dismiss() }
    }

    private inner class PermAdapter : RecyclerView.Adapter<PermAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.tvPermName)
            val kind: TextView = v.findViewById(R.id.tvPermKind)
            val btn: Button = v.findViewById(R.id.btnPermToggle)
        }

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_permission, parent, false))

        override fun onBindViewHolder(h: VH, pos: Int) {
            val p = perms[pos]
            val display = p.name.removePrefix("android.permission.")
            h.name.text = display
            h.kind.text = if (p.kind == PermItem.Kind.MANIFEST) "运行时权限" else "AppOps"
            h.btn.text = if (p.granted) "已允许" else "未允许"
            h.btn.setBackgroundColor(if (p.granted) 0xFF2E7D32.toInt() else 0xFF37424F.toInt())
            h.itemView.setOnClickListener { togglePerm(p, pos) }
            h.btn.setOnClickListener { togglePerm(p, pos) }
        }

        override fun getItemCount() = perms.size
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
