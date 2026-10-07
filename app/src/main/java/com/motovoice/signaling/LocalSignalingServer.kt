package com.motovoice.signaling

import com.motovoice.model.MAX_PARTICIPANTS
import com.motovoice.model.Participant
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer

class LocalSignalingServer(
    private val roomId: String,
    private val hostParticipantId: String,
    password: String?,
) : WebSocketServer(InetSocketAddress("0.0.0.0", findFreePort())) {
    private val hostSecret = password?.takeIf(String::isNotBlank)?.let(PasswordAuth::createHostSecret)
    private val nonces = ConcurrentHashMap<WebSocket, String>()
    private val participantsBySocket = ConcurrentHashMap<WebSocket, Participant>()
    private val socketsByParticipant = ConcurrentHashMap<String, WebSocket>()
    private val started = CountDownLatch(1)

    fun startAndAwait(timeoutSeconds: Long = 5): Int {
        start()
        check(started.await(timeoutSeconds, TimeUnit.SECONDS)) { "Signaling server did not start" }
        return port
    }

    override fun onOpen(connection: WebSocket, handshake: ClientHandshake) {
        val nonce = PasswordAuth.nonce()
        nonces[connection] = nonce
        connection.send(
            SignalCodec.encode(
                SignalMessage.Challenge(
                    roomId = roomId,
                    salt = hostSecret?.saltBase64().orEmpty(),
                    nonce = nonce,
                    passwordRequired = hostSecret != null,
                ),
            ),
        )
    }

    override fun onMessage(connection: WebSocket, text: String) {
        runCatching { SignalCodec.decode(text) }
            .onSuccess { message ->
                val sender = participantsBySocket[connection]
                if (sender == null) authenticate(connection, message) else route(connection, sender, message)
            }
            .onFailure {
                connection.send(error("bad_message", "Некорректное сообщение"))
            }
    }

    private fun authenticate(connection: WebSocket, message: SignalMessage) {
        if (message !is SignalMessage.Join) {
            connection.send(error("auth_required", "Сначала нужно войти в комнату"))
            return
        }
        val cleanName = message.name.trim().take(30)
        val nonce = nonces.remove(connection) ?: return
        val proofValid = hostSecret == null || PasswordAuth.verifyProof(
            hostSecret = hostSecret,
            nonce = nonce,
            participantId = message.participantId,
            name = cleanName,
            candidate = message.proof,
        )
        when {
            !proofValid -> reject(connection, "wrong_password", "Неверный пароль")
            cleanName.isBlank() -> reject(connection, "bad_name", "Введите имя")
            participantsBySocket.size >= MAX_PARTICIPANTS ->
                reject(connection, "room_full", "В комнате уже $MAX_PARTICIPANTS человек")
            socketsByParticipant.containsKey(message.participantId) ->
                reject(connection, "duplicate_id", "Участник уже подключён")
            else -> {
                val participant = Participant(
                    id = message.participantId,
                    name = cleanName,
                    isHost = message.participantId == hostParticipantId,
                )
                val current = participantsBySocket.values.toList()
                participantsBySocket[connection] = participant
                socketsByParticipant[participant.id] = connection
                connection.send(
                    SignalCodec.encode(
                        SignalMessage.Welcome(participant.id, current + participant),
                    ),
                )
                broadcast(SignalMessage.ParticipantJoined(participant), except = connection)
            }
        }
    }

    private fun route(connection: WebSocket, sender: Participant, message: SignalMessage) {
        when (message) {
            is SignalMessage.Relay -> socketsByParticipant[message.to]?.send(
                SignalCodec.encode(message.copy(from = sender.id)),
            )
            is SignalMessage.SetMuted -> {
                participantsBySocket[connection] = sender.copy(muted = message.muted)
                broadcast(SignalMessage.ParticipantMuted(sender.id, message.muted))
            }
            else -> connection.send(error("not_allowed", "Сообщение недоступно после входа"))
        }
    }

    override fun onClose(connection: WebSocket, code: Int, reason: String, remote: Boolean) {
        nonces.remove(connection)
        participantsBySocket.remove(connection)?.let { participant ->
            socketsByParticipant.remove(participant.id)
            broadcast(SignalMessage.ParticipantLeft(participant.id))
        }
    }

    override fun onError(connection: WebSocket?, exception: Exception) = Unit

    override fun onStart() {
        connectionLostTimeout = 10
        started.countDown()
    }

    private fun broadcast(message: SignalMessage, except: WebSocket? = null) {
        val encoded = SignalCodec.encode(message)
        participantsBySocket.keys.forEach { if (it != except && it.isOpen) it.send(encoded) }
    }

    private fun reject(connection: WebSocket, code: String, message: String) {
        connection.send(error(code, message))
        connection.close(1008, message)
    }

    private fun error(code: String, message: String) =
        SignalCodec.encode(SignalMessage.Error(code, message))

    companion object {
        private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }
    }
}
