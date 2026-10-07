package com.motovoice.audio

import android.content.Context
import com.motovoice.signaling.LocalSignalingClient
import com.motovoice.signaling.RelayKind
import com.motovoice.signaling.SignalMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

class MeshAudioEngine(
    context: Context,
    private val localParticipantId: String,
    private val signaling: LocalSignalingClient,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val routeManager = AudioRouteManager(appContext)
    private val peers = mutableMapOf<String, PeerState>()
    private val audioDeviceModule: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private val audioSource: AudioSource
    private val localTrack: AudioTrack
    private var signalJob: Job? = null

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .createPeerConnectionFactory()
        audioSource = factory.createAudioSource(audioConstraints())
        localTrack = factory.createAudioTrack("motovoice-audio", audioSource).apply { setEnabled(true) }
    }

    fun start(): String {
        val device = routeManager.startCommunicationMode()
        signalJob = scope.launch {
            signaling.events.collect { message ->
                when (message) {
                    is SignalMessage.Welcome -> {
                        peers.keys.toList().forEach(::removePeer)
                        message.participants
                            .filterNot { it.id == localParticipantId }
                            .forEach { createOffer(it.id) }
                    }
                    is SignalMessage.ParticipantJoined ->
                        if (message.participant.id != localParticipantId) ensurePeer(message.participant.id)
                    is SignalMessage.ParticipantLeft -> removePeer(message.participantId)
                    is SignalMessage.Relay -> handleRelay(message)
                    else -> Unit
                }
            }
        }
        return device
    }

    fun setMuted(muted: Boolean) {
        localTrack.setEnabled(!muted)
        signaling.setMuted(muted)
    }

    private fun createOffer(remoteId: String) {
        val state = ensurePeer(remoteId)
        state.connection.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(description: SessionDescription) {
                state.connection.setLocalDescription(SimpleSdpObserver(), description)
                signaling.relay(
                    SignalMessage.Relay(
                        to = remoteId,
                        kind = RelayKind.OFFER,
                        payload = description.description,
                    ),
                )
            }
        }, MediaConstraints())
    }

    private fun handleRelay(message: SignalMessage.Relay) {
        if (message.to != localParticipantId || message.from.isBlank()) return
        val state = ensurePeer(message.from)
        when (message.kind) {
            RelayKind.OFFER -> {
                val offer = SessionDescription(SessionDescription.Type.OFFER, message.payload)
                state.connection.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        state.remoteDescriptionSet = true
                        flushCandidates(state)
                        state.connection.createAnswer(object : SimpleSdpObserver() {
                            override fun onCreateSuccess(description: SessionDescription) {
                                state.connection.setLocalDescription(SimpleSdpObserver(), description)
                                signaling.relay(
                                    SignalMessage.Relay(
                                        to = message.from,
                                        kind = RelayKind.ANSWER,
                                        payload = description.description,
                                    ),
                                )
                            }
                        }, MediaConstraints())
                    }
                }, offer)
            }
            RelayKind.ANSWER -> {
                val answer = SessionDescription(SessionDescription.Type.ANSWER, message.payload)
                state.connection.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        state.remoteDescriptionSet = true
                        flushCandidates(state)
                    }
                }, answer)
            }
            RelayKind.ICE -> {
                val candidate = IceCandidate(
                    message.sdpMid.orEmpty(),
                    message.sdpMLineIndex ?: 0,
                    message.payload,
                )
                if (state.remoteDescriptionSet) state.connection.addIceCandidate(candidate)
                else state.pendingCandidates += candidate
            }
        }
    }

    private fun ensurePeer(remoteId: String): PeerState {
        peers[remoteId]?.let { return it }
        lateinit var state: PeerState
        val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                signaling.relay(
                    SignalMessage.Relay(
                        to = remoteId,
                        kind = RelayKind.ICE,
                        payload = candidate.sdp,
                        sdpMid = candidate.sdpMid,
                        sdpMLineIndex = candidate.sdpMLineIndex,
                    ),
                )
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
        }
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connection = checkNotNull(factory.createPeerConnection(config, observer))
        connection.addTrack(localTrack, listOf("motovoice"))
        state = PeerState(connection)
        peers[remoteId] = state
        return state
    }

    private fun flushCandidates(state: PeerState) {
        state.pendingCandidates.forEach(state.connection::addIceCandidate)
        state.pendingCandidates.clear()
    }

    private fun removePeer(remoteId: String) {
        peers.remove(remoteId)?.connection?.apply {
            close()
            dispose()
        }
    }

    fun close() {
        signalJob?.cancel()
        peers.keys.toList().forEach(::removePeer)
        localTrack.dispose()
        audioSource.dispose()
        factory.dispose()
        audioDeviceModule.release()
        routeManager.stop()
    }

    private fun audioConstraints() = MediaConstraints().apply {
        mandatory += MediaConstraints.KeyValuePair("googEchoCancellation", "true")
        mandatory += MediaConstraints.KeyValuePair("googNoiseSuppression", "true")
        mandatory += MediaConstraints.KeyValuePair("googAutoGainControl", "true")
        mandatory += MediaConstraints.KeyValuePair("googHighpassFilter", "true")
    }

    private data class PeerState(
        val connection: PeerConnection,
        var remoteDescriptionSet: Boolean = false,
        val pendingCandidates: MutableList<IceCandidate> = mutableListOf(),
    )

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String) = Unit
        override fun onSetFailure(error: String) = Unit
    }
}
