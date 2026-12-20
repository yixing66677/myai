package com.example.myai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.myai.data.Store
import com.example.myai.net.ApiGateway
import com.example.myai.net.Cloudflared

/**
 * 内网穿透的承载服务（前台，带常驻通知）。
 *
 * 为什么必须要前台服务：cloudflared 是独立子进程，App 退到后台后普通进程会被系统冻结/杀掉，
 * 隧道随之断开，电脑那头就连不上了。挂前台服务后进程活着，隧道能长期在线。
 */
class TunnelService : Service() {

    companion object {
        private const val CHANNEL_ID = "lan_tunnel"
        private const val NOTIF_ID = 1002
        const val ACTION_START = "com.example.myai.TUNNEL_START"
        const val ACTION_STOP = "com.example.myai.TUNNEL_STOP"

        fun start(ctx: Context) {
            val i = Intent(ctx, TunnelService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, TunnelService::class.java).setAction(ACTION_STOP)) }
        }
    }

    private val onChange: () -> Unit = { runCatching { refreshNotification() } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
        Cloudflared.addListener(onChange)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Cloudflared.stop()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                // 端口优先用真正在监听的那个；网关还没起来就按配置里的端口试
                val port = ApiGateway.port.takeIf { it > 0 }
                    ?: Store.config.lanApiPort.coerceIn(1024, 65535)
                Cloudflared.start(this, port)
                refreshNotification()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Cloudflared.removeListener(onChange)
        Cloudflared.stop()
        super.onDestroy()
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "内网穿透", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TunnelService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val u = Cloudflared.url
        val text = when {
            u != null -> "公网地址：$u"
            Cloudflared.lastError.isNotBlank() -> Cloudflared.lastError
            else -> "正在连接 Cloudflare，通常 5~15 秒出地址"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("内网穿透运行中")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, "停止穿透", stop)
            .build()
    }

    private fun refreshNotification() {
        runCatching {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.notify(NOTIF_ID, buildNotification())
        }
    }
}
