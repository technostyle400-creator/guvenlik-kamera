package com.guvenlik.kamera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color as GColor
import android.location.LocationManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Duvardaki telefon (KAMERA modu). Önplan servisi; ekranda görüntü göstermez.
 * Kamera VEYA ekran yayınlar. Admin bağlanınca yayın başlar. Ayrıca:
 *   - Hareket algılama -> olay yayını
 *   - Cihaz durumu -> admin paneli
 *   - Uzaktan KAYIT (video+ses mp4) başlat/durdur
 *   - İki yönlü ses (admin konuşur, buradan duyulur) otomatik desteklenir
 */
class CameraService : Service() {

    private val tag = "CameraService"

    private var signaling: Signaling? = null
    private var peer: PeerConnection? = null

    private var capturer: VideoCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: org.webrtc.VideoSource? = null
    private var videoTrack: org.webrtc.VideoTrack? = null
    private var audioSource: org.webrtc.AudioSource? = null
    private var audioTrack: org.webrtc.AudioTrack? = null

    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var capturing = false
    @Volatile private var micEnabled = true
    private var usingFront = false
    private var screenMode = false
    private var projectionData: Intent? = null
    private var captureW = 1280
    private var captureH = 720
    private val captureFps = 24

    private var roomCode: String = ""

    // Hareket
    private var motionEnabled = true
    private var sensitivity = 2
    private var motionDetector: MotionDetector? = null
    private var motionSink: VideoSink? = null
    @Volatile private var lastMotionCheck = 0L
    private val motionIntervalMs = 220L

    // Kayıt
    private var recorder: Recorder? = null
    @Volatile private var recording = false
    private var lastRecFile: String? = null

    // Siren
    private var sirenPlayer: MediaPlayer? = null
    @Volatile private var sirenOn = false

    // Dosya aktarımı (kayıt indirme)
    private var fileDc: DataChannel? = null
    @Volatile private var sendingFile = false

    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusRunnable = object : Runnable {
        override fun run() { publishStatus(); statusHandler.postDelayed(this, 15_000L) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopEverything(); stopSelf(); return START_NOT_STICKY }
        }

        roomCode = intent?.getStringExtra(EXTRA_ROOM)?.trim().orEmpty()
        usingFront = intent?.getBooleanExtra(EXTRA_FRONT, false) ?: false
        motionEnabled = intent?.getBooleanExtra(EXTRA_MOTION, true) ?: true
        sensitivity = intent?.getIntExtra(EXTRA_SENS, 2) ?: 2
        screenMode = intent?.getStringExtra(EXTRA_MODE) == MODE_SCREEN
        if (screenMode) {
            projectionData = intent?.getParcelableExtra(EXTRA_PROJECTION)
            motionEnabled = false // ekranda hareket algılama anlamsız
        } else {
            // Kamera modu yapılandırmasını kaydet (yeniden başlatmada boot için)
            getSharedPreferences("gk", MODE_PRIVATE).edit()
                .putString("room", roomCode).putBoolean("front", usingFront)
                .putBoolean("motion", motionEnabled).putInt("sens", sensitivity).apply()
        }

        startForegroundSafe()
        acquireWakeLock()

