package com.example.myai.net

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.example.myai.data.Store
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 内网穿透：把「局域网 API 接口」映射成一个公网临时地址，人在外网也能调手机上的模型。
 *
 * 实现方式：随 APK 打包 cloudflared（Go 写的可执行文件，放在 jniLibs 里叫 libcloudflared.so，
 * 因为 Android 10 以后禁止执行应用数据目录下的文件，只有 nativeLibraryDir 里的能跑）。
 * 启动 `cloudflared tunnel --url http://127.0.0.1:<端口>`，从输出里抓 `https://xxx.trycloudflare.com`
 * 这个快速隧道地址给用户。
 *
 * 这是 Cloudflare 的「快速隧道」（免登录、免域名）：
 *  - 不用注册 Cloudflare 账号，命令一跑就给个临时域名；
 *  - 地址是临时的，进程重启就换一个新的；
 *  - 只要手机能上网就能用，和电脑有没有公网 IP 无关。
 *
 * 进程由 [com.example.myai.TunnelService] 的前台服务吊着，App 退到后台也不会被系统杀掉。
 */
object Cloudflared {

    private const val TAG = "Cloudflared"
    private const val LOG_MAX = 256 * 1024

    /** 伪 resolv.conf 的文件名（二进制里被改写成 /proc/self/cwd/r，路径长度必须与其一致） */
    private const val FAKE_CONF = "r"

    /** 给 Go 用的 CA 包文件名 */
    private const val CA_FILE = "cacerts.pem"

    @Volatile private var process: Process? = null

    /** 拿到的公网地址；null = 还没解析到 */
    @Volatile var url: String? = null
        private set

    @Volatile var running: Boolean = false
        private set

    /** 出错原因；空 = 正常 */
    @Volatile var lastError: String = ""
        private set

    /** 正在跑的是哪个端口（避免端口变了还在拿老隧道） */
    @Volatile var runningPort: Int = 0
        private set

