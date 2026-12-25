package com.guvenlik.kamera

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONObject

/** Kamera-telefonun durum bilgisini toplar (admin panelinde gösterilir). */
object DeviceInfo {

    fun collect(ctx: Context, camOn: Boolean, micOn: Boolean): JSONObject {
        val j = JSONObject()
        j.put("type", "status")
        j.put("ts", System.currentTimeMillis())
        j.put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
        j.put("android", "Android ${Build.VERSION.RELEASE}")
        j.put("uptime", SystemClock.elapsedRealtime())
        j.put("cam", camOn)
        j.put("mic", micOn)

        // Pil
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val status: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            j.put("battery", level)
            j.put("charging", plugged != 0)
        } catch (_: Exception) {
            j.put("battery", -1)
            j.put("charging", false)
        }

        // Depolama (dahili veri bölümü)
        try {
            val stat = StatFs(ctx.filesDir.absolutePath)
            val freeB = stat.availableBytes
            val totalB = stat.totalBytes
            j.put("storageFreeGB", bytesToGb(freeB))
            j.put("storageTotalGB", bytesToGb(totalB))
        } catch (_: Exception) {}

        // Ağ
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork
            val caps = cm.getNetworkCapabilities(net)
            val type = when {
                caps == null -> "Yok"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobil"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Diğer"
            }
            j.put("network", type)
            if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val down = caps.linkDownstreamBandwidthKbps
                if (down > 0) j.put("linkMbps", down / 1000)
            }
        } catch (_: Exception) {
            j.put("network", "?")
        }

        return j
    }

    private fun bytesToGb(b: Long): Double =
        (b.toDouble() / (1024.0 * 1024.0 * 1024.0) * 10).toLong() / 10.0
}
