package com.guvenlik.kamera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Duvardaki telefon (KAMERA modu).
 * Önplan servisi; ekranda görüntü göstermez, kilit ekranında/arka planda yayına devam eder.
 * Admin bağlanınca kamera+mikrofon yayını başlar. Ayrıca:
 *   - Hareket algılama -> olay yayını (admin bildirimi)
 *   - Cihaz durumu (pil/depolama/ağ) -> admin paneline periyodik yayın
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
    private val captureW = 1280
    private val captureH = 720
    private val captureFps = 24

    private var roomCode: String = ""

    // Hareket algılama
    private var motionEnabled = true
    private var sensitivity = 2
    private var motionDetector: MotionDetector? = null
    private var motionSink: VideoSink? = null
    @Volatile private var lastMotionCheck = 0L
    private val motionIntervalMs = 220L

    // Durum yayını
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusRunnable = object : Runnable {
        override fun run() {
            publishStatus()
            statusHandler.postDelayed(this, 15_000L)
        }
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
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(ch)
        }
        val n = Notification.Builder(this, channelId)
            .setContentTitle("Güvenlik kamerası aktif")
            .setContentText("Oda: $roomCode")
            .setSmallIcon(R.drawable.ic_cam)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "guvenlikcam:wl").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    // ---- Yerel medya ----
    private fun buildLocalMedia() {
        val factory = RtcCore.factory
        capturer = createCameraCapturer(usingFront)
        surfaceHelper = SurfaceTextureHelper.create("CamThread", RtcCore.eglBase.eglBaseContext)
        videoSource = factory.createVideoSource(false)
        capturer?.initialize(surfaceHelper, applicationContext, videoSource!!.capturerObserver)
        videoTrack = factory.createVideoTrack("video0", videoSource)

        audioSource = factory.createAudioSource(MediaConstraints())
        audioTrack = factory.createAudioTrack("audio0", audioSource)
        audioTrack?.setEnabled(micEnabled)

        setupMotion()
        startCapture()
    }

    private fun setupMotion() {
        motionDetector = MotionDetector(sensitivity)
        motionSink = VideoSink { frame: VideoFrame ->
            if (!motionEnabled || !capturing) return@VideoSink
            val now = System.currentTimeMillis()
            if (now - lastMotionCheck < motionIntervalMs) return@VideoSink
            lastMotionCheck = now
            try {
                if (motionDetector?.process(frame) == true) onMotion()
            } catch (e: Exception) {
                Log.w(tag, "motion işleme", e)
            }
        }
        videoTrack?.addSink(motionSink)
    }

    private fun onMotion() {
        Log.i(tag, "HAREKET algılandı")
        val j = JSONObject()
            .put("type", "motion")
            .put("ts", System.currentTimeMillis())
        signaling?.sendEvent(j)
    }

    private fun createCameraCapturer(front: Boolean): VideoCapturer? {
        val enumerator = Camera2Enumerator(applicationContext)
        val names = enumerator.deviceNames
        names.firstOrNull { enumerator.isFrontFacing(it) == front }?.let {
            return enumerator.createCapturer(it, null)
        }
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
            Log.i(tag, "kamera açıldı")
        } catch (e: Exception) {
            Log.e(tag, "startCapture hata", e)
        }
    }

    private fun stopCapture() {
        if (!capturing) return
        try {
            videoTrack?.setEnabled(false)
            capturer?.stopCapture()
        } catch (e: Exception) {
            Log.w(tag, "stopCapture", e)
        }
        capturing = false
        Log.i(tag, "kamera kapatıldı")
    }

    private fun switchCamera() {
        (capturer as? CameraVideoCapturer)?.switchCamera(null)
        usingFront = !usingFront
        motionDetector?.reset()
    }

    // ---- Sinyalleşme ----
    private fun startSignaling() {
        signaling = Signaling(
            roomCode = roomCode,
            role = Signaling.Role.CAM,
            onMessage = { _, json -> handleSignal(json) }
        ).also { it.connect() }
    }

    private fun handleSignal(j: JSONObject) {
        when (j.optString("type")) {
            "join" -> { createPeerAndOffer(); publishStatus() }
            "answer" -> {
                val sdp = SessionDescription(SessionDescription.Type.ANSWER, j.getString("sdp"))
                peer?.setRemoteDescription(SimpleSdpObserver(), sdp)
            }
            "ice" -> peer?.addIceCandidate(Sig.toIce(j))
            "cmd" -> handleCmd(j.optString("action"))
        }
    }

    private fun handleCmd(action: String) {
        when (action) {
            "cam_on" -> startCapture()
            "cam_off" -> stopCapture()
            "mic_on" -> { micEnabled = true; audioTrack?.setEnabled(true) }
            "mic_off" -> { micEnabled = false; audioTrack?.setEnabled(false) }
            "switch" -> switchCamera()
            "status" -> publishStatus()
            "motion_on" -> motionEnabled = true
            "motion_off" -> motionEnabled = false
            "bye" -> disposePeer()
        }
        if (action == "cam_on" || action == "cam_off" || action == "mic_on" || action == "mic_off")
            publishStatus()
    }

    private fun publishStatus() {
        try {
            signaling?.sendEvent(DeviceInfo.collect(applicationContext, capturing, micEnabled))
        } catch (e: Exception) {
            Log.w(tag, "status yayını", e)
        }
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
        audioTrack?.let { pc.addTrack(it, streamId) }
        peer = pc

        pc.createOffer(SimpleSdpObserver(onOk = { desc ->
            desc ?: return@SimpleSdpObserver
            pc.setLocalDescription(SimpleSdpObserver(), desc)
            signaling?.send(Sig.offer(desc.description))
        }), MediaConstraints())
    }

    private fun disposePeer() {
        try { peer?.dispose() } catch (_: Exception) {}
        peer = null
    }

    private fun stopEverything() {
        running = false
        statusHandler.removeCallbacks(statusRunnable)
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
        videoTrack = null; videoSource = null
        audioTrack = null; audioSource = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
    }

    override fun onDestroy() { stopEverything(); super.onDestroy() }

    companion object {
        const val EXTRA_ROOM = "room"
        const val EXTRA_FRONT = "front"
        const val EXTRA_MOTION = "motion"
        const val EXTRA_SENS = "sens"
        const val ACTION_STOP = "com.guvenlik.kamera.STOP"
        private const val NOTIF_ID = 42

        @Volatile var running = false
            private set

        fun start(ctx: Context, room: String, front: Boolean, motion: Boolean, sens: Int) {
            val i = Intent(ctx, CameraService::class.java).apply {
                putExtra(EXTRA_ROOM, room)
                putExtra(EXTRA_FRONT, front)
                putExtra(EXTRA_MOTION, motion)
                putExtra(EXTRA_SENS, sens)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, CameraService::class.java).apply { action = ACTION_STOP })
        }
    }
}
