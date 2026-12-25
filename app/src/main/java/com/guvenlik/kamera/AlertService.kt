package com.guvenlik.kamera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ADMIN tarafında arka planda çalışan uyarı servisi.
 * Olay kanalını (hareket) dinler; uygulama kapalı/ekran kilitliyken bile
 * yüksek öncelikli, sesli-titreşimli bildirim gösterir.
 */
class AlertService : Service() {

    private var signaling: Signaling? = null
    private var room: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopEverything(); stopSelf(); return START_NOT_STICKY }

        room = intent?.getStringExtra(EXTRA_ROOM)?.trim().orEmpty()
        createChannels()
        startForegroundSafe()

        if (room.isNotEmpty() && signaling == null) {
            signaling = Signaling(
                roomCode = room,
                role = Signaling.Role.ALERT,
                onMessage = { _, json -> handle(json) }
            ).also { it.connect() }
        }
        running = true
        return START_STICKY
    }

    private fun handle(j: JSONObject) {
        when (j.optString("type")) {
            "motion" -> notifyMotion(j.optLong("ts", System.currentTimeMillis()))
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SILENT, "Uyarı servisi", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
            }
        )
        val alarm = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Hareket uyarıları", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 200, 400)
                setSound(
                    alarm,
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
        )
    }

    private fun startForegroundSafe() {
        val n = Notification.Builder(this, CH_SILENT)
            .setContentTitle("İzleme açık")
            .setContentText("Oda: $room • hareket bildirimleri aktif")
            .setSmallIcon(R.drawable.ic_cam)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun notifyMotion(ts: Long) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ts))
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CH_ALERT)
            .setContentTitle("⚠ Hareket algılandı")
            .setContentText("$time • Oda: $room")
            .setSmallIcon(R.drawable.ic_cam)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(ALERT_ID + (ts % 1000).toInt(), n)
    }

    private fun stopEverything() {
        running = false
        signaling?.close(); signaling = null
    }

    override fun onDestroy() { stopEverything(); super.onDestroy() }

    companion object {
        const val EXTRA_ROOM = "room"
        const val ACTION_STOP = "com.guvenlik.kamera.ALERT_STOP"
        private const val CH_SILENT = "uyari_servis"
        private const val CH_ALERT = "uyari_hareket"
        private const val NOTIF_ID = 77
        private const val ALERT_ID = 1000

        @Volatile var running = false
            private set

        fun start(ctx: Context, room: String) {
            val i = Intent(ctx, AlertService::class.java).putExtra(EXTRA_ROOM, room)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AlertService::class.java).apply { action = ACTION_STOP })
        }
    }
}
