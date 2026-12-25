package com.guvenlik.kamera

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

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
    private val onLocation: (Double, Double, Float) -> Unit = { _, _, _ -> }
) {
    private val tag = "AdminViewer"
    private var signaling: Signaling? = null
    private var peer: PeerConnection? = null
    private var remoteVideo: VideoTrack? = null
    private var localAudioSource: org.webrtc.AudioSource? = null
    private var localAudioTrack: org.webrtc.AudioTrack? = null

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
                override fun onDataChannel(d: org.webrtc.DataChannel?) {}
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
        try { peer?.dispose() } catch (_: Exception) {}
        peer = null
        try { localAudioTrack?.dispose() } catch (_: Exception) {}
        try { localAudioSource?.dispose() } catch (_: Exception) {}
        localAudioTrack = null; localAudioSource = null
        try { renderer.release() } catch (_: Exception) {}
        signaling?.close(); signaling = null
    }
}