        if (roomCode.isNotEmpty() && signaling == null) {
            RtcCore.init(applicationContext)
            buildLocalMedia()
            startSignaling()
            statusHandler.postDelayed(statusRunnable, 5_000L)
        }
        running = true
        return START_STICKY
    }

    private fun startForegroundSafe() {
        val channelId = "kamera_servis"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Kamera servisi", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false); lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(ch)
        }
        val n = Notification.Builder(this, channelId)
            .setContentTitle(if (screenMode) "Ekran paylaşımı aktif" else "Güvenlik kamerası aktif")
            .setContentText("Oda: $roomCode")
            .setSmallIcon(R.drawable.ic_cam).setOngoing(true).build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = if (screenMode)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            // Konum izni verilmişse "cihazı bul" için location tipini de ekle
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasLocPerm())
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            startForeground(NOTIF_ID, n, type)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "guvenlikcam:wl").apply {
            setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L)
        }
    }

    // ---- Yerel medya ----
    private fun buildLocalMedia() {
        val factory = RtcCore.factory
        computeCaptureSize()
        capturer = if (screenMode) createScreenCapturer() else createCameraCapturer(usingFront)
        surfaceHelper = SurfaceTextureHelper.create("CamThread", RtcCore.eglBase.eglBaseContext)
        videoSource = factory.createVideoSource(screenMode) // ekran için isScreencast=true
        capturer?.initialize(surfaceHelper, applicationContext, videoSource!!.capturerObserver)
        videoTrack = factory.createVideoTrack("video0", videoSource)

        audioSource = factory.createAudioSource(MediaConstraints())
        audioTrack = factory.createAudioTrack("audio0", audioSource)
        audioTrack?.setEnabled(micEnabled)

        if (!screenMode) setupMotion()
        startCapture()
    }

    private fun computeCaptureSize() {
        if (screenMode) {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(m)
            var w = m.widthPixels; var h = m.heightPixels
            val maxSide = 1280
            val scale = maxSide.toFloat() / maxOf(w, h)
            if (scale < 1f) { w = (w * scale).toInt(); h = (h * scale).toInt() }
            // çift sayı (kodlayıcı ister)
            captureW = w / 2 * 2; captureH = h / 2 * 2
        } else {
            captureW = 1280; captureH = 720
        }
    }

    private fun createScreenCapturer(): VideoCapturer? {
        val data = projectionData ?: return null
        return ScreenCapturerAndroid(data, object : MediaProjection.Callback() {
            override fun onStop() { Log.i(tag, "ekran paylaşımı sistemce durduruldu") }
        })
    }

    private fun setupMotion() {
        motionDetector = MotionDetector(sensitivity)
        motionSink = VideoSink { frame: VideoFrame ->
            if (!motionEnabled || !capturing) return@VideoSink
            val now = System.currentTimeMillis()
            if (now - lastMotionCheck < motionIntervalMs) return@VideoSink
            lastMotionCheck = now
            try { if (motionDetector?.process(frame) == true) onMotion() }
            catch (e: Exception) { Log.w(tag, "motion", e) }
        }
        videoTrack?.addSink(motionSink)
    }

    private fun onMotion() {
        signaling?.sendEvent(JSONObject().put("type", "motion").put("ts", System.currentTimeMillis()))
    }

    private fun createCameraCapturer(front: Boolean): VideoCapturer? {
        val enumerator = Camera2Enumerator(applicationContext)
        val names = enumerator.deviceNames
        names.firstOrNull { enumerator.isFrontFacing(it) == front }?.let { return enumerator.createCapturer(it, null) }
        names.firstOrNull()?.let { return enumerator.createCapturer(it, null) }
        return null
    }

    private fun startCapture() {
        if (capturing) return
        try {
            capturer?.startCapture(captureW, captureH, captureFps)
            videoTrack?.setEnabled(true)
            motionDetector?.reset()
            capturing = true
        } catch (e: Exception) { Log.e(tag, "startCapture", e) }
    }

    private fun stopCapture() {
        if (!capturing) return
        try { videoTrack?.setEnabled(false); capturer?.stopCapture() } catch (e: Exception) { Log.w(tag, "stopCapture", e) }
        capturing = false
    }

    private fun switchCamera() {
        if (screenMode) return
        (capturer as? CameraVideoCapturer)?.switchCamera(null)
        usingFront = !usingFront
        motionDetector?.reset()
    }

    // ---- Kayıt ----
    private fun startRecording() {
        if (recording) return
        val vt = videoTrack ?: return
        try {
            val dir = recDir()
            if (!dir.exists()) dir.mkdirs()
            val name = "kayit_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val file = File(dir, name)
            val rec = Recorder(RtcCore.eglBase.eglBaseContext, file, captureW, captureH, captureFps)
            rec.start()
            vt.addSink(rec.videoSink())
            recorder = rec
            recording = true
            lastRecFile = file.absolutePath
            Log.i(tag, "KAYIT başladı: $name")
        } catch (e: Exception) {
            Log.e(tag, "kayıt başlatılamadı", e)
            recording = false
        }
        publishStatus()
    }

    private fun stopRecording() {
        if (!recording) return
        val rec = recorder
        try { rec?.videoSink()?.let { videoTrack?.removeSink(it) } } catch (_: Exception) {}
        val file = try { rec?.stop() } catch (e: Exception) { Log.w(tag, "kayıt durdurma", e); null }
        recorder = null
        recording = false
        lastRecFile = file?.absolutePath
        file?.let {
            signaling?.sendEvent(JSONObject().put("type", "rec_done").put("name", it.name).put("ts", System.currentTimeMillis()))
            copyToGallery(it)   // kamera telefonun Galerisinde görünsün
        }
        publishStatus()
    }

    // ---- Siren ----
    private fun startSiren() {
        if (sirenOn) return
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            sirenPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                )
                setDataSource(applicationContext, uri)
                isLooping = true
                prepare(); start()
            }
            sirenOn = true
        } catch (e: Exception) { Log.w(tag, "siren", e); sirenOn = false }
        publishStatus()
    }

    private fun stopSiren() {
        try { sirenPlayer?.stop(); sirenPlayer?.release() } catch (_: Exception) {}
        sirenPlayer = null; sirenOn = false
        publishStatus()
    }

    private fun lockDevice() {
        try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (dpm.isAdminActive(DeviceAdmin.component(this))) {
                dpm.lockNow()
            } else {
                signaling?.sendEvent(JSONObject().put("type", "toast")
                    .put("msg", "Cihaz yöneticisi etkin değil (telefonda etkinleştirin)"))
            }
        } catch (e: Exception) {
            Log.w(tag, "lock", e)
            signaling?.sendEvent(JSONObject().put("type", "toast").put("msg", "Kilitlenemedi"))
        }
    }

    private fun dpm() = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private fun ownerReboot() {
        try {
            val d = dpm(); val c = DeviceAdmin.component(this)
            if (d.isDeviceOwnerApp(packageName)) d.reboot(c)
            else signaling?.sendEvent(JSONObject().put("type", "toast").put("msg", "Yeniden başlatma yalnızca Device Owner modunda"))
        } catch (e: Exception) { Log.w(tag, "reboot", e)
            signaling?.sendEvent(JSONObject().put("type", "toast").put("msg", "Yeniden başlatılamadı")) }
    }

    private fun setStayOn(on: Boolean) {
        try {
            val d = dpm(); val c = DeviceAdmin.component(this)
            if (d.isDeviceOwnerApp(packageName)) {
                d.setGlobalSetting(c, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, if (on) "7" else "0")
                toast(if (on) "Şarjda ekran açık" else "Normal")
            } else {
                // Device Owner değil: WRITE_SECURE_SETTINGS (ADB ile verilmişse) dene
                Settings.Global.putInt(contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, if (on) 7 else 0)
                toast(if (on) "Şarjda ekran açık" else "Normal")
            }
        } catch (e: Exception) { Log.w(tag, "stayon", e)
            toast("Bu ayar için Device Owner veya ADB izni (WRITE_SECURE_SETTINGS) gerekir") }
    }

    private fun toast(msg: String) {
        signaling?.sendEvent(JSONObject().put("type", "toast").put("msg", msg))
    }

    private fun hasLocPerm() =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun reportLocation() {
        if (!hasLocPerm()) { toast("Konum izni verilmemiş"); return }
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (loc != null) {
                signaling?.sendEvent(JSONObject().put("type", "location")
                    .put("lat", loc.latitude).put("lon", loc.longitude)
                    .put("acc", loc.accuracy).put("ts", System.currentTimeMillis()))
            } else toast("Konum alınamadı (henüz sabit yok)")
        } catch (e: SecurityException) { toast("Konum izni yok") }
        catch (e: Exception) { Log.w(tag, "locate", e); toast("Konum hatası") }
    }

    private fun setBrightness(low: Boolean) {
        if (!Settings.System.canWrite(this)) { toast("Parlaklık izni (WRITE_SETTINGS) verilmemiş"); return }
        try {
            val cr = contentResolver
            val p = getSharedPreferences("gk", MODE_PRIVATE)
            if (low) {
                val cur = try { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) } catch (_: Exception) { 128 }
                p.edit().putInt("brightPrev", cur).apply()
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 1)
                toast("Ekran karartıldı")
            } else {
                val prev = p.getInt("brightPrev", 128)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, prev)
                toast("Parlaklık geri alındı")
            }
        } catch (e: Exception) { Log.w(tag, "brightness", e); toast("Parlaklık ayarlanamadı") }
    }

    private var overlayView: TextView? = null
    private fun showOverlayMessage(text: String) {
        if (!Settings.canDrawOverlays(this)) { toast("Ekran üzeri çizim izni verilmemiş"); return }
        statusHandler.post {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                removeOverlay(wm)
                val tv = TextView(this).apply {
                    this.text = text
                    setTextColor(GColor.WHITE)
                    setBackgroundColor(GColor.argb(220, 20, 20, 20))
                    textSize = 22f
                    setPadding(48, 48, 48, 48)
                }
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.CENTER }
                wm.addView(tv, lp)
                overlayView = tv
                statusHandler.postDelayed({ removeOverlay(wm) }, 7000)
                toast("Mesaj gösterildi")
            } catch (e: Exception) { Log.w(tag, "overlay", e); toast("Mesaj gösterilemedi") }
        }
    }
    private fun removeOverlay(wm: WindowManager) {
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        overlayView = null
    }

    private fun setAutoLock() {
        try {
            val d = dpm(); val c = DeviceAdmin.component(this)
            if (d.isAdminActive(c)) { d.setMaximumTimeToLock(c, 15_000L); toast("Oto-kilit 15 sn") }
            else toast("Cihaz yöneticisi etkin değil")
        } catch (e: Exception) { Log.w(tag, "autolock", e) }
    }

    /** Yayını tazele: peer'i kapat, yakalamayı yenile, admin'den yeniden katılmasını iste. */
    private fun restartStream() {
        disposePeer()
        stopCapture()
        startCapture()
        signaling?.sendEvent(JSONObject().put("type", "rejoin"))
    }

    // ---- Sinyalleşme ----
    private fun startSignaling() {
        signaling = Signaling(
            roomCode = roomCode, role = Signaling.Role.CAM,
            onMessage = { _, json -> handleSignal(json) }
        ).also { it.connect() }
    }

    private fun handleSignal(j: JSONObject) {
        when (j.optString("type")) {
            "join" -> { createPeerAndOffer(); publishStatus() }
            "answer" -> peer?.setRemoteDescription(SimpleSdpObserver(),
                SessionDescription(SessionDescription.Type.ANSWER, j.getString("sdp")))
            "ice" -> peer?.addIceCandidate(Sig.toIce(j))
            "cmd" -> handleCmd(j)
        }
    }

    private fun handleCmd(j: JSONObject) {
        val action = j.optString("action")
        when (action) {
            "cam_on" -> startCapture()
            "cam_off" -> stopCapture()
            "mic_on" -> { micEnabled = true; audioTrack?.setEnabled(true) }
            "mic_off" -> { micEnabled = false; audioTrack?.setEnabled(false) }
            "switch" -> switchCamera()
            "status" -> publishStatus()
            "motion_on" -> motionEnabled = true
            "motion_off" -> motionEnabled = false
            "rec_start" -> startRecording()
            "rec_stop" -> stopRecording()
            "siren_on" -> startSiren()
            "siren_off" -> stopSiren()
            "restart" -> restartStream()
            "lock" -> lockDevice()
            "reboot" -> ownerReboot()
            "stayon_on" -> setStayOn(true)
            "stayon_off" -> setStayOn(false)
            "locate" -> reportLocation()
            "dim" -> setBrightness(true)
            "bright" -> setBrightness(false)
            "msg" -> showOverlayMessage(j.optString("text").ifBlank { "Mesaj" })
            "autolock" -> setAutoLock()
            "bye" -> disposePeer()
        }
        if (action in setOf("cam_on", "cam_off", "mic_on", "mic_off")) publishStatus()
    }

    private fun publishStatus() {
        try {
            val j = DeviceInfo.collect(applicationContext, capturing, micEnabled)
            j.put("recording", recording)
            j.put("siren", sirenOn)
            j.put("mode", if (screenMode) "ekran" else "kamera")
            j.put("owner", try { dpm().isDeviceOwnerApp(packageName) } catch (_: Exception) { false })
            lastRecFile?.let { j.put("lastRec", File(it).name) }
            signaling?.sendEvent(j)
        } catch (e: Exception) { Log.w(tag, "status", e) }
    }

    private fun createPeerAndOffer() {
        disposePeer()
        if (!capturing) startCapture()
        val pc = RtcCore.factory.createPeerConnection(
            RtcCore.rtcConfig(),
            object : PeerConnection.Observer {
                override fun onIceCandidate(c: IceCandidate) { signaling?.send(Sig.ice(c)) }
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) { Log.i(tag, "ICE: $s") }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {}
                override fun onAddStream(s: org.webrtc.MediaStream?) {}
                override fun onRemoveStream(s: org.webrtc.MediaStream?) {}
                override fun onDataChannel(d: org.webrtc.DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: org.webrtc.RtpReceiver?, s: Array<out org.webrtc.MediaStream>?) {}
            }
        ) ?: return

        val streamId = listOf("gk-stream")
        videoTrack?.let { pc.addTrack(it, streamId) }
        audioTrack?.let { pc.addTrack(it, streamId) }  // sendrecv -> admin'den gelen sesi de kabul eder
        peer = pc

        // Kayıt indirme için veri kanalı
        try { setupFileChannel(pc.createDataChannel("files", DataChannel.Init())) }
        catch (e: Exception) { Log.w(tag, "datachannel", e) }

        pc.createOffer(SimpleSdpObserver(onOk = { desc ->
            desc ?: return@SimpleSdpObserver
            pc.setLocalDescription(SimpleSdpObserver(), desc)
            signaling?.send(Sig.offer(desc.description))
        }), MediaConstraints())
    }

    // ---- Dosya aktarımı (DataChannel) ----
    private fun recDir(): File = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir

    private fun setupFileChannel(dc: DataChannel) {
        fileDc = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                try {
                    val bytes = ByteArray(buffer.data.remaining()); buffer.data.get(bytes)
                    val j = JSONObject(String(bytes, Charsets.UTF_8))
                    when (j.optString("op")) {
                        "list" -> sendFileList()
                        "get" -> sendFile(j.optString("name"))
                    }
                } catch (e: Exception) { Log.w(tag, "dc msg", e) }
            }
        })
    }

    private fun dcSendText(s: String) {
        fileDc?.send(DataChannel.Buffer(ByteBuffer.wrap(s.toByteArray(Charsets.UTF_8)), false))
    }

    private fun sendFileList() {
        val arr = org.json.JSONArray()
        recDir().listFiles { f -> f.isFile && f.name.endsWith(".mp4") }?.sortedByDescending { it.lastModified() }
            ?.forEach { f -> arr.put(JSONObject().put("name", f.name).put("size", f.length()).put("ts", f.lastModified())) }
        dcSendText(JSONObject().put("op", "list").put("files", arr).toString())
    }

    private fun sendFile(name: String) {
        // Güvenlik: yalnızca kendi kayıt klasöründeki .mp4; yol gezinmesi yok
        if (sendingFile) { dcSendText(JSONObject().put("op", "err").put("msg", "Önceki aktarım sürüyor").toString()); return }
        if (name.contains("/") || name.contains("\\") || !name.endsWith(".mp4")) return
        val file = File(recDir(), name)
        if (!file.exists() || file.parentFile != recDir()) return
        sendingFile = true
        Thread {
            try {
                dcSendText(JSONObject().put("op", "begin").put("name", name).put("size", file.length()).toString())
                file.inputStream().use { input ->
                    val buf = ByteArray(16 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        val dc = fileDc ?: break
                        if (dc.state() != DataChannel.State.OPEN) break
                        // Akış kontrolü: tampon şiştiyse bekle
                        var guard = 0
                        while ((fileDc?.bufferedAmount() ?: 0) > 1_000_000L && guard++ < 2000) Thread.sleep(5)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(buf.copyOf(n)), true))
                    }
                }
                dcSendText(JSONObject().put("op", "end").put("name", name).toString())
            } catch (e: Exception) { Log.w(tag, "sendFile", e) }
            finally { sendingFile = false }
        }.start()
    }

    private fun copyToGallery(file: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        Thread {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/GuvenlikKamera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val cr = contentResolver
                val uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@Thread
                cr.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                values.clear(); values.put(MediaStore.Video.Media.IS_PENDING, 0)
                cr.update(uri, values, null, null)
                Log.i(tag, "galeriye eklendi: ${file.name}")
            } catch (e: Exception) { Log.w(tag, "galeri", e) }
        }.start()
    }

    private fun disposePeer() {
        try { fileDc?.dispose() } catch (_: Exception) {}; fileDc = null
        try { peer?.dispose() } catch (_: Exception) {}; peer = null
    }

    private fun stopEverything() {
        running = false
        statusHandler.removeCallbacks(statusRunnable)
        if (recording) stopRecording()
        if (sirenOn) stopSiren()
        try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).let { removeOverlay(it) } } catch (_: Exception) {}
        disposePeer()
        signaling?.close(); signaling = null
        try { motionSink?.let { videoTrack?.removeSink(it) } } catch (_: Exception) {}
        motionSink = null; motionDetector = null
        try { capturer?.stopCapture() } catch (_: Exception) {}
        capturing = false
        try { capturer?.dispose() } catch (_: Exception) {}
        try { surfaceHelper?.dispose() } catch (_: Exception) {}
        try { videoTrack?.dispose() } catch (_: Exception) {}
        try { videoSource?.dispose() } catch (_: Exception) {}
        try { audioTrack?.dispose() } catch (_: Exception) {}
        try { audioSource?.dispose() } catch (_: Exception) {}
        capturer = null; surfaceHelper = null
        videoTrack = null; videoSource = null; audioTrack = null; audioSource = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
    }

    override fun onDestroy() { stopEverything(); super.onDestroy() }

    companion object {
        const val EXTRA_ROOM = "room"
        const val EXTRA_FRONT = "front"
        const val EXTRA_MOTION = "motion"
        const val EXTRA_SENS = "sens"
        const val EXTRA_MODE = "mode"
        const val EXTRA_PROJECTION = "projection"
        const val MODE_SCREEN = "screen"
        const val ACTION_STOP = "com.guvenlik.kamera.STOP"
        private const val NOTIF_ID = 42

        @Volatile var running = false
            private set

        fun start(ctx: Context, room: String, front: Boolean, motion: Boolean, sens: Int) {
            val i = Intent(ctx, CameraService::class.java).apply {
                putExtra(EXTRA_ROOM, room); putExtra(EXTRA_FRONT, front)
                putExtra(EXTRA_MOTION, motion); putExtra(EXTRA_SENS, sens)
                putExtra(EXTRA_MODE, "camera")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun startScreen(ctx: Context, room: String, projection: Intent) {
            val i = Intent(ctx, CameraService::class.java).apply {
                putExtra(EXTRA_ROOM, room); putExtra(EXTRA_MODE, MODE_SCREEN)
                putExtra(EXTRA_PROJECTION, projection)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, CameraService::class.java).apply { action = ACTION_STOP })
        }
    }
}
