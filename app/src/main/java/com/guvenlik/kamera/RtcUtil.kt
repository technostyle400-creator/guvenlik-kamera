package com.guvenlik.kamera

import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

/** SdpObserver'ın tüm metotlarını yazmamak için basit adaptör. */
open class SimpleSdpObserver(
    private val onOk: (SessionDescription?) -> Unit = {},
    private val onErr: (String?) -> Unit = {}
) : SdpObserver {
    override fun onCreateSuccess(desc: SessionDescription?) = onOk(desc)
    override fun onSetSuccess() = onOk(null)
    override fun onCreateFailure(error: String?) = onErr(error)
    override fun onSetFailure(error: String?) = onErr(error)
}

object Sig {
    fun offer(sdp: String) = JSONObject().put("type", "offer").put("sdp", sdp)
    fun answer(sdp: String) = JSONObject().put("type", "answer").put("sdp", sdp)

    fun ice(c: IceCandidate): JSONObject = JSONObject()
        .put("type", "ice")
        .put("mid", c.sdpMid)
        .put("index", c.sdpMLineIndex)
        .put("candidate", c.sdp)

    fun toIce(j: JSONObject) = IceCandidate(
        j.getString("mid"),
        j.getInt("index"),
        j.getString("candidate")
    )

    fun cmd(action: String) = JSONObject().put("type", "cmd").put("action", action)
    fun join() = JSONObject().put("type", "join")
}
