package com.guvenlik.kamera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Telefon yeniden başlayınca, kullanıcı "otomatik başlat"ı açtıysa kamera servisini
 * tekrar ayağa kaldırır. (Yalnızca kamera modu; ekran paylaşımı sistem izni gerektirir.)
 * Not: Android 14+ bazı cihazlarda arka plandan kamera servisini engelleyebilir;
 * bu durumda uygulamayı bir kez açmak yeterli.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val p = context.getSharedPreferences("gk", Context.MODE_PRIVATE)
        if (!p.getBoolean("autostart", false)) return
        val room = p.getString("room", "")?.trim().orEmpty()
        if (room.length < 4) return

        try {
            CameraService.start(
                context, room,
                p.getBoolean("front", false),
                p.getBoolean("motion", true),
                p.getInt("sens", 2)
            )
            Log.i("BootReceiver", "kamera servisi yeniden başlatıldı")
        } catch (e: Exception) {
            Log.w("BootReceiver", "otomatik başlatma engellendi", e)
        }
    }
}
