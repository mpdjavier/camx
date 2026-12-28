package com.camx.app.stream

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer

/**
 * Motor WebRTC del lado Android.
 *
 * Mantiene una única fuente de video (alimentada por CameraPipeline) y crea una
 * PeerConnection nueva por cada visor que se conecta. El canal de datos "control"
 * se usa para que la PC pueda iniciar/pausar/reanudar/detener la grabación local.
 */
class WebRtcEngine(context: Context) {
    interface Listener {
        fun onLocalDescription(description: SessionDescription)
        fun onLocalIceCandidate(candidate: IceCandidate)
        fun onConnectionState(state: PeerConnection.PeerConnectionState)
        fun onDataChannelState(state: DataChannel.State)
        fun onControlMessage(text: String)
        fun onEngineError(message: String)

        fun onIceConnectionState(state: PeerConnection.IceConnectionState) = Unit
        fun onIceGatheringState(state: PeerConnection.IceGatheringState) = Unit
        fun onIceCandidateError(address: String, port: Int, url: String, errorCode: Int, errorText: String) = Unit
        fun onSelectedCandidatePair(localSdp: String?, remoteSdp: String?, reason: String) = Unit
    }

    var listener: Listener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val eglBase: EglBase = EglBase.create()
    private val factory: PeerConnectionFactory
    private val videoSource: VideoSource
    private val videoTrack: VideoTrack

    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var remoteDescriptionSet = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    private var iceServers: List<PeerConnection.IceServer> = emptyList()

    @Volatile
    private var streamingEnabled = false

