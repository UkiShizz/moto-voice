package com.motovoice.mesh

import android.content.Context
import android.os.SystemClock
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.motovoice.model.DiscoveredRoom
import com.motovoice.model.Participant
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class MeshLinkQuality { GOOD, FAIR, POOR }

data class MeshDiagnostics(
    val quality: MeshLinkQuality = MeshLinkQuality.GOOD,
    val nearbyPeers: Int = 0,
    val bleLongRangePeers: Int = 0,
    val averageSendMs: Long = 0,
    val queuedPayloads: Int = 0,
    val recentSendFailures: Int = 0,
    val bleSignalDbm: Int? = null,
    val rangeStatus: String = "Nearby/Wi‑Fi Direct",
)

class NearbyMeshTransport(
    context: Context,
    private val room: DiscoveredRoom,
    private val localParticipant: Participant,
    password: String,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val client = Nearby.getConnectionsClient(appContext)
    private val crypto = MeshCrypto(room.roomId, password)
    private val sequence = AtomicLong()
    private val inFlightPayloads = AtomicInteger()
    private val recentSendFailures = AtomicInteger()
    private val averageSendMs = AtomicLong()
    private val connectedEndpoints = ConcurrentHashMap<String, EndpointAdvertisement>()
    private val activeNearbyEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val members = ConcurrentHashMap<String, Member>()
    private val seen = Collections.synchronizedMap(object : LinkedHashMap<String, Boolean>(1024, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 4096
    })
    private val _participants = MutableStateFlow(listOf(localParticipant))
    val participants: StateFlow<List<Participant>> = _participants.asStateFlow()
    private val _leaderId = MutableStateFlow(if (localParticipant.isHost) localParticipant.id else "")
    val leaderId: StateFlow<String> = _leaderId.asStateFlow()
    private val _audioPackets = MutableSharedFlow<MeshPacket>(extraBufferCapacity = 128)
    val audioPackets: SharedFlow<MeshPacket> = _audioPackets.asSharedFlow()
    private val _errors = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 8)
    val errors: SharedFlow<String> = _errors.asSharedFlow()
    private val _linkQuality = MutableStateFlow(MeshLinkQuality.GOOD)
    val linkQuality: StateFlow<MeshLinkQuality> = _linkQuality.asStateFlow()
    private val _rangeStatus = MutableStateFlow("Nearby/Wi‑Fi Direct")
    val rangeStatus: StateFlow<String> = _rangeStatus.asStateFlow()
    private val _diagnostics = MutableStateFlow(MeshDiagnostics())
    val diagnostics: StateFlow<MeshDiagnostics> = _diagnostics.asStateFlow()
    private var bleCodedLink: BleCodedMeshLink? = null
    private var blePeerCount = 0
    private var bleSignalDbm: Int? = null
    private var term = 0L
    private var heartbeatJob: Job? = null
    private var advertisedHost = room.hostName
    private var advertising = false
    private var startedAt = 0L
    private val connectionOptions = ConnectionOptions.Builder()
        .setLowPower(false)
        .setDisruptiveUpgrade(true)
        .build()

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            receivePacket(bytes, endpointId)
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) = Unit
    }

    private val connectionCallback: ConnectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val advertisement = EndpointAdvertisement.decode(info.endpointName)
            if (advertisement?.roomId == room.roomId) {
                connectedEndpoints[endpointId] = advertisement
                client.acceptConnection(endpointId, payloadCallback)
            } else {
                client.rejectConnection(endpointId)
            }
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            if (resolution.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                activeNearbyEndpoints += endpointId
                publishDiagnostics()
                sendHello()
            } else {
                connectedEndpoints.remove(endpointId)
                activeNearbyEndpoints -= endpointId
                publishDiagnostics()
            }
        }

        override fun onDisconnected(endpointId: String) {
            val advertisement = connectedEndpoints.remove(endpointId) ?: return
            activeNearbyEndpoints -= endpointId
            publishDiagnostics()
            scope.launch {
                delay(1_500)
                client.requestConnection(endpointName(), endpointId, connectionCallback, connectionOptions)
                    .addOnFailureListener { connectedEndpoints.remove(endpointId) }
                connectedEndpoints[endpointId] = advertisement
            }
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            val advertisement = EndpointAdvertisement.decode(info.endpointName) ?: return
            if (advertisement.roomId != room.roomId || advertisement.participantId == localParticipant.id) return
            if (localParticipant.id < advertisement.participantId ||
                endpointId == room.gatewayEndpointId
            ) {
                connectedEndpoints[endpointId] = advertisement
                client.requestConnection(endpointName(), endpointId, connectionCallback, connectionOptions)
                    .addOnFailureListener { connectedEndpoints.remove(endpointId) }
            }
        }

        override fun onEndpointLost(endpointId: String) {
            if (!connectedEndpoints.containsKey(endpointId)) connectedEndpoints.remove(endpointId)
        }
    }

    fun start() {
        startedAt = System.currentTimeMillis()
        members[localParticipant.id] = Member(localParticipant, startedAt, 0)
        bleCodedLink = BleCodedMeshLink(
            context = appContext,
            roomId = room.roomId,
            participantId = localParticipant.id,
            onPacket = { receivePacket(it, null) },
            onStatus = {
                _rangeStatus.value = it
                publishDiagnostics()
            },
            onPeerCount = {
                blePeerCount = it
                publishDiagnostics()
            },
            onSignalStrength = {
                bleSignalDbm = it
                publishDiagnostics()
            },
        ).also(BleCodedMeshLink::start)
        if (localParticipant.isHost) startAdvertising()
        client.startDiscovery(
            NearbyRoomDiscovery.SERVICE_ID,
            discoveryCallback,
            DiscoveryOptions.Builder()
                .setStrategy(Strategy.P2P_CLUSTER)
                .setLowPower(false)
                .build(),
        ).addOnFailureListener { _errors.tryEmit("Не удалось запустить поиск mesh-соседей") }
        heartbeatJob = scope.launch {
            while (isActive) {
                sendHello()
                maintainMembership()
                delay(3_000)
            }
        }
        scope.launch {
            delay(9_000)
            if (!localParticipant.isHost && members.size == 1) {
                _errors.emit("Не удалось войти: проверь пароль и расстояние до mesh-сети")
            }
        }
    }

    private fun startAdvertising() {
        val name = endpointName()
        client.stopAdvertising()
        client.startAdvertising(
            name,
            NearbyRoomDiscovery.SERVICE_ID,
            connectionCallback,
            AdvertisingOptions.Builder()
                .setStrategy(Strategy.P2P_CLUSTER)
                .setLowPower(false)
                .setDisruptiveUpgrade(true)
                .build(),
        ).addOnFailureListener {
            advertising = false
            _errors.tryEmit("Не удалось рекламировать mesh-узел")
        }
        advertising = true
    }

    private fun endpointName(): String {
        val leaderName = members[_leaderId.value]?.participant?.name ?: advertisedHost
        val hops = members[_leaderId.value]?.hops?.plus(1) ?: room.hops.plus(1)
        advertisedHost = leaderName
        return EndpointAdvertisement(
            roomId = room.roomId,
            locked = room.locked,
            hops = if (localParticipant.isHost) 0 else hops,
            participantId = localParticipant.id,
            roomName = room.name,
            hostName = leaderName,
        ).encode()
    }

    fun sendAudio(opus: ByteArray) = send(MeshPacketKind.AUDIO, opus)

    fun setMuted(muted: Boolean) {
        members[localParticipant.id] = members.getValue(localParticipant.id).copy(
            participant = members.getValue(localParticipant.id).participant.copy(muted = muted),
        )
        sendControl(MeshPacketKind.MUTE, MeshControl.Muted(localParticipant.id, muted))
        publishParticipants()
    }

    fun decryptAudio(packet: MeshPacket): ByteArray? =
        runCatching { crypto.open(packet.encryptedPayload, packet.aad()) }.getOrNull()

    private fun sendHello() {
        val me = members[localParticipant.id]?.participant ?: localParticipant
        sendControl(MeshPacketKind.HELLO, MeshControl.Hello(me, _leaderId.value, term))
    }

    private fun sendControl(kind: MeshPacketKind, control: MeshControl) =
        send(kind, MeshControlCodec.encode(control))

    private fun send(kind: MeshPacketKind, plain: ByteArray) {
        val seq = sequence.incrementAndGet()
        val base = MeshPacket(
            roomId = room.roomId,
            originId = localParticipant.id,
            kind = kind,
            sequence = seq,
            encryptedPayload = ByteArray(0),
        )
        val packet = base.copy(encryptedPayload = crypto.seal(plain, base.aad()))
        seen[packet.messageId] = true
        broadcast(packet)
    }

    private fun receivePacket(bytes: ByteArray, sourceEndpointId: String?) {
        val packet = runCatching { MeshPacketCodec.decode(bytes) }.getOrNull() ?: return
        if (packet.roomId != room.roomId || seen.put(packet.messageId, true) != null) return
        val plain = runCatching { crypto.open(packet.encryptedPayload, packet.aad()) }.getOrNull() ?: return
        handlePacket(packet, plain)
        if (packet.ttl > 1) {
            broadcast(MeshPacketCodec.forwarded(packet), sourceEndpointId)
        }
    }

    private fun broadcast(packet: MeshPacket, except: String? = null) {
        val targets = activeNearbyEndpoints.filterNot { it == except }
        val encoded = MeshPacketCodec.encode(packet)
        if (targets.isNotEmpty()) {
            val startedAt = SystemClock.elapsedRealtime()
            inFlightPayloads.incrementAndGet()
            updateLinkQuality()
            client.sendPayload(targets, Payload.fromBytes(encoded))
                .addOnCompleteListener { task ->
                    inFlightPayloads.decrementAndGet()
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    averageSendMs.updateAndGet { old -> if (old == 0L) elapsed else (old * 4 + elapsed) / 5 }
                    if (task.isSuccessful) {
                        recentSendFailures.updateAndGet { (it - 1).coerceAtLeast(0) }
                    } else {
                        recentSendFailures.incrementAndGet()
                    }
                    updateLinkQuality()
                }
        }
        bleCodedLink?.send(encoded)
    }

    private fun updateLinkQuality() {
        _linkQuality.value = when {
            recentSendFailures.get() >= 2 ||
                inFlightPayloads.get() >= 7 ||
                averageSendMs.get() >= 250 -> MeshLinkQuality.POOR
            recentSendFailures.get() > 0 ||
                inFlightPayloads.get() >= 4 ||
                averageSendMs.get() >= 100 -> MeshLinkQuality.FAIR
            else -> MeshLinkQuality.GOOD
        }
        publishDiagnostics()
    }

    private fun publishDiagnostics() {
        _diagnostics.value = MeshDiagnostics(
            quality = _linkQuality.value,
            nearbyPeers = activeNearbyEndpoints.size,
            bleLongRangePeers = blePeerCount,
            averageSendMs = averageSendMs.get(),
            queuedPayloads = inFlightPayloads.get(),
            recentSendFailures = recentSendFailures.get(),
            bleSignalDbm = bleSignalDbm,
            rangeStatus = _rangeStatus.value,
        )
    }

    private fun handlePacket(packet: MeshPacket, plain: ByteArray) {
        when (packet.kind) {
            MeshPacketKind.AUDIO -> _audioPackets.tryEmit(packet)
            MeshPacketKind.HELLO -> {
                val hello = runCatching { MeshControlCodec.decode(plain) as MeshControl.Hello }.getOrNull() ?: return
                members[hello.participant.id] = Member(
                    hello.participant,
                    System.currentTimeMillis(),
                    packet.hops,
                )
                if (!advertising) startAdvertising()
                if (hello.term > term) {
                    term = hello.term
                    _leaderId.value = hello.leaderId
                } else if (hello.term == term && _leaderId.value.isBlank() && hello.leaderId.isNotBlank()) {
                    _leaderId.value = hello.leaderId
                } else if (hello.term == term &&
                    hello.leaderId.isNotBlank() &&
                    _leaderId.value.isNotBlank()
                ) {
                    _leaderId.value = minOf(_leaderId.value, hello.leaderId)
                }
                publishParticipants()
            }
            MeshPacketKind.MUTE -> {
                val muted = runCatching { MeshControlCodec.decode(plain) as MeshControl.Muted }.getOrNull() ?: return
                members.computeIfPresent(muted.participantId) { _, member ->
                    member.copy(participant = member.participant.copy(muted = muted.muted))
                }
                publishParticipants()
            }
            MeshPacketKind.LEAVE -> members.remove(packet.originId)
            MeshPacketKind.PING -> Unit
        }
    }

    private fun maintainMembership() {
        val now = System.currentTimeMillis()
        members.entries.removeIf { (id, value) ->
            id != localParticipant.id && now - value.lastSeenMs > MEMBER_TIMEOUT_MS
        }
        val aliveIds = members.keys.sorted()
        val currentLeader = _leaderId.value
        val elected = HostElection.elect(aliveIds, currentLeader)
        if (now - startedAt > MEMBER_TIMEOUT_MS &&
            elected != null &&
            elected != currentLeader
        ) {
            term++
            _leaderId.value = elected
            val electedName = members[_leaderId.value]?.participant?.name.orEmpty()
            if (electedName.isNotBlank() && electedName != advertisedHost) startAdvertising()
        }
        publishParticipants()
    }

    private fun publishParticipants() {
        val leader = _leaderId.value
        _participants.value = members.values
            .map { it.participant.copy(isHost = it.participant.id == leader) }
            .sortedWith(compareByDescending<Participant> { it.isHost }.thenBy { it.name })
    }

    fun close() {
        send(MeshPacketKind.LEAVE, ByteArray(0))
        heartbeatJob?.cancel()
        client.stopAllEndpoints()
        client.stopDiscovery()
        client.stopAdvertising()
        bleCodedLink?.close()
        bleCodedLink = null
        connectedEndpoints.clear()
        activeNearbyEndpoints.clear()
        publishDiagnostics()
    }

    private data class Member(
        val participant: Participant,
        val lastSeenMs: Long,
        val hops: Int,
    )

    companion object {
        private const val MEMBER_TIMEOUT_MS = 12_000L
    }
}
