package com.example.myai.adb

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.myai.data.Store
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * 内置 ADB 客户端（无线调试）。App 作为 adb 客户端，经 WiFi 内网 IP 连接本机 adbd，
 * 需 Android 11+（STLS 配对）+ 用户已在开发者选项打开无线调试。pair/connect/runShell 均为阻塞网络，
 * 调用方负责放在后台线程执行。
 */
object AdbManager {
    private const val TAG = "MyAI-Adb"
    private const val PRIV = "adb_private.key"
    private const val PUB = "adb_public.key"
    private const val CERT = "adb_cert.crt"
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val READ_TIMEOUT_MS = 15_000L
    private const val MAX_AUDIT_ENTRIES = 50

    private val outputLimitBytes: Int
        get() = Store.config.adbOutputLimitKb.coerceIn(1, 256) * 1024

    @Volatile private var appContext: Context? = null
    @Volatile private var privateKey: PrivateKey? = null
    @Volatile private var certificate: Certificate? = null
    @Volatile private var client: Client? = null
    @Volatile var host: String = ""
        private set
    @Volatile var port: Int = 0
        private set
    @Volatile private var lastError: String = ""
    @Volatile private var lastPairError: String = ""
    private val auditEntries = java.util.Collections.synchronizedList(mutableListOf<AdbAuditEntry>())
    private val shellLock = Any()

    /** 仅 Android 11+ 支持无线调试 STLS 配对。 */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    val isConnected: Boolean get() = supported && client?.isConnected == true && port != 0

    /** 展示用状态文案。 */
    fun statusText(): String = when {
        !supported -> "本机 Android ${Build.VERSION.SDK_INT} < 30，不支持无线调试配对"
        isConnected -> "已连接 $host:$port"
        else -> if (lastError.isBlank()) "未连接" else lastError
    }

    fun auditSnapshot(): List<AdbAuditEntry> = synchronized(auditEntries) { auditEntries.toList() }

    private fun reconnectOnce(): Boolean {
        val ctx = appContext ?: return false
        val h = host
        val p = port
        if (h.isBlank() || p == 0) return false
        return runCatching { connect(ctx, "$h:$p") }.getOrDefault(false)
    }

    private fun recordAudit(
        command: String,
        success: Boolean,
        errorType: String?,
        elapsedMs: Long,
        resultBytes: Int
    ) {
        val entry = AdbAuditEntry(
            time = System.currentTimeMillis(),
            command = command.take(200),
            success = success,
            errorType = errorType,
            elapsedMs = elapsedMs,
            resultBytes = resultBytes
        )
        synchronized(auditEntries) {
            auditEntries.add(entry)
            while (auditEntries.size > MAX_AUDIT_ENTRIES) auditEntries.removeAt(0)
        }
        Log.d(TAG, "audit success=$success type=$errorType elapsed=${elapsedMs}ms bytes=$resultBytes cmd=${entry.command}")
    }

    private fun isDangerousCommand(command: String): Boolean {
        val c = " " + command.lowercase().replace(Regex("\\s+"), " ").trim() + " "
        return listOf(
            Regex("(^|\\s)rm(\\s|$)"),
            Regex("(^|\\s)rmdir(\\s|$)"),
            Regex("reboot|shutdown|recovery|fastboot"),
            Regex("settings\\s+(put|delete)"),
            Regex("pm\\s+(uninstall|disable|clear|revoke)"),
            Regex("am\\s+(force-stop|kill)"),
            Regex("(^|\\s)(mount|umount|remount)(\\s|$)"),
            Regex("setprop"),
            Regex("content\\s+delete"),
            Regex("(^|\\s)dd(\\s|$)"),
            Regex("mkfs|format\\s"),
            Regex("(^|\\s)(chmod|chown|chgrp)(\\s|$)")
        ).any { it.containsMatchIn(c) }
    }

    private class Client(ctx: Context, priv: PrivateKey, cert: Certificate) : AbsAdbConnectionManager() {
        private val p = priv
        private val c = cert
        override fun getPrivateKey(): PrivateKey = p
        override fun getCertificate(): Certificate = c
        override fun getDeviceName(): String = "MyAI"
        override fun getTimeout(): Long = 2000L
        override fun getTimeoutUnit(): TimeUnit = TimeUnit.MILLISECONDS
    }

