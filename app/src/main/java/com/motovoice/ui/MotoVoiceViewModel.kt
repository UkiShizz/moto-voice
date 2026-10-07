package com.motovoice.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.motovoice.mesh.MeshPrerequisites
import com.motovoice.mesh.NearbyRoomDiscovery
import com.motovoice.mesh.RoomInvite
import com.motovoice.model.AppScreen
import com.motovoice.model.DiscoveredRoom
import com.motovoice.service.VoiceRoomService
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MotoVoiceViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("motovoice", 0)
    private val discovery = NearbyRoomDiscovery(application)
    private val participantId = preferences.getString("participant_id", null)
        ?: UUID.randomUUID().toString().also {
            preferences.edit().putString("participant_id", it).apply()
        }

    val rooms: StateFlow<List<DiscoveredRoom>> = discovery.rooms
    val session = VoiceRoomService.session
    val audioRoute = VoiceRoomService.audioRoute
    val rangeStatus = VoiceRoomService.rangeStatus
    val diagnostics = VoiceRoomService.diagnostics

    private val _screen = MutableStateFlow<AppScreen>(AppScreen.Lobby)
    val screen: StateFlow<AppScreen> = _screen.asStateFlow()

    private val _displayName = MutableStateFlow(preferences.getString("display_name", "").orEmpty())
    val displayName: StateFlow<String> = _displayName.asStateFlow()
    private val _noiseSuppression = MutableStateFlow(
        preferences.getBoolean("noise_suppression", true),
    )
    val noiseSuppression: StateFlow<Boolean> = _noiseSuppression.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _inviteCode = MutableStateFlow<String?>(null)
    val inviteCode: StateFlow<String?> = _inviteCode.asStateFlow()
    private val _meshProblem = MutableStateFlow<String?>(null)
    val meshProblem: StateFlow<String?> = _meshProblem.asStateFlow()
    private val _qrSearching = MutableStateFlow(false)
    val qrSearching: StateFlow<Boolean> = _qrSearching.asStateFlow()
    private var hostedPassword = ""
    private var pendingInvite: RoomInvite? = null
    private var qrTimeoutJob: Job? = null

    init {
        restartDiscovery()
        viewModelScope.launch {
            VoiceRoomService.errors.collect {
                _message.value = it
                _screen.value = AppScreen.Lobby
                discovery.start()
            }
        }
        viewModelScope.launch {
            discovery.error.collect { error ->
                if (error != null) _meshProblem.value = error
            }
        }
        viewModelScope.launch {
            rooms.collect { nearby ->
                val invite = pendingInvite ?: return@collect
                nearby.firstOrNull { it.roomId == invite.roomId }?.let { room ->
                    pendingInvite = null
                    _qrSearching.value = false
                    _meshProblem.value = null
                    qrTimeoutJob?.cancel()
                    join(invite.applyTo(room), invite.password)
                }
            }
        }
        viewModelScope.launch {
            session.collect { current ->
                _inviteCode.value = if (current?.participants?.any {
                        it.id == current.localParticipantId && it.isHost
                    } == true
                ) {
                    RoomInvite(
                        current.room.roomId,
                        current.room.name,
                        current.room.hostName,
                        hostedPassword,
                    ).encode()
                } else {
                    null
                }
            }
        }
    }

    fun setDisplayName(value: String) {
        _displayName.value = value.take(30)
        preferences.edit().putString("display_name", _displayName.value).apply()
    }

    fun saveDisplayName() {
        _displayName.value = _displayName.value.trim()
        preferences.edit().putString("display_name", _displayName.value).apply()
    }

    fun showCreateRoom() {
        if (requireName() && requireMeshReady()) _screen.value = AppScreen.CreateRoom
    }

    fun selectRoom(room: DiscoveredRoom) {
        if (!requireName() || !requireMeshReady()) return
        if (room.locked) _screen.value = AppScreen.Password(room) else join(room, "")
    }

    fun host(roomName: String, password: String) {
        if (!requireName() || !requireMeshReady()) return
        if (roomName.isBlank()) {
            _message.value = "Введите название комнаты"
            return
        }
        hostedPassword = password
        discovery.stop()
        VoiceRoomService.host(
            getApplication(),
            participantId,
            _displayName.value.trim(),
            roomName.trim().take(40),
            password,
            _noiseSuppression.value,
        )
        _screen.value = AppScreen.ActiveRoom
    }

    fun join(room: DiscoveredRoom, password: String) {
        if (!requireName() || !requireMeshReady()) return
        hostedPassword = password
        discovery.stop()
        VoiceRoomService.join(
            getApplication(),
            participantId,
            _displayName.value.trim(),
            room,
            password,
            _noiseSuppression.value,
        )
        _screen.value = AppScreen.ActiveRoom
    }

    fun joinFromQr(value: String) {
        if (!requireName() || !requireMeshReady()) return
        val invite = RoomInvite.decode(value)
        if (invite == null) {
            _message.value = "Это не QR-код Moto Voice"
            return
        }
        val nearby = rooms.value.firstOrNull { it.roomId == invite.roomId }
        if (nearby != null) {
            join(invite.applyTo(nearby), invite.password)
        } else {
            pendingInvite = invite
            _qrSearching.value = true
            _meshProblem.value = null
            discovery.start()
            qrTimeoutJob?.cancel()
            qrTimeoutJob = viewModelScope.launch {
                delay(30_000)
                if (pendingInvite?.roomId == invite.roomId) {
                    pendingInvite = null
                    _qrSearching.value = false
                    val error = "Mesh-узел из QR не найден. Подойди ближе к любому участнику"
                    _meshProblem.value = error
                    _message.value = error
                }
            }
        }
    }

    fun restartDiscovery() {
        if (session.value != null) return
        _meshProblem.value = MeshPrerequisites.problem(getApplication())
        if (_meshProblem.value == null) discovery.start() else discovery.stop()
    }

    fun forceScan() {
        if (!requireMeshReady() || session.value != null) return
        discovery.stop()
        discovery.start()
        _message.value = "Принудительный поиск mesh-узлов запущен"
    }

    fun cancelQrSearch() {
        pendingInvite = null
        qrTimeoutJob?.cancel()
        _qrSearching.value = false
    }

    fun setMuted(muted: Boolean) = VoiceRoomService.mute(getApplication(), muted)

    fun setNoiseSuppression(enabled: Boolean) {
        _noiseSuppression.value = enabled
        preferences.edit().putBoolean("noise_suppression", enabled).apply()
        if (session.value != null) {
            VoiceRoomService.setNoiseSuppression(getApplication(), enabled)
        }
    }

    fun leave() {
        VoiceRoomService.leave(getApplication())
        _screen.value = AppScreen.Lobby
        restartDiscovery()
    }

    fun back() {
        _screen.value = AppScreen.Lobby
    }

    fun consumeMessage() {
        _message.value = null
    }

    private fun requireName(): Boolean {
        if (_displayName.value.isBlank()) {
            _message.value = "Сначала введи своё имя"
            return false
        }
        return true
    }

    private fun requireMeshReady(): Boolean {
        val problem = MeshPrerequisites.problem(getApplication())
        _meshProblem.value = problem
        if (problem != null) {
            _message.value = problem
            return false
        }
        return true
    }

    override fun onCleared() {
        discovery.stop()
        super.onCleared()
    }
}
