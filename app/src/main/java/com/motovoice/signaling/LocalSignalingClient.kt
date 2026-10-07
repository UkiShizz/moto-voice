package com.motovoice.signaling

import com.motovoice.model.Participant
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake

class LocalSignalingClient(
    uri: URI,
    private val participantId: String,
    private val participantName: String,
    private val password: String,
) : WebSocketClient(uri) {
    private val _participants = MutableStateFlow<List<Participant>>(emptyList())
    val participants: StateFlow<List<Participant>> = _participants.asStateFlow()

    private val _events = MutableSharedFlow<SignalMessage>(extraBufferCapacity = 32)
    val events: SharedFlow<SignalMessage> = _events.asSharedFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val reconnecting = AtomicBoolean(false)
    @Volatile private var reconnectEnabled = true

    fun connectAndAwait(timeoutSeconds: Long = 8): Boolean =
        connectBlocking(timeoutSeconds, TimeUnit.SECONDS)

    override fun onOpen(handshake: ServerHandshake) = Unit

    override fun onMessage(text: String) {
        val message = runCatching { SignalCodec.decode(text) }.getOrNull() ?: return
        when (message) {
            is SignalMessage.Challenge -> {
                val proof = if (message.passwordRequired) {
                    PasswordAuth.createProof(
                        password = password,
                        saltBase64 = message.salt,
                        nonce = message.nonce,
                        participantId = participantId,
                        name = participantName.trim().take(30),
                    )
                } else {
                    ""
                }
                send(SignalCodec.encode(SignalMessage.Join(participantId, participantName, proof)))
            }
            is SignalMessage.Welcome -> {
                _participants.value = message.participants
                _connected.value = true
            }
            is SignalMessage.ParticipantJoined ->
                _participants.value = (_participants.value + message.participant).distinctBy { it.id }
            is SignalMessage.ParticipantLeft ->
                _participants.value = _participants.value.filterNot { it.id == message.participantId }
            is SignalMessage.ParticipantMuted ->
                _participants.value = _participants.value.map {
                    if (it.id == message.participantId) it.copy(muted = message.muted) else it
                }
            else -> Unit
        }
        _events.tryEmit(message)
    }

    fun relay(message: SignalMessage.Relay) {
        if (isOpen) send(SignalCodec.encode(message))
    }

    fun setMuted(muted: Boolean) {
        if (isOpen) send(SignalCodec.encode(SignalMessage.SetMuted(muted)))
    }

    override fun onClose(code: Int, reason: String, remote: Boolean) {
        _connected.value = false
        _participants.value = emptyList()
        if (reconnectEnabled && code != 1008) scheduleReconnect()
    }

    override fun onError(exception: Exception) {
        if (_connected.value) scheduleReconnect()
    }

    fun closePermanently() {
        reconnectEnabled = false
        close()
    }

    private fun scheduleReconnect() {
        if (!reconnecting.compareAndSet(false, true)) return
        Thread({
            try {
                repeat(5) { attempt ->
                    if (!reconnectEnabled || isOpen) return@Thread
                    Thread.sleep(1_000L * (attempt + 1))
                    if (runCatching { reconnectBlocking() }.getOrDefault(false)) {
                        return@Thread
                    }
                }
                _events.tryEmit(SignalMessage.Error("connection_lost", "Связь с комнатой потеряна"))
            } finally {
                reconnecting.set(false)
            }
        }, "MotoVoice-Reconnect").start()
    }
}
