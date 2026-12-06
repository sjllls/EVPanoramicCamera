package com.mg4.camera.service

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.zip.CRC32

/**
 * 轻量 ADB 客户端：连接车机本机 adbd（127.0.0.1:5555），通过 shell 通道执行命令。
 *
 * 背景：dumpsys car_service 是 shell 权限命令，普通三方 App 进程无权执行；
 * 车机 adbd 连通后，可用 ADB 协议拿到 shell，从而读取 VHAL 车况并给自己授权。
 *
 * 协议：A_CNXN → A_AUTH(SHA1/RSA 签名) → A_OPEN("shell:cmd") → A_WRTE(读响应) → A_CLSE。
 * 消息字按小端四字符码表示，例如 "WRTE" = 0x45545257。
 * RSA 密钥对按 PKCS#8 持久化在 App 私有目录 adbkey.p8。
 *
 * 前置条件：车机开启网络 ADB（service.adb.tcp.port=5555）。
 */
object LocalAdb {

    private const val TAG = "MG4LocalAdb"
    private const val HOST = "127.0.0.1"
    private const val PORT = 5555
    private const val VERSION = 0x01000000
    private const val MAX_PAYLOAD = 262144

    // ADB 消息字：4 字符命令按【小端】读成的 int。
    // 注意 A_WRTE 必须是 0x45545257（"WRTE"）；写成 0x5452574F 会变成 "OWRT"，
    // 导致服务端所有响应包都被当作未知命令丢弃，shell() 永远返回空串。
    private const val A_CNXN = 0x4E584E43 // "CNXN"
    private const val A_AUTH = 0x48545541 // "AUTH"
    private const val A_OPEN = 0x4E45504F // "OPEN"
    private const val A_OKAY = 0x59414B4F // "OKAY"
    private const val A_CLSE = 0x45534C43 // "CLSE"
    private const val A_WRTE = 0x45545257 // "WRTE"

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_PUBLIC_KEY = 3

    private const val HANDSHAKE_TIMEOUT_MS = 10000

    private var keyPair: KeyPair? = null

    /** 最近一次错误（便于实机诊断，不落盘） */
    @Volatile
    var lastError: String = ""
        private set

    /** adbd 已要求人工确认调试授权（车机屏幕上需点“允许”） */
    @Volatile
    var authorizationPending: Boolean = false
        private set

    /** 已成功握手的次数（诊断用；用 Long 避免长时间运行溢出） */
    @Volatile
    var handshakeCount: Long = 0L
        private set

    private var lastLoggedError: String = ""

    /**
     * 诊断统计清零：诊断开关关闭时调用，避免长期运行把计数一直累加。
     * 只清统计值，不影响已建立的 ADB 通道。
     */
    fun resetDiagnostics() {
        handshakeCount = 0L
        lastError = ""
        lastLoggedError = ""
    }