    /**
     * 隧道是否真的连上了边缘节点。
     * 固定隧道（Token 模式）没有 trycloudflare 那种"地址横幅"，Cloudflare 也不会把后台绑的域名回传，
     * 所以拿不到域名时靠这个标志告诉界面"已连上，只是没法替你拼地址"。
     */
    @Volatile var connected: Boolean = false
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        for (l in listeners) runCatching { l() }
    }

    /** cloudflared 可执行文件；APK 里叫 libcloudflared.so 才会被解压到可执行目录 */
    fun binary(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    fun available(ctx: Context): Boolean = binary(ctx).isFile

    /**
     * 给 cloudflared 伪造一份「系统文件」。
     *
     * 它是个 Go 静态二进制，域名解析只认 /etc/resolv.conf；Android 里没有这个文件（/etc 指向只读的
     * /system/etc），读不到它就把 DNS 打到 127.0.0.1:53 —— 而 53 是特权端口，App 身份绑不上，
     * 于是必然 "connection refused"。Termux 能跑 cloudflared，是因为它自带 $PREFIX/etc/resolv.conf
     * 并且它的 Go 包是从源码编的（走 bionic 的 getaddrinfo/netd）。我们没有源码，所以用另一招：
     * 把二进制里那个 "/etc/resolv.conf" 字符串换成 "/proc/self/cwd/r"（长度正好相同，见 patch 说明），
     * 于是它去读「进程当前工作目录下的 r 文件」——也就是这个 App 自己的目录，我们想写什么写什么。
     *
     * 另外 Go 在 Android 上找不到系统 CA（没有 /etc/ssl/certs），任何 https 都会报
     * "certificate signed by unknown authority"，所以把系统的 CA 拼成一个 pem 给它。
     */
    fun prepareRuntime(ctx: Context) {
        // 1) 伪 resolv.conf：写上手机当前网络的 DNS 服务器，查不到就给两个公共 DNS 兜底
        val conf = File(ctx.filesDir, FAKE_CONF)
        val text = buildString {
            for (s in dnsServers(ctx)) append("nameserver ").append(s).append('\n')
            append("options ndots:1 timeout:5 attempts:2\n")
        }
        runCatching { if (!conf.isFile || conf.readText() != text) conf.writeText(text) }

        // 2) CA 包：把 /system/etc/security/cacerts 下所有证书拼成一个文件；只在缺失时才重建
        val ca = File(ctx.filesDir, CA_FILE)
        if (!ca.isFile || ca.length() < 100_000L) {
            runCatching {
                val sb = StringBuilder()
                File("/system/etc/security/cacerts").listFiles()
                    ?.sortedBy { it.name }
                    ?.forEach { f -> runCatching { sb.append(f.readText()).append('\n') } }
                if (sb.isNotEmpty()) ca.writeText(sb.toString())
            }
        }
    }

    /** cloudflared 需要的环境变量；跑隧道和终端里手敲命令都用这一份 */
    fun baseEnv(ctx: Context): Map<String, String> {
        prepareRuntime(ctx)
        return mapOf(
            "HOME" to ctx.filesDir.absolutePath,
            "SSL_CERT_FILE" to File(ctx.filesDir, CA_FILE).absolutePath,
            "SSL_CERT_DIR" to "/system/etc/security/cacerts",
            "TUNNEL_LOGLEVEL" to "info",
            // 传输层强制走 http2（TCP）。默认的 QUIC 跑在 UDP 上，手机网络（尤其挂着代理/VPN 时）
            // 经常把空闲 UDP 连接掐掉，日志里就是 "no recent network activity"，
            // 长连接（比如流式 SSE）刚开就被断，Cloudflare 那边只能回 502，短请求反而正常。
            "TUNNEL_TRANSPORT_PROTOCOL" to "http2",
        )
    }

    /** 取手机当前在用的 DNS 服务器地址（走 netd，App 有权限） */
    private fun dnsServers(ctx: Context): List<String> {
        val out = ArrayList<String>(4)
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.allNetworks?.forEach { n ->
                val lp = cm.getLinkProperties(n) ?: return@forEach
                for (a in lp.dnsServers) {
                    val ip = a.hostAddress ?: continue
                    // 回环 / 0.0.0.0 这类没意义，写上反而把解析写死
                    if (ip.startsWith("127.") || ip == "0.0.0.0" || ip == "::1" || out.contains(ip)) continue
                    out.add(ip)
                }
            }
        }
        if (out.isEmpty()) {
            out.add("8.8.8.8")
            out.add("1.1.1.1")
        }
        return out
    }

    /** 启动隧道；已经在跑同一个端口就直接返回 */
    @Synchronized
    fun start(ctx: Context, port: Int) {
        if (running && runningPort == port) return
        if (running) stop()

        val bin = binary(ctx)
        url = null
        lastError = ""
        connected = false
        if (!bin.isFile) {
            lastError = "缺少 cloudflared 可执行文件（${bin.absolutePath}）"
            notifyChanged()
            return
        }

        val log = File(ctx.filesDir, "tunnel.log")
        runCatching { if (log.length() > LOG_MAX) log.writeText("") }

        val token = Store.config.tunnelToken.trim()
        val host = Store.config.tunnelHost.trim()

        val args = if (token.isEmpty()) {
            // 免登录的快速隧道：临时随机域名
            listOf(bin.absolutePath, "tunnel", "--url", "http://127.0.0.1:$port", "--no-autoupdate")
        } else {
            // 固定隧道：用 Cloudflare 后台建好的隧道 Token，域名固定、不受快速隧道限流影响。
            // 坑：`tunnel run` 子命令没定义 --no-autoupdate，多带一个参数它会直接 "flag provided but not
            // defined" 然后打一大段 help 退出，看起来像"连不上"，实际是参数错。所以这里不带这个开关。
            listOf(bin.absolutePath, "tunnel", "run", "--token", token)
        }
        val pb = ProcessBuilder(args)
        pb.directory(ctx.filesDir)
        pb.redirectErrorStream(true)
        pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        // HOME + 伪 resolv.conf 的 CA：不给这些，它会读不到 DNS、也验不过证书
        for ((k, v) in baseEnv(ctx)) pb.environment()[k] = v
        // 固定隧道的地址是你在 Cloudflare 后台给这个隧道绑的域名（ingress 里写死，Token 里没有），
        // 程序拿不到它，所以只有你顺手填了才拼地址；不填也能正常跑，只是没法替你显示/复制。
        val fixedUrl: String? = if (token.isNotEmpty() && host.isNotEmpty()) "https://$host" else null

        val p = try {
            pb.start()
        } catch (e: Exception) {
            lastError = "启动失败：${e.message}"
            Log.w(TAG, "cloudflared 启动失败", e)
            notifyChanged()
            return
        }
        process = p
        running = true
        runningPort = port
        notifyChanged()
        Log.i(TAG, "cloudflared 启动 port=$port")

        // 读输出线程：解析公网地址 + 落盘日志（面板要靠它显示进度）
        thread(name = "cloudflared-log", isDaemon = true) {
            var exited = false
            try {
                p.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        runCatching { log.appendText(line + "\n") }
                        if (url == null) {
                            URL_RE.find(line)?.let {
                                url = it.value
                                runningPort = port
                                notifyChanged()
                                Log.i(TAG, "隧道地址 ${it.value}")
                            }
                        }
                        // 固定隧道没有 trycloudflare 那种横幅，连上的标志是 "Registered tunnel connection"
                        if (line.contains("Registered tunnel connection", true)) {
                            if (!connected) {
                                connected = true
                                notifyChanged()
                            }
                            if (url == null && fixedUrl != null) {
                                url = fixedUrl
                                runningPort = port
                                notifyChanged()
                                Log.i(TAG, "固定隧道已连接 $fixedUrl")
                            }
                        }
                        // 关键报错留一句给界面看，不要只躺在日志里。
                        // 这些原文（Go 的 dial tcp / x509 / HTTP 429）用户看不懂，翻译成人话。
                        val err = when {
                            line.contains("429") || line.contains("Tunnelstore", true) ->
                                "Cloudflare 拒绝了隧道申请（429 限流）：免登录的快速隧道是按出口 IP 配额的，" +
                                    "用代理/VPN 的共享 IP 很容易撞上。换成本机流量（关掉 VPN）再试，或者在上面填 " +
                                    "Cloudflare 的隧道 Token + 固定域名，走固定隧道不受这个限制。"
                            line.contains("x509", true) || line.contains("certificate signed by unknown authority", true) ->
                                "证书校验失败：这个 Go 程序在 Android 上找不到系统 CA（没有 /etc/ssl/certs），" +
                                    "已用 files/cacerts.pem 兜底；如果还报错，多半是手机装了抓包类代理（自签证书），" +
                                    "关掉代理或把它的证书导进系统再试。"
                            line.contains("dial tcp", true) || line.contains("lookup", true) ->
                                "域名解析失败：已用 files/r 给 cloudflared 兜 DNS，还失败就检查手机当前网络能不能上网。"
                            line.contains("failed", true) || line.contains("ERR ", true) ->
                                line.substringAfter("ERR ", line).take(200).trim()
                            else -> ""
                        }
                        if (err.isNotEmpty() && lastError != err) lastError = err
                    }
                }
            } catch (_: Throwable) {
                // 进程被杀时的 IOException，正常
            } finally {
                exited = true
                if (process === p) {
                    process = null
                    running = false
                    runningPort = 0
                    connected = false
                    if (url == null && lastError.isBlank()) lastError = "cloudflared 已退出，看 files/tunnel.log"
                    notifyChanged()
                    Log.i(TAG, "cloudflared 退出 url=$url err=$lastError")
                }
                if (exited) Unit
            }
        }

        // 看门狗：25 秒还没解析到地址就提示，别让界面一直转圈
        val startedAt = System.currentTimeMillis()
        thread(name = "cloudflared-watchdog", isDaemon = true) {
            while (running && process === p) {
                Thread.sleep(1000)
                if (!running || process !== p) return@thread
                if (url == null && System.currentTimeMillis() - startedAt > 25_000) {
                    lastError = "25 秒还没连上 Cloudflare：手机可能没有网络，或被网络限制（看 files/tunnel.log）"
                    notifyChanged()
                    return@thread
                }
                if (url != null) return@thread
            }
        }
    }

    @Synchronized
    fun stop() {
        val p = process
        process = null
        running = false
        runningPort = 0
        url = null
        connected = false
        lastError = ""
        runCatching { p?.destroy() }
        runCatching { p?.waitFor() }
        notifyChanged()
        Log.i(TAG, "cloudflared 已停止")
    }

    /**
     * 输出里抓真正的隧道地址 https://xxx-yyy-zzz.trycloudflare.com
     *
     * 坑：cloudflared 的日志里还会出现 https://api.trycloudflare.com/tunnel（它自己申请隧道用的接口域名）
     * 和 developers.cloudflare.com 这类文档链接。之前用宽泛的 [a-z0-9-]+ 会把 api.trycloudflare.com 抓走，
     * 面板就显示出一个根本不存在的"公网地址"。快速隧道的子域一定是「两个以上单词用连字符拼起来」，
     * 所以这里强制要求至少一个连字符，并把 api/www 这些固定子域排除掉。
     */
    private val URL_RE = Regex("https://(?!api\\.|www\\.)[a-z0-9]+(?:-[a-z0-9]+)+\\.trycloudflare\\.com")
}
