package me.twoto3.cabincast

import android.content.Context
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer

class RtcCaster(
    context: Context,
    private val sendSignal: (JSONObject) -> Unit,
) {
    private val factory: PeerConnectionFactory
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions(),
        )
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    fun startOffer() {
        closePeer()
        val config = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()),
        )
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                sendSignal(
                    JSONObject()
                        .put("t", "ice")
                        .put(
                            "candidate",
                            JSONObject()
                                .put("sdpMid", candidate.sdpMid)
                                .put("sdpMLineIndex", candidate.sdpMLineIndex)
                                .put("candidate", candidate.sdp),
                        ),
                )
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: org.webrtc.MediaStream?) {}
            override fun onRemoveStream(stream: org.webrtc.MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: org.webrtc.RtpReceiver?, streams: Array<out org.webrtc.MediaStream>?) {}
        })
        val init = DataChannel.Init().apply { ordered = true }
        channel = pc?.createDataChannel("cast", init)
        pc?.createOffer(object : SimpleSdp() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                pc?.setLocalDescription(SimpleSdp(), desc)
                sendSignal(
                    JSONObject()
                        .put("t", "offer")
                        .put("sdp", JSONObject().put("type", desc.type.canonicalForm()).put("sdp", desc.description)),
                )
            }
        }, MediaConstraints())
    }

    fun onAnswer(sdp: JSONObject) {
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp.getString("sdp"))
        pc?.setRemoteDescription(SimpleSdp(), desc)
    }

    fun onIce(candidate: JSONObject) {
        pc?.addIceCandidate(
            IceCandidate(
                candidate.optString("sdpMid"),
                candidate.optInt("sdpMLineIndex"),
                candidate.getString("candidate"),
            ),
        )
    }

    fun send(frame: ByteArray) {
        val dc = channel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        if (dc.bufferedAmount() > 1_500_000) return
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))
    }

    fun closePeer() {
        try { channel?.close() } catch (_: Exception) {}
        try { pc?.close() } catch (_: Exception) {}
        channel = null
        pc = null
    }

    fun release() {
        closePeer()
        factory.dispose()
    }

    private open class SimpleSdp : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