    @Volatile
    private var disposed = false

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        videoSource = factory.createVideoSource(false)
        videoTrack = factory.createVideoTrack("camx-video0", videoSource)
        videoTrack.setEnabled(true)
        videoSource.capturerObserver.onCapturerStarted(true)
    }

    /** Puede invocarse desde el hilo del analyzer de CameraX. */
    fun pushFrame(frame: VideoFrame) {
        if (!streamingEnabled || disposed) return
        try {
            videoSource.capturerObserver.onFrameCaptured(frame)
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo entregar el frame a WebRTC", t)
        }
    }

    fun setIceServers(servers: List<PeerConnection.IceServer>) {
        runOnMain {
            if (disposed) return@runOnMain
            iceServers = servers.toList()
        }
    }

    /**
     * Cierra cualquier sesión anterior y crea una oferta nueva (video send-only
     * + data channel "control") para el visor que acaba de entrar.
     */
    fun createOfferSession() {
        runOnMain {
            if (disposed) return@runOnMain
            closeSessionInternal()

            val config = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                enableCpuOveruseDetection = true
                enableImplicitRollback = true
            }
            val pcHolder = arrayOfNulls<PeerConnection>(1)
            val pc = factory.createPeerConnection(config, createPeerObserver(pcHolder))
            if (pc == null) {
                postError("No se pudo crear la conexión WebRTC.")
                return@runOnMain
            }
            pcHolder[0] = pc
            peerConnection = pc
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()

            val transceiverInit = RtpTransceiver.RtpTransceiverInit(
                RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                listOf("camx-stream"),
            )
            pc.addTransceiver(videoTrack, transceiverInit)

            val channelInit = DataChannel.Init().apply { ordered = true }
            val channel = pc.createDataChannel("control", channelInit)
            if (channel == null) {
                postError("No se pudo crear el canal de control.")
            } else {
                dataChannel = channel
                channel.registerObserver(createDataChannelObserver(channel))
            }

            streamingEnabled = true

            pc.createOffer(
                object : SdpAdapter() {
                    override fun onCreateSuccess(description: SessionDescription?) {
                        if (description == null || peerConnection !== pc) return
                        pc.setLocalDescription(
                            object : SdpAdapter() {
                                override fun onSetSuccess() {
                                    runOnMain {
                                        if (peerConnection === pc) {
                                            listener?.onLocalDescription(description)
                                        }
                                    }
                                }

                                override fun onSetFailure(error: String?) {
                                    postError("No se pudo aplicar la oferta local: $error")
                                }
                            },
                            description,
                        )
                    }

                    override fun onCreateFailure(error: String?) {
                        postError("No se pudo crear la oferta WebRTC: $error")
                    }
                },
                MediaConstraints(),
            )
        }
    }

    fun handleRemoteAnswer(sdp: String) {
        runOnMain {
            val pc = peerConnection ?: return@runOnMain
            // Nunca recortar el SDP: WebRTC exige '\n' al final de la última línea.
            val normalized = normalizeRemoteSdpForWebRtc(sdp)
            if (normalized == null) {
                postError("No se pudo aplicar la respuesta SDP del visor: SDP inválido o vacío (${sdp.length} bytes)")
                return@runOnMain
            }
            val description = SessionDescription(SessionDescription.Type.ANSWER, normalized)
            pc.setRemoteDescription(
                object : SdpAdapter() {
                    override fun onSetSuccess() {
                        runOnMain {
                            if (peerConnection !== pc) return@runOnMain
                            remoteDescriptionSet = true
                            val queued = pendingRemoteCandidates.toList()
                            pendingRemoteCandidates.clear()
                            for (candidate in queued) {
                                if (!pc.addIceCandidate(candidate)) {
                                    Log.w(TAG, "No se pudo agregar un candidato ICE pendiente")
                                }
                            }
                        }
                    }

                    override fun onSetFailure(error: String?) {
                        postError("No se pudo aplicar la respuesta SDP del visor: $error")
                    }
                },
                description,
            )
        }
    }

    fun addRemoteIceCandidate(candidate: IceCandidate) {
        runOnMain {
            val pc = peerConnection ?: return@runOnMain
            if (remoteDescriptionSet) {
                if (!pc.addIceCandidate(candidate)) {
                    Log.w(TAG, "No se pudo agregar candidato ICE remoto")
                }
            } else {
                pendingRemoteCandidates.add(candidate)
            }
        }
    }

    fun sendControlMessage(text: String): Boolean {
        val channel = dataChannel ?: return false
        return try {
            if (channel.state() != DataChannel.State.OPEN) return false
            channel.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)),
                    false,
                ),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo enviar mensaje por el data channel", t)
            false
        }
    }

    fun closeSession() {
        runOnMain { closeSessionInternal() }
    }

    fun dispose() {
        runOnMain {
            if (disposed) return@runOnMain
            disposed = true
            closeSessionInternal()
            try {
                videoSource.capturerObserver.onCapturerStopped()
            } catch (_: Throwable) {
            }
            try {
                videoTrack.dispose()
            } catch (_: Throwable) {
            }
            try {
                videoSource.dispose()
            } catch (_: Throwable) {
            }
            try {
                factory.dispose()
            } catch (_: Throwable) {
            }
            try {
                eglBase.release()
            } catch (_: Throwable) {
            }
            listener = null
        }
    }

    private fun closeSessionInternal() {
        streamingEnabled = false

        val channel = dataChannel
        dataChannel = null
        if (channel != null) {
            try {
                channel.unregisterObserver()
            } catch (_: Throwable) {
            }
            try {
                channel.close()
            } catch (_: Throwable) {
            }
            try {
                channel.dispose()
            } catch (_: Throwable) {
            }
        }

        val pc = peerConnection
        peerConnection = null
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        if (pc != null) {
            try {
                pc.close()
            } catch (_: Throwable) {
            }
            try {
                pc.dispose()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createPeerObserver(pcHolder: Array<PeerConnection?>): PeerConnection.Observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == null) return
                runOnMain {
                    val owner = pcHolder[0] ?: return@runOnMain
                    if (!disposed && peerConnection === owner) {
                        listener?.onIceConnectionState(state)
                    }
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == null) return
                runOnMain {
                    val owner = pcHolder[0] ?: return@runOnMain
                    if (!disposed && peerConnection === owner) {
                        listener?.onIceGatheringState(state)
                    }
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
            override fun onAddStream(stream: MediaStream?) = Unit
            override fun onRemoveStream(stream: MediaStream?) = Unit
            override fun onDataChannel(channel: DataChannel?) = Unit
            override fun onRenegotiationNeeded() = Unit

            override fun onIceCandidateError(event: IceCandidateErrorEvent?) {
                if (event == null) return
                runOnMain {
                    val owner = pcHolder[0] ?: return@runOnMain
                    if (!disposed && peerConnection === owner) {
                        listener?.onIceCandidateError(
                            event.address.orEmpty(),
                            event.port,
                            event.url.orEmpty(),
                            event.errorCode,
                            event.errorText.orEmpty(),
                        )
                    }
                }
            }

            override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {
                if (event == null) return
                runOnMain {
                    val owner = pcHolder[0] ?: return@runOnMain
                    if (!disposed && peerConnection === owner) {
                        listener?.onSelectedCandidatePair(
                            event.local?.sdp,
                            event.remote?.sdp,
                            event.reason.orEmpty(),
                        )
                    }
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                runOnMain {
                    val owner = pcHolder[0] ?: return@runOnMain
                    if (!disposed && peerConnection === owner) {
                        listener?.onLocalIceCandidate(candidate)
                    }
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (newState == null) return
                runOnMain {
                    val owner = pcHolder[0] ?: return@runOnMain
                    if (!disposed && peerConnection === owner) {
                        listener?.onConnectionState(newState)
                    }
                }
            }
        }

    private fun createDataChannelObserver(channel: DataChannel): DataChannel.Observer =
        object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                val state = channel.state()
                runOnMain {
                    if (!disposed && dataChannel === channel) {
                        listener?.onDataChannelState(state)
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val data = buffer.data
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                val text = String(bytes, Charsets.UTF_8)
                runOnMain {
                    if (!disposed && dataChannel === channel) {
                        listener?.onControlMessage(text)
                    }
                }
            }
        }

    private fun postError(message: String) {
        Log.e(TAG, message)
        runOnMain {
            if (!disposed) listener?.onEngineError(message)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private companion object {
        const val TAG = "CamXWebRtc"
    }
}
