package com.example.myai.net

import android.content.Context
import android.util.Log
import com.example.myai.data.ModelConfig
import com.example.myai.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

/**
 * 本地模型服务：把 llama-server 作为子进程拉起来，App 用标准 HTTP 去访问它。
 *
 * 为什么绕这一圈：进程内的 JNI 只能自己拼 prompt、自己管采样，思考开关只能靠模型自觉；
 * 而 llama-server 里那套模板渲染、思考预算、reasoning 分流都是打磨过的，
 * 用 HTTP 接过来一样都不用手写——和电脑上 `llama-server` + curl 完全同一条路。
 *
 * 二进制以 libllamaserver.so 的名字放在 jniLibs 里：Android 10 以后禁止执行应用数据目录下的文件，
 * 只允许执行安装目录 lib/arm64 下的库文件，所以必须借这个"伪装成 so 的可执行文件"。
 */
object LocalServer {

    private const val TAG = "LocalServer"

    /** App 自己永远走回环，稳；局域网开关只影响服务绑定哪一个网卡 */
    private const val HOST = "127.0.0.1"

    /** 推理线程数：启动参数和界面显示共用这一个值，避免两处对不上 */
    const val THREADS = 6

    /**
     * 服务程序是否随包安装到位。
     * 设备 ABI 不在 abiFilters 里时（例如某些 x86 机型）不会解出这个文件。
     */
    fun isAvailable(ctx: Context): Boolean =
        File(ctx.applicationInfo.nativeLibraryDir, "libllamaserver.so").isFile

    @Volatile private var appContext: Context? = null
    @Volatile private var process: Process? = null
    @Volatile private var port: Int = 0
    @Volatile private var runningKey: String = ""

    /** 当前真正被加载的那份模型文件路径；空 = 没有在跑 */
    @Volatile var runningModelPath: String = ""
        private set

    @Volatile var lastError: String = ""
        private set

    private val lock = Any()

    /** 由 Activity 启动时注入，避免把 Context 到处传 */
    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    val isRunning: Boolean get() = process?.isAlive == true && port > 0

    fun baseUrl(): String = "http://$HOST:$port/v1"

    /**
     * 电脑侧可用的地址（`http://192.168.x.x:端口/v1`）。
     * 只有服务在跑、且开了局域网访问时才有值；取不到网卡地址也返回 null。
     */
    fun lanUrl(): String? {
        if (!isRunning || !Store.config.localLanAccess) return null
        val ip = lanIpv4() ?: return null
        return "http://$ip:$port/v1"
    }