    /** 生成/加载 RSA 密钥与自签证书（adb 授权凭据），落盘到 filesDir，后续复用保持已配对状态。 */
    @Synchronized
    private fun ensureKeys(ctx: Context) {
        if (privateKey != null && certificate != null) return
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null)
            Security.addProvider(BouncyCastleProvider())
        val pf = File(ctx.filesDir, PRIV)
        val cf = File(ctx.filesDir, CERT)
        if (pf.isFile && cf.isFile) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                privateKey = kf.generatePrivate(PKCS8EncodedKeySpec(pf.readBytes()))
                certificate = java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(cf.inputStream())
            }
        }
        if (privateKey != null && certificate != null) return
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048)
        val kp = gen.generateKeyPair()
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null)
            Security.addProvider(BouncyCastleProvider())
        val now = System.currentTimeMillis()
        val name = X500Name("CN=adb, O=MyAI")
        val builder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now),
            Date(now - 86_400_000L), Date(now + 3650L * 86_400_000L),
            name, kp.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(BouncyCastleProvider.PROVIDER_NAME).build(kp.private)
        val cert = JcaX509CertificateConverter()
            .setProvider(BouncyCastleProvider.PROVIDER_NAME).getCertificate(builder.build(signer))
        pf.writeBytes(kp.private.encoded)
        File(ctx.filesDir, PUB).writeBytes(kp.public.encoded)
        cf.writeBytes(cert.encoded)
        privateKey = kp.private
        certificate = cert
    }

    /** 配对：解析 "IP:端口 6位码"（也兼容空格/冒号分隔），阻塞网络，调用方置于后台线程。 */
    @Synchronized
    fun pair(ctx: Context, input: String): Boolean {
        lastPairError = ""
        if (!supported) { lastPairError = "Android 11 以下不支持"; return false }
        val m = Regex("""(\d{1,3}(?:\.\d{1,3}){3}|[0-9a-fA-F:.]+)[:\s]+(\d{2,5})[:\s]+(\d{4,10})""").find(input.trim())
            ?: run { lastPairError = "格式应为 IP:配对端口 配对码"; return false }
        val ip = m.groupValues[1]; val pport = m.groupValues[2].toInt(); val code = m.groupValues[3]
        return try {
            ensureKeys(ctx)
            val c = Client(ctx, privateKey!!, certificate!!)
            c.setApi(Build.VERSION.SDK_INT)
            val ok = c.pair(ip, pport, code)
            lastPairError = if (ok) "" else "配对被拒绝（码/端口错误或无线调试未开）"
            ok
        } catch (e: Exception) {
            lastPairError = "配对失败：${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    fun lastPairingError(): String = lastPairError

    /** 连接（使用无线调试主界面显示的连接端口，与配对端口不同）。 */
    @Synchronized
    fun connect(ctx: Context, input: String): Boolean {
        lastError = ""
        appContext = ctx.applicationContext
        if (!supported) { lastError = "Android 11 以下不支持"; return false }
        val t = input.trim()
        var ip = host
        var p = port
        val mm = Regex("""([\d.]+|[0-9a-fA-F:.]+)[:\s]+(\d{2,5})""").find(t)
        if (mm != null) { ip = mm.groupValues[1]; p = mm.groupValues[2].toInt() }
        else if (t.matches(Regex("""\d{2,5}"""))) p = t.toInt()
        if (ip.isBlank() || p == 0) { lastError = "需提供 连接IP:端口"; return false }
        return try {
            ensureKeys(ctx)
            val c = Client(ctx, privateKey!!, certificate!!)
            c.setApi(Build.VERSION.SDK_INT)
            c.setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val ok = c.connect(ip, p)
            if (ok) {
                client?.let { runCatching { it.disconnect() } }
                client = c; host = ip; port = p; lastError = ""
            } else lastError = "连接失败（端口是否已变？无线调试是否开着？）"
            ok
        } catch (e: Exception) {
            lastError = "连接失败：${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    @Synchronized
    fun disconnect() {
        runCatching { client?.disconnect() }
        runCatching { client?.close() }
        client = null; port = 0
    }

    /** 执行 shell 命令，返回 stdout 文本；兼容旧调用。 */
    fun runShell(command: String, timeoutMs: Long = READ_TIMEOUT_MS): String =
        runShellResult(command, timeoutMs).stdout

    /** 执行 shell 命令并返回结构化结果：退出码、截断状态、失败类型和耗时。 */
    private fun runShellResult(command: String, timeoutMs: Long = READ_TIMEOUT_MS): ShellResult {
        if (!isConnected) {
            recordAudit(command, false, "disconnected", 0, 0)
            return ShellResult(false, "", "", null, false, 0, "disconnected")
        }
        var result = attemptRunShell(command, timeoutMs)
        if (!result.success && result.errorType in setOf("disconnected", "stream_error") && reconnectOnce()) {
            result = attemptRunShell(command, timeoutMs)
        }
        return result
    }

    private fun attemptRunShell(command: String, timeoutMs: Long): ShellResult = synchronized(shellLock) {
        val start = System.currentTimeMillis()
        val c = client ?: run {
            recordAudit(command, false, "disconnected", 0, 0)
            return ShellResult(false, "", "", null, false, 0, "disconnected")
        }
        val wrapped = "($command) 2>&1; echo __EXIT:$?"
        val stream = try {
            c.openStream("shell:$wrapped")
        } catch (e: Exception) {
            Log.w(TAG, "open ADB shell failed", e)
            recordAudit(command, false, "stream_error", System.currentTimeMillis() - start, 0)
            return ShellResult(false, "", "", null, false, System.currentTimeMillis() - start, "stream_error")
        }
        val ins = stream.openInputStream()
        val buf = ByteArrayOutputStream()
        var truncated = false
        var timedOut = false
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            val arr = ByteArray(8192)
            while (System.currentTimeMillis() < deadline) {
                val avail = runCatching { ins.available() }.getOrDefault(0)
                if (avail > 0) {
                    val n = ins.read(arr, 0, minOf(avail, arr.size))
                    if (n <= 0) break
                    if (buf.size() + n > outputLimitBytes) {
                        truncated = true
                        break
                    }
                    buf.write(arr, 0, n)
                } else if (buf.size() > 0) {
                    break
                } else {
                    Thread.sleep(50)
                }
            }
            if (System.currentTimeMillis() >= deadline) timedOut = true
        } catch (e: Exception) {
            Log.w(TAG, "read ADB shell output failed", e)
            recordAudit(command, false, "stream_error", System.currentTimeMillis() - start, buf.size())
            return ShellResult(false, "", "", null, truncated, System.currentTimeMillis() - start, "stream_error")
        } finally {
            runCatching { stream.close() }
        }

        val raw = buf.toString("UTF-8")
        val marker = "__EXIT:"
        val markerIdx = raw.lastIndexOf(marker)
        var exitCode: Int? = null
        val cleaned = if (markerIdx >= 0) {
            val lineEnd = raw.indexOf('\n', markerIdx)
            val markerLine = if (lineEnd < 0) raw.substring(markerIdx) else raw.substring(markerIdx, lineEnd)
            exitCode = markerLine.removePrefix(marker).trim().toIntOrNull()
            if (markerIdx > 0) raw.substring(0, markerIdx).trimEnd() else ""
        } else raw.trimEnd()

        val elapsed = System.currentTimeMillis() - start
        val success = exitCode == 0
        val errorType = when {
            success -> null
            timedOut && exitCode == null -> "timeout"
            else -> "command_failed"
        }
        recordAudit(command, success, errorType, elapsed, buf.size())
        return ShellResult(success, cleaned, "", exitCode, truncated, elapsed, errorType)
    }

    /** 读取 exec-out 的原始字节到 EOF（二进制安全，用于 screencap）。阻塞，调用方置于后台线程。 */
    fun execOutBytes(command: String, timeoutMs: Long = READ_TIMEOUT_MS): ByteArray? {
        val c = client ?: return null
        return synchronized(shellLock) {
            try {
                val stream = c.openStream("exec-out:$command")
                val ins = stream.openInputStream()
                val out = ByteArrayOutputStream()
                val arr = ByteArray(16384)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val n = runCatching { ins.read(arr) }.getOrDefault(-1)
                    if (n < 0) break
                    if (n > 0) out.write(arr, 0, n)
                }
                runCatching { stream.close() }
                if (out.size() == 0) null else out.toByteArray()
            } catch (e: Exception) {
                Log.w(TAG, "ADB exec-out failed", e)
                null
            }
        }
    }

    /** 截屏：exec-out screencap -p → PNG 字节，全程在内存，不落盘（用完即由 GC 回收）。 */
    fun screencapPng(timeoutMs: Long = READ_TIMEOUT_MS): ByteArray? =
        execOutBytes("screencap -p", timeoutMs)

    /** 设备物理分辨率（adb input 坐标空间）：优先 Override，否则 Physical。 */
    fun screenSize(): Pair<Int, Int>? {
        val txt = runShell("wm size")
        val ov = Regex("Override size:\\s*(\\d+)x(\\d+)").find(txt)
        val ph = Regex("Physical size:\\s*(\\d+)x(\\d+)").find(txt)
        val m = ov ?: ph ?: return null
        return try { m.groupValues[1].toInt() to m.groupValues[2].toInt() } catch (e: Exception) { null }
    }

    /** 点按（ADB 物理像素坐标）。 */
    fun inputTap(x: Int, y: Int): Boolean =
        runShellResult("input tap $x $y").success

    /** 滑动手势。 */
    fun inputSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300): Boolean =
        runShellResult("input swipe $x1 $y1 $x2 $y2 $durationMs").success

    /** 键值：4=BACK 3=HOME. */
    fun inputKey(code: Int): Boolean =
        runShellResult("input keyevent $code").success
    /**
     * 文本输入：adb input text 仅支持 ASCII（无法直接敲中文），非 ASCII 字符返回 false，
     * 由调用方提示切换无障碍引擎。空格转 %s，其余 shell 敏感字符转义。
     */
    fun inputTextAscii(text: String): Boolean {
        if (text.isEmpty()) return true
        if (text.any { it.code > 127 }) return false
        val esc = buildString {
            for (ch in text) when (ch) {
                ' ' -> append("%s")
                in "'\"\\`$&|;<>()" -> append('\\').append(ch)
                else -> append(ch)
            }
        }
        return runShellResult("input text $esc").success
    }

    /** adb_shell 工具入口：参数 {"command": "..."}，校验后执行并返回 JSON 字符串。 */
    fun execute(arguments: String): String {
        if (!isConnected && !reconnectOnce()) {
            return JSONObject()
                .put("status", "failed")
                .put("success", false)
                .put("error_type", "disconnected")
                .put("error", "ADB 尚未连接。请先在 设置→ADB/无线调试 完成配对与连接后再调用本工具。")
                .toString()
        }
        return try {
            val command = JSONObject(arguments).optString("command").trim()
            if (command.isBlank()) {
                return JSONObject()
                    .put("status", "failed")
                    .put("success", false)
                    .put("error_type", "invalid_command")
                    .put("error", "需提供 command（shell 命令）。")
                    .toString()
            }
            if (isDangerousCommand(command)) {
                recordAudit(command, false, "blocked_dangerous", 0, 0)
                return JSONObject()
                    .put("status", "blocked")
                    .put("success", false)
                    .put("error_type", "blocked_dangerous")
                    .put("error", "该命令属于高风险系统或破坏性操作，已被安全策略拦截；如确需执行，请在系统终端手动执行。")
                    .toString()
            }
            val r = runShellResult(command)
            val result = JSONObject()
                .put("command", command)
                .put("status", if (r.success) "completed" else "failed")
                .put("success", r.success)
                .put("exit_code", r.exitCode ?: JSONObject.NULL)
                .put("truncated", r.truncated)
                .put("stdout", r.stdout)
            if (!r.success) {
                result.put("error_type", r.errorType ?: "command_failed")
                result.put("error", r.errorType ?: "命令执行失败")
            }
            result.toString()
        } catch (e: Exception) {
            JSONObject()
                .put("status", "failed")
                .put("success", false)
                .put("error_type", "invalid_arguments")
                .put("error", "参数无效：${e.message ?: e.toString()}")
                .toString()
        }
    }
}

internal data class ShellResult(
    val success: Boolean,
    val stdout: String,
    val stderr: String,
    val exitCode: Int?,
    val truncated: Boolean,
    val elapsedMs: Long,
    val errorType: String?
)

data class AdbAuditEntry(
    val time: Long,
    val command: String,
    val success: Boolean,
    val errorType: String?,
    val elapsedMs: Long,
    val resultBytes: Int
)