    /**
     * 初始化 ADB RSA 密钥（PKCS#8 持久化在 App 私有目录 adbkey.p8）。
     * 所有需要走 ADB 通道的调用方（VehicleSignal / AdbBootstrap）共用一个密钥。
     */
    @Synchronized
    fun init(context: Context) {
        if (keyPair != null) return
        keyPair = try {
            loadOrCreateAdbKey(context.applicationContext)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "adb key init failed: ${e.message}")
            generateKeyPair()
        }
    }

    private fun loadOrCreateAdbKey(ctx: Context): KeyPair {
        val f = File(ctx.filesDir, "adbkey.p8")
        return try {
            if (f.exists() && f.length() > 0) {
                val encoded = f.readBytes()
                val kf = java.security.KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(
                    java.security.spec.PKCS8EncodedKeySpec(encoded)
                ) as java.security.PrivateKey
                val crt = priv as java.security.interfaces.RSAPrivateCrtKey
                val spec = java.security.spec.RSAPublicKeySpec(crt.modulus, crt.publicExponent)
                KeyPair(kf.generatePublic(spec), priv)
            } else {
                val kp = generateKeyPair()
                f.writeBytes(kp.private.encoded)
                kp
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "adb key load failed, regenerate: ${e.message}")
            val kp = generateKeyPair()
            try { f.writeBytes(kp.private.encoded) } catch (_: Exception) {}
            kp
        }
    }

    /** 设置持久化密钥（由调用方在 App 私有目录读取/生成） */
    fun setKeyPair(kp: KeyPair) {
        keyPair = kp
    }

    /** 丢弃内存中的密钥，下次 init() 重新从 adbkey.p8 读取 */
    @Synchronized
    fun reset() {
        keyPair = null
        authorizationPending = false
        lastError = ""
    }

    /**
     * 导入一份已被车机认可的 ADB 私钥（可来自 PC 的 adbkey）。
     * 支持 PKCS#8 PEM / 裸 PKCS#8 DER / PKCS#1 PEM(OpenSSH 旧格式)。
     * 导入后持久化到 App 私有目录，后续所有连接都使用这把密钥。
     */
    @Synchronized
    fun importPrivateKey(context: Context, text: String): Boolean {
        val encoded = try {
            decodePrivateKey(text)
        } catch (e: Exception) {
            lastError = "密钥解析失败: ${e.message}"
            return false
        }
        val kp = try {
            val kf = java.security.KeyFactory.getInstance("RSA")
            val priv = kf.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(encoded))
            val crt = priv as java.security.interfaces.RSAPrivateCrtKey
            val spec = java.security.spec.RSAPublicKeySpec(crt.modulus, crt.publicExponent)
            KeyPair(kf.generatePublic(spec), priv)
        } catch (e: Exception) {
            lastError = "私钥不是可用的 RSA 密钥: ${e.message}"
            return false
        }
        try {
            File(context.applicationContext.filesDir, "adbkey.p8").writeBytes(encoded)
        } catch (e: Exception) {
            lastError = "密钥写入失败: ${e.message}"
            return false
        }
        keyPair = kp
        authorizationPending = false
        lastError = ""
        return true
    }

    /** 把文本形式的私钥转换为 PKCS#8 DER */
    private fun decodePrivateKey(text: String): ByteArray {
        val trimmed = text.trim()
        return when {
            trimmed.contains("BEGIN PRIVATE KEY") -> {
                val body = trimmed.lines()
                    .filter { !it.startsWith("-----") }
                    .joinToString("")
                android.util.Base64.decode(body, android.util.Base64.DEFAULT)
            }
            trimmed.contains("BEGIN RSA PRIVATE KEY") -> {
                // PKCS#1：解析 RSA 私钥各整数，交给 KeyFactory 重建
                val body = trimmed.lines()
                    .filter { !it.startsWith("-----") }
                    .joinToString("")
                pkcs1ToPkcs8(android.util.Base64.decode(body, android.util.Base64.DEFAULT))
            }
            else -> {
                // 裸 DER：PKCS#8 直接读，PKCS#1 按前缀判断
                val bytes = trimmed.toByteArray(Charsets.ISO_8859_1)
                if (bytes.size > 4 && bytes[0] == 0x30.toByte() &&
                    bytes[1] == 0x82.toByte() && bytes[4] == 0x30.toByte() &&
                    bytes[6] == 0x0d.toByte()
                ) bytes else pkcs1ToPkcs8(bytes)
            }
        }
    }

    /** PKCS#1 RSAPrivateKey → PKCS#8 PrivateKeyInfo（仅解析所需整数） */
    private fun pkcs1ToPkcs8(der: ByteArray): ByteArray {
        fun readLen(b: ByteArray, pos: Int): Pair<Int, Int> {
            val first = b[pos].toInt() and 0xff
            return if (first < 0x80) Pair(first, pos + 1) else {
                val n = first and 0x7f
                var len = 0
                for (i in 0 until n) len = (len shl 8) or (b[pos + 1 + i].toInt() and 0xff)
                Pair(len, pos + 1 + n)
            }
        }
        fun tlv(b: ByteArray, pos: Int): Triple<Int, Int, Int> {
            if (b[pos] != 0x02.toByte()) throw IOException("not an INTEGER in RSA key")
            val (len, start) = readLen(b, pos + 1)
            return Triple(start, len, start + len)
        }
        var p = 0
        if (der[p++] != 0x30.toByte()) throw IOException("not a PKCS#1 SEQUENCE")
        val (seqLen, seqStart) = readLen(der, p)
        p = seqStart
        val end = p + seqLen
        val nums = mutableListOf<java.math.BigInteger>()
        while (p < end && nums.size < 9) {
            val (start, len, next) = tlv(der, p)
            nums += java.math.BigInteger(1, der.copyOfRange(start, start + len))
            p = next
        }
        if (nums.size < 9) throw IOException("incomplete RSA private key")
        // 用 CRT 参数直接构造私钥，再输出 PKCS#8 便于持久化
        val spec = java.security.spec.RSAPrivateCrtKeySpec(
            nums[1], nums[2], nums[3], nums[4], nums[5], nums[6], nums[7], nums[8]
        )
        return java.security.KeyFactory.getInstance("RSA")
            .generatePrivate(spec).encoded
    }

    data class Message(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray?
    )

    /**
     * 执行一次 shell 命令并返回 stdout。
     * @throws IOException 连接/握手/授权失败
     */
    fun shell(command: String, timeoutMs: Int = 5000): String {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(HOST, PORT), timeoutMs)
            // 握手阶段需要更长超时（可能要走 AUTH / 公钥交换）
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val ins = DataInputStream(socket.getInputStream())
            val outs = DataOutputStream(socket.getOutputStream())

            // 1. 连接请求：banner 必须以 NUL 结尾
            write(outs, A_CNXN, VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray(Charsets.UTF_8))

            // 2. 握手（CNXN / AUTH）
            handshake(ins, outs)

            // 3. 打开 shell 通道
            socket.soTimeout = timeoutMs
            val localId = 1
            write(outs, A_OPEN, localId, 0, ("shell:" + command + "\u0000").toByteArray(Charsets.UTF_8))
            waitForOkay(ins)

            // 4. 读取响应（A_WRTE 包），逐个回 A_OKAY；服务端 A_CLSE 表示命令结束
            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val msg = try { read(ins) } catch (_: IOException) { break }
                when (msg.command) {
                    A_WRTE -> {
                        msg.payload?.let { sb.append(String(it, Charsets.UTF_8)) }
                        // 回 OKAY：arg0 = 对方(local) id，arg1 = 我方 local id
                        write(outs, A_OKAY, msg.arg0, 1, null)
                    }
                    A_CLSE -> break
                    A_CNXN -> continue
                    else -> {}
                }
            }
            val result = sb.toString()
            lastError = ""
            result
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
            // E 级只记录“状态发生变化”的一次，便于 E-only 抓日志也能定位握手问题
            if (lastError != lastLoggedError) {
                lastLoggedError = lastError
                android.util.Log.e(TAG, "shell failed: [$command] $lastError")
            }
            throw e
        } finally {
            try { write(outsSafe(socket), A_CLSE, 1, 0, null) } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /** finally 里 socket 可能未连接成功，这里仅在不抛异常的情况下取流 */
    private fun outsSafe(socket: Socket): DataOutputStream? =
        if (socket.isConnected && !socket.isClosed) {
            try { DataOutputStream(socket.getOutputStream()) } catch (_: Exception) { null }
        } else null

    private fun write(outs: DataOutputStream?, cmd: Int, arg0: Int, arg1: Int, payload: ByteArray?) {
        if (outs == null) return
        val data = payload ?: ByteArray(0)
        val crc = CRC32().apply { update(data) }.value.toInt()
        val buf = ByteBuffer.allocate(data.size + 24).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(cmd)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(data.size)
        buf.putInt(crc)
        buf.putInt(cmd.inv())
        buf.put(data)
        outs.write(buf.array())
        outs.flush()
    }

    private fun handshake(ins: DataInputStream, outs: DataOutputStream) {
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        var publicKeySent = false
        while (System.currentTimeMillis() < deadline) {
            val msg = read(ins)
            when {
                msg.command == A_CNXN -> {
                    authorizationPending = false
                    handshakeCount++
                    return // 握手完成
                }
                msg.command == A_CLSE -> throw IOException("adbd closed handshake")
                msg.command == A_AUTH -> when (msg.arg0) {
                    AUTH_TOKEN -> {
                        val kp = keyPair ?: throw IOException("no adb key")
                        val sig = Signature.getInstance("SHA1withRSA")
                        sig.initSign(kp.private)
                        sig.update(msg.payload ?: ByteArray(0))
                        write(outs, A_AUTH, AUTH_SIGNATURE, 0, sig.sign())
                    }
                    AUTH_PUBLIC_KEY -> {
                        if (publicKeySent) {
                            authorizationPending = true
                            throw IOException("adbd requires manual authorization")
                        }
                        authorizationPending = true
                        val kp = keyPair ?: throw IOException("no adb key")
                        write(outs, A_AUTH, AUTH_PUBLIC_KEY, 0, publicKeyBlob(kp.public as RSAPublicKey))
                        publicKeySent = true
                    }
                    else -> throw IOException("adbd rejected auth (arg0=${msg.arg0})")
                }
            }
        }
        throw IOException("adb handshake timeout")
    }

    /** 单通道：OPEN 后服务端回的 OKAY 直接接受，避免 arg0/arg1 编号差异导致误判 */
    private fun waitForOkay(ins: DataInputStream) {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            val msg = read(ins)
            if (msg.command == A_OKAY) return
            if (msg.command == A_CLSE) throw IOException("adbd closed shell channel")
        }
        throw IOException("adb wait for OKAY timeout")
    }

    private fun read(ins: DataInputStream): Message {
        val header = ByteArray(24)
        ins.readFully(header)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val len = buf.int
        buf.int // crc（不校验，与参考实现一致）
        val magic = buf.int
        if (magic xor cmd != -1) throw IOException("adb frame magic mismatch: ${cmdName(cmd)}")
        if (len < 0 || len > 4 * 1024 * 1024) throw IOException("adb frame length abnormal: $len")
        val payload = if (len > 0) ByteArray(len).also { ins.readFully(it) } else null
        return Message(cmd, arg0, arg1, payload)
    }

    /**
     * ADB 公钥 blob：u32le(modLen) + modulus(LE) + u32le(expLen) + exp(LE)，
     * 再做 Base64(NO_WRAP) 并以 NUL 结尾（与车机上可工作的实现一致）。
     */
    private fun publicKeyBlob(pub: RSAPublicKey): ByteArray {
        val modulus = littleEndian(pub.modulus.toByteArray())
        val exp = littleEndian(pub.publicExponent.toByteArray())
        val raw = u32le(modulus.size) + modulus + u32le(exp.size) + exp
        val b64 = android.util.Base64.encode(raw, android.util.Base64.NO_WRAP)
        return b64 + byteArrayOf(0)
    }

    /** 去掉大端符号位前导 0，再翻转为小端 */
    private fun littleEndian(bytes: ByteArray): ByteArray {
        var start = 0
        while (start < bytes.size - 1 && bytes[start] == 0.toByte()) start++
        val len = bytes.size - start
        return ByteArray(len) { bytes[bytes.size - 1 - it] }
    }

    private fun u32le(v: Int): ByteArray = byteArrayOf(
        v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()
    )

    private fun cmdName(c: Int) = when (c) {
        A_CNXN -> "CNXN"
        A_AUTH -> "AUTH"
        A_OPEN -> "OPEN"
        A_OKAY -> "OKAY"
        A_CLSE -> "CLSE"
        A_WRTE -> "WRTE"
        else -> "0x${Integer.toHexString(c)}"
    }

    /** 生成或恢复 RSA 密钥对（2048 位） */
    fun generateKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        return kpg.generateKeyPair()
    }

    /** 测试连通性 */
    fun ping(): Boolean = try {
        shell("echo ok", 3000).contains("ok")
    } catch (_: Exception) {
        false
    }
}
