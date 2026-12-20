package com.example.myai.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.myai.R

class NetworkKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        val stopAlreadyRequested = synchronized(stopLock) {
            inForeground = true
            pendingStop
        }
        if (stopAlreadyRequested) {
            // start 之后立刻被 stop（服务还没来得及创建）。此时只能自停：
            // 若在 startForeground 之前被系统 bring down，会抛 ForegroundServiceDidNotStartInTimeException 直接杀进程。
            stopSelf()
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myai:stream").apply {
            acquire(10 * 60 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(stopLock) { inForeground = false }
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "AI 响应", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AI 正在响应中")
            .setContentText("保持网络连接")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setSilent(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "network_keepalive"
        private const val NOTIF_ID = 9527
        private val stopLock = Any()
        private var active = 0           // 请求保活的流层数（子代理嵌套 stream 会多层 start/stop）
        private var inForeground = false
        private var pendingStop = false

        fun start(context: Context) {
            synchronized(stopLock) { active++; pendingStop = false }
            val intent = Intent(context, NetworkKeepAliveService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val stopNow = synchronized(stopLock) {
                if (active > 0) active--
                when {
                    active > 0 -> false
                    inForeground -> true
                    else -> { pendingStop = true; false }
                }
            }
            if (stopNow) context.stopService(Intent(context, NetworkKeepAliveService::class.java))
        }
    }
}
