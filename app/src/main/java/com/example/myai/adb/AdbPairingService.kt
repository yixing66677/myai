package com.example.myai.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import java.util.concurrent.Executors

/**
 * ADB 前台服务：常驻通知展示连接状态，「配对/连接」动作通过 RemoteInput 直接输入，
 * 「断开」即停服。配对与连接均为阻塞网络，放线程池执行并持短 WakeLock。
 */
class AdbPairingService : Service() {
    companion object {
        const val ACTION_START = "com.example.myai.adb.START"
        const val ACTION_PAIR = "com.example.myai.adb.PAIR"
        const val ACTION_CONNECT = "com.example.myai.adb.CONNECT"
        const val ACTION_DISCONNECT = "com.example.myai.adb.DISCONNECT"
        const val EXTRA_INPUT = "adb_input"
        private const val CHANNEL = "adb_pairing"
        private const val NOTIF_ID = 4210

        fun start(ctx: Context) {
            val i = Intent(ctx, AdbPairingService::class.java).setAction(ACTION_START)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }
    }

    private val worker by lazy { Executors.newSingleThreadExecutor() }
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "ADB 无线调试", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIF_ID, build("正在准备…"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAIR -> submitPair(intent.getStringExtra(EXTRA_INPUT).orEmpty())
            ACTION_CONNECT -> submitConnect(intent.getStringExtra(EXTRA_INPUT).orEmpty())
            ACTION_DISCONNECT -> {
                worker.execute { AdbManager.disconnect(); main.post { refresh("已断开") } }
            }
            else -> main.post { refresh(statusLabel()) }
        }
        return START_STICKY
    }

    private fun statusLabel(): String =
        if (AdbManager.isConnected) "已连接 ${AdbManager.host}:${AdbManager.port}" else "未连接 · 可点「配对」"

    private fun submitPair(input: String) {
        refresh("配对中…")
        withWake {
            val ok = AdbManager.pair(this, input)
            main.post { refresh(if (ok) "配对成功，请点「连接」并填 连接IP:端口" else "配对失败：${AdbManager.lastPairingError()}") }
        }
    }

    private fun submitConnect(input: String) {
        refresh("连接中…")
        withWake {
            val ok = AdbManager.connect(this, input)
            main.post { refresh(statusLabel()) }
        }
    }

    private fun withWake(block: () -> Unit) = worker.execute {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myai:adb")
        wl.acquire(30_000L)
        try { block() } finally { runCatching { if (wl.isHeld) wl.release() } }
    }

    private fun refresh(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, build(text))
    }

    private fun build(text: String): Notification {
        val mut = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val imm = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0
        val dis = PendingIntent.getBroadcast(this, 1003,
            Intent(this, AdbReceiver::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or imm)
        val riPair = RemoteInput.Builder(EXTRA_INPUT).setLabel("IP:配对端口 配对码").build()
        val pairPi = PendingIntent.getBroadcast(this, 1001,
            Intent(this, AdbReceiver::class.java).setAction(ACTION_PAIR),
            PendingIntent.FLAG_UPDATE_CURRENT or mut)
        val riConn = RemoteInput.Builder(EXTRA_INPUT).setLabel("连接IP:端口").build()
        val connPi = PendingIntent.getBroadcast(this, 1002,
            Intent(this, AdbReceiver::class.java).setAction(ACTION_CONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or mut)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("ADB 无线调试")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(NotificationCompat.Action.Builder(0, "配对", pairPi).addRemoteInput(riPair).setAllowGeneratedReplies(true).build())
            .addAction(NotificationCompat.Action.Builder(0, "连接", connPi).addRemoteInput(riConn).setAllowGeneratedReplies(true).build())
            .addAction(0, "断开", dis)
            .build()
    }
}

/** 接收通知栏回复：把 RemoteInput 文本转交服务处理。 */
class AdbReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == AdbPairingService.ACTION_DISCONNECT) {
            context.startService(Intent(context, AdbPairingService::class.java).setAction(action))
            return
        }
        val results = RemoteInput.getResultsFromIntent(intent)
        val input = results?.getCharSequence(AdbPairingService.EXTRA_INPUT)?.toString().orEmpty()
        val i = Intent(context, AdbPairingService::class.java).setAction(action)
            .putExtra(AdbPairingService.EXTRA_INPUT, input)
        context.startService(i)
    }
}
