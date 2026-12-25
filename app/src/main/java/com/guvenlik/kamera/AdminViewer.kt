package com.guvenlik.kamera

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * İzleyen telefon (ADMIN modu). Kameraya bağlanır, görüntüyü ekrana çizer,
 * sesi otomatik oynatır ve uzaktan kamera/mikrofon komutları gönderir.
 */
class AdminViewer(
    private val context: Context,
    private val renderer: SurfaceViewRenderer,
    private val onState: (String) -> Unit,
    private val onMotion: (Long) -> Unit = {},
    private val onStatus: (JSONObject) -> Unit = {},
    private val onLocation: (Double, Double, Float) -> Unit = { _, _, _ -> },
    private val onFiles: (JSONArray) -> Unit = {},
    private val onTransfer: (name: String, pct: Int, done: Boolean, savedPath: String?) -> Unit = { _, _, _, _ -> }
) {
    private val tag = "AdminViewer"
    private var signaling: Signaling? = null
    private var peer: PeerConnection? = null
    private var remoteVideo: VideoTrack? = null
    private var localAudioSource: org.webrtc.AudioSource? = null
    private var localAudioTrack: org.webrtc.AudioTrack? = null

    // Dosya indirme (kayıtlar)
    private var fileDc: DataChannel? = null
    private var dlName: String? = null
    private var dlSize = 0L
    private var dlReceived = 0L
    private var dlOut: OutputStream? = null
    private var dlUri: Uri? = null
    private var dlFile: File? = null
    private var lastSavedUri: Uri? = null

    fun start(roomCode: String) {
        RtcCore.init(context)
        renderer.init(RtcCore.eglBase.eglBaseContext, null)
        renderer.setEnableHardwareScaler(true)

        signaling = Signaling(
            roomCode = roomCode,
            role = Signaling.Role.ADMIN,
            onReady = {
                onState("Bağlanıyor…")
                // Kameraya "katıldım" de; kamera teklifi (offer) yollayacak
                signaling?.send(Sig.join())
            },
            onLost = { onState("Sinyal koptu, yeniden deneniyor…") },
            onMessage = { topic, json -> handleSignal(topic, json) }
        ).also { it.connect() }
    }

    private fun handleSignal(topic: String, j: JSONObject) {
        when (j.optString("type")) {
            "offer" -> onOffer(j.getString("sdp"))
            "ice" -> if (!topic.endsWith("/evt")) peer?.addIceCandidate(Sig.toIce(j))
            "motion" -> onMotion(j.optLong("ts", System.currentTimeMillis()))
            "status" -> onStatus(j)
            "rejoin" -> signaling?.send(Sig.join())
            "toast" -> onState(j.optString("msg"))
            "location" -> onLocation(j.optDouble("lat"), j.optDouble("lon"), j.optDouble("acc").toFloat())
        }
    }

    fun requestStatus() = signaling?.send(Sig.cmd("status"))

    private fun onOffer(sdp: String) {
        createPeer()
        val pc = peer ?: return
        pc.setRemoteDescription(
            SimpleSdpObserver(onOk = {
                addLocalMic(pc)
                pc.createAnswer(SimpleSdpObserver(onOk = { desc ->
                    desc ?: return@SimpleSdpObserver
                    pc.setLocalDescription(SimpleSdpObserver(), desc)
                    signaling?.send(Sig.answer(desc.description))
                }), MediaConstraints())
            }),
            SessionDescription(SessionDescription.Type.OFFER, sdp)
        )
    }

    private fun createPeer() {
        try { peer?.dispose() } catch (_: Exception) {}
        remoteVideo = null
        peer = RtcCore.factory.createPeerConnection(
            RtcCore.rtcConfig(),
            object : PeerConnection.Observer {
                override fun onIceCandidate(c: IceCandidate) { signaling?.send(Sig.ice(c)) }
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    Log.i(tag, "ICE: $s")
                    when (s) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> onState("Canlı")
                        PeerConnection.IceConnectionState.DISCONNECTED -> onState("Bağlantı zayıf…")
                        PeerConnection.IceConnectionState.FAILED -> onState("Bağlantı başarısız")
                        else -> {}
                    }
                }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {}
                override fun onAddStream(s: org.webrtc.MediaStream?) {}
                override fun onRemoveStream(s: org.webrtc.MediaStream?) {}
                override fun onDataChannel(d: DataChannel?) { d?.let { setupFileChannel(it) } }
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out org.webrtc.MediaStream>?) {
                    val track = receiver?.track() ?: return
                    if (track.kind() == MediaStreamTrack.VIDEO_TRACK_KIND && track is VideoTrack) {
                        remoteVideo = track
                        track.setEnabled(true)
                        track.addSink(renderer)
                    }
                    // Ses: WebRTC ses modülü otomatik oynatır, ek iş gerekmez.
                }
            }
        )
    }

    /** Admin mikrofonunu peer'e ekle (bas-konuş). Varsayılan kapalı. */
    private fun addLocalMic(pc: PeerConnection) {
        if (localAudioTrack != null) return
        try {
            val src = RtcCore.factory.createAudioSource(MediaConstraints())
            val track = RtcCore.factory.createAudioTrack("adm-audio", src)
            track.setEnabled(false)
            pc.addTrack(track, listOf("gk-admin"))
            localAudioSource = src
            localAudioTrack = track
        } catch (e: Exception) { Log.w(tag, "mic eklenemedi", e) }
    }

    // ---- Uzaktan komutlar ----
    fun camOn() = signaling?.send(Sig.cmd("cam_on"))
    fun camOff() = signaling?.send(Sig.cmd("cam_off"))
    fun micOn() = signaling?.send(Sig.cmd("mic_on"))
    fun micOff() = signaling?.send(Sig.cmd("mic_off"))
    fun switchCamera() = signaling?.send(Sig.cmd("switch"))
    fun recStart() = signaling?.send(Sig.cmd("rec_start"))
    fun recStop() = signaling?.send(Sig.cmd("rec_stop"))
    fun sirenOn() = signaling?.send(Sig.cmd("siren_on"))
    fun sirenOff() = signaling?.send(Sig.cmd("siren_off"))
    fun restart() = signaling?.send(Sig.cmd("restart"))
    fun lock() = signaling?.send(Sig.cmd("lock"))

    // ---- Kayıt indirme (DataChannel) ----
    private fun setupFileChannel(dc: DataChannel) {
        fileDc = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() { if (dc.state() == DataChannel.State.OPEN) requestFiles() }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) { onChunk(buffer.data) }
                else {
                    try {
                        val bytes = ByteArray(buffer.data.remaining()); buffer.data.get(bytes)
                        onControl(JSONObject(String(bytes, Charsets.UTF_8)))
                    } catch (e: Exception) { Log.w(tag, "dc ctrl", e) }
                }
            }
        })
    }

    private fun onControl(j: JSONObject) {
        when (j.optString("op")) {
            "list" -> onFiles(j.optJSONArray("files") ?: JSONArray())
            "begin" -> beginDownload(j.optString("name"), j.optLong("size"))
            "end" -> finishDownload()
            "err" -> onState(j.optString("msg"))
        }
    }

    private fun beginDownload(name: String, size: Long) {
        dlName = name; dlSize = size; dlReceived = 0
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GuvenlikKamera")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                dlUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                dlOut = dlUri?.let { context.contentResolver.openOutputStream(it) }
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                if (!dir.exists()) dir.mkdirs()
                val f = File(dir, name); dlFile = f; dlOut = f.outputStream()
            }
            onTransfer(name, 0, false, null)
        } catch (e: Exception) { Log.w(tag, "beginDownload", e); onState("İndirme başlatılamadı") }
    }

    private fun onChunk(data: ByteBuffer) {
        val out = dlOut ?: return
        try {
            val bytes = ByteArray(data.remaining()); data.get(bytes)
            out.write(bytes); dlReceived += bytes.size
            val pct = if (dlSize > 0) ((dlReceived * 100) / dlSize).toInt() else 0
            onTransfer(dlName ?: "", pct, false, null)
        } catch (e: Exception) { Log.w(tag, "chunk", e) }
    }

    private fun finishDownload() {
        try { dlOut?.flush(); dlOut?.close() } catch (_: Exception) {}
        var path: String? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                dlUri?.let {
                    val v = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    context.contentResolver.update(it, v, null, null)
                }
                lastSavedUri = dlUri
                path = "İndirilenler/GuvenlikKamera"
            } else {
                lastSavedUri = dlFile?.let {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
                }
                path = dlFile?.absolutePath
            }
        } catch (e: Exception) { Log.w(tag, "finish", e) }
        onTransfer(dlName ?: "", 100, true, path)
        dlOut = null; dlUri = null; dlFile = null; dlName = null
    }

    /** Son indirilen kaydı sistem paylaş menüsüyle (tüm uygulamalar / tek tek seç) gönderir. */
    fun shareLast(ctx: Context): Boolean {
        val uri = lastSavedUri ?: return false
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Kaydı gönder").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(chooser)
        return true
    }

    fun requestFiles() { fileDc?.takeIf { it.state() == DataChannel.State.OPEN }
        ?.send(DataChannel.Buffer(ByteBuffer.wrap(JSONObject().put("op", "list").toString().toByteArray()), false)) }
    fun requestFile(name: String) { fileDc?.takeIf { it.state() == DataChannel.State.OPEN }
        ?.send(DataChannel.Buffer(ByteBuffer.wrap(JSONObject().put("op", "get").put("name", name).toString().toByteArray()), false)) }
    fun reboot() = signaling?.send(Sig.cmd("reboot"))
    fun stayOn(on: Boolean) = signaling?.send(Sig.cmd(if (on) "stayon_on" else "stayon_off"))
    fun locate() = signaling?.send(Sig.cmd("locate"))
    fun dim() = signaling?.send(Sig.cmd("dim"))
    fun bright() = signaling?.send(Sig.cmd("bright"))
    fun autoLock() = signaling?.send(Sig.cmd("autolock"))
    fun sendMessage(text: String) = signaling?.send(Sig.cmd("msg").put("text", text))

    /** Bas-konuş: admin mikrofonunu aç/kapat (karşı telefon duyar). */
    fun talk(on: Boolean) { localAudioTrack?.setEnabled(on) }
    fun canTalk() = localAudioTrack != null

    fun stop() {
        try { signaling?.send(Sig.cmd("bye")) } catch (_: Exception) {}
        try { remoteVideo?.removeSink(renderer) } catch (_: Exception) {}
        try { dlOut?.close() } catch (_: Exception) {}
        try { fileDc?.dispose() } catch (_: Exception) {}
        fileDc = null
        try { peer?.dispose() } catch (_: Exception) {}
        peer = null
        try { localAudioTrack?.dispose() } catch (_: Exception) {}
        try { localAudioSource?.dispose() } catch (_: Exception) {}
        localAudioTrack = null; localAudioSource = null
        try { renderer.release() } catch (_: Exception) {}
        signaling?.close(); signaling = null
    }
}