    /** 当前手机在局域网里的 IPv4：优先 wlan 网卡，其次任意站点本地地址 */
    fun lanIpv4(): String? {
        return try {
            val candidates = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
            val addrs = candidates.flatMap { nif ->
                java.util.Collections.list(nif.inetAddresses)
                    .filterIsInstance<java.net.Inet4Address>()
                    .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                    .map { nif.name to it.hostAddress.orEmpty() }
            }
            (addrs.firstOrNull { it.first.startsWith("wlan") } ?: addrs.firstOrNull())?.second
                ?.takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 确保服务按当前模型和思考档位跑起来，返回 OpenAI 兼容的 BaseURL。
     *
     * 模型、上下文、思考预算任一变化都会重启进程：server 的这些参数只在启动时生效。
     */
    suspend fun ensure(cfg: ModelConfig, effort: String): String = withContext(Dispatchers.IO) {
        val ctx = appContext ?: throw IllegalStateException("本地服务未初始化")
        if (cfg.localPath.isBlank()) throw IllegalStateException("本地模型文件路径为空")
        if (!File(cfg.localPath).isFile) throw IllegalStateException("本地模型文件不存在")

        val budget = budgetOf(effort)
        val lan = Store.config.localLanAccess
        val kv = cfg.validKvCacheType()
        val key = "${cfg.localPath}|${cfg.contextWindow}|${cfg.mmprojPath}|${cfg.mmprojEnabled}|$kv|$budget|lan=$lan"

        synchronized(lock) {
            if (isRunning && runningKey == key) return@withContext baseUrl()
            stopInternal()
            startInternal(ctx, cfg, budget)
            runningKey = key
        }

        // 1.28GB 的模型在手机上大约 4~8 秒加载完，给足 2 分钟余量
        val started = System.currentTimeMillis()
        val deadline = started + 120_000
        while (System.currentTimeMillis() < deadline) {
            if (!isRunning) {
                throw IllegalStateException("本地服务启动失败：${lastError.ifBlank { "进程已退出" }}")
            }
            if (healthy()) {
                Log.i(TAG, "本地服务就绪 port=$port 耗时=${System.currentTimeMillis() - started}ms")
                return@withContext baseUrl()
            }
            delay(300)
        }
        stopInternal()
        throw IllegalStateException("本地服务启动超时，请查看 files/server.log")
    }

    /** 停掉服务（切换模型、退出应用时调用） */
    fun stop() {
        synchronized(lock) { stopInternal() }
    }

    private fun stopInternal() {
        runCatching { process?.destroy() }
        process = null
        port = 0
        runningKey = ""
        runningModelPath = ""
    }

    private fun startInternal(ctx: Context, cfg: ModelConfig, budget: Int) {
        lastError = ""
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libllamaserver.so")
        if (!bin.isFile) throw IllegalStateException("本地服务程序缺失：${bin.absolutePath}")

        val p = freePort()
        // 局域网访问打开时绑所有网卡，电脑才能从 WiFi 连进来；默认只绑回环
        val bindHost = if (Store.config.localLanAccess) "0.0.0.0" else HOST
        val args = mutableListOf(
            bin.absolutePath,
            "-m", cfg.localPath,
            "--host", bindHost,
            "--port", p.toString(),
            "--jinja",
            "-t", THREADS.toString(),
            "-np", "1",
            "--reasoning-format", "auto",
        )
        // 上下文留空就交给模型自己的训练长度（用户要的"不设就是无限"）
        if (cfg.contextWindow > 0) {
            args += listOf("-c", cfg.contextWindow.toString())
        }
        // 思考预算：0 = 一圈都不许想；正数 = 想这么久就强制收口
        args += listOf("--reasoning-budget", budget.toString())
        val kv = cfg.validKvCacheType()
        args += listOf("--cache-type-k", kv, "--cache-type-v", kv)
        cfg.mmprojPath.takeIf { cfg.mmprojEnabled && it.isNotBlank() && File(it).isFile }?.let {
            args += listOf("--mmproj", it)
        }

        val log = File(ctx.filesDir, "server.log")
        val pb = ProcessBuilder(args)
        pb.directory(ctx.filesDir)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        // 子进程不要继承 App 的 stdin：它继承来的是一个 socketpair，有些实现会卡在读它上面
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        // server 会读这两个环境变量决定线程与日志级别，显式给上避免继承到奇怪的值
        pb.environment()["LLAMA_LOG_LEVEL"] = "1"

        Log.i(TAG, "启动本地服务 port=$p budget=$budget ctx=${cfg.contextWindow} bind=$bindHost")
        process = pb.start()
        port = p
        runningModelPath = cfg.localPath
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun healthy(): Boolean = try {
        val conn = URL("http://$HOST:$port/health").openConnection() as HttpURLConnection
        conn.connectTimeout = 1000
        conn.readTimeout = 1000
        val code = conn.responseCode
        conn.disconnect()
        code == 200
    } catch (t: Throwable) {
        // 还没起来 / 正在加载模型都会走到这里，属于正常中间态
        false
    }

    /**
     * 思考档位 → token 预算，和 llama-server 的 --reasoning-budget 对应。
     * 空档位直接给 0，模型连一个思考 token 都不许写。
     */
    private fun budgetOf(effort: String): Int = when (effort.trim().lowercase()) {
        "" -> 0
        "minimal" -> 64
        "low" -> 160
        "medium" -> 384
        "high" -> 768
        "xhigh" -> 1280
        "max" -> 2048
        else -> 160
    }
}