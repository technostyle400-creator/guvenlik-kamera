package com.guvenlik.kamera

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * Cihaz yöneticisi alıcısı. Yalnızca "force-lock" yetkisi ister (uzaktan ekran kilitleme).
 * Kullanıcı bunu SİSTEM ayarından elle etkinleştirir; uzaktan etkinleştirilemez.
 */
class DeviceAdmin : DeviceAdminReceiver() {
    companion object {
        fun component(ctx: Context) = ComponentName(ctx, DeviceAdmin::class.java)
    }
}
