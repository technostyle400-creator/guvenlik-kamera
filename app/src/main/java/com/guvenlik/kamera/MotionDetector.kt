package com.guvenlik.kamera

import org.webrtc.VideoFrame

/**
 * Basit hareket algılama: her kareyi küçük bir parlaklık (luma) ızgarasına indirger,
 * önceki kareyle karşılaştırır. Ortalama fark eşiği aşarsa "hareket" sayar.
 * CPU dostu olması için yalnızca belirli aralıklarla örneklenir (kamera servisi ayarlar).
 */
class MotionDetector(
    sensitivity: Int,           // 1=düşük, 2=orta, 3=yüksek
    private val cooldownMs: Long = 8000L
) {
    private val gw = 32
    private val gh = 24
    private var prev: IntArray? = null
    private var lastTrigger = 0L

    // Yüksek hassasiyet -> düşük eşik (küçük hareketi yakalar)
    private val threshold = when (sensitivity) {
        3 -> 7
        2 -> 14
        else -> 24
    }

    /** @return hareket algılandıysa true (cooldown içinde tekrar true dönmez). */
    fun process(frame: VideoFrame): Boolean {
        val i420 = frame.buffer.toI420() ?: return false
        try {
            val w = i420.width
            val h = i420.height
            if (w <= 0 || h <= 0) return false
            val y = i420.dataY
            val stride = i420.strideY

            val grid = IntArray(gw * gh)
            var i = 0
            for (gy in 0 until gh) {
                val sy = (gy * h) / gh
                val rowBase = sy * stride
                for (gx in 0 until gw) {
                    val sx = (gx * w) / gw
                    grid[i++] = y.get(rowBase + sx).toInt() and 0xFF
                }
            }

            val p = prev
            prev = grid
            if (p == null) return false

            var sum = 0L
            for (k in grid.indices) {
                val d = grid[k] - p[k]
                sum += if (d < 0) -d else d
            }
            val avg = sum / grid.size

            if (avg >= threshold) {
                val now = System.currentTimeMillis()
                if (now - lastTrigger >= cooldownMs) {
                    lastTrigger = now
                    return true
                }
            }
            return false
        } finally {
            i420.release()
        }
    }

    fun reset() { prev = null }
}
