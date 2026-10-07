package com.motovoice.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.motovoice.MainActivity
import com.motovoice.R
import com.motovoice.audio.MeshOpusAudioEngine
import com.motovoice.mesh.MeshDiagnostics
import com.motovoice.mesh.NearbyMeshTransport
import com.motovoice.model.DiscoveredRoom
import com.motovoice.model.Participant
import com.motovoice.model.RoomSession
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class VoiceRoomService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var transport: NearbyMeshTransport? = null
    private var engine: MeshOpusAudioEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var mediaSession: MediaSession
    private var textToSpeech: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        setupMediaSession()
        textToSpeech = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = textToSpeech?.setLanguage(Locale.US) != TextToSpeech.LANG_MISSING_DATA
                textToSpeech?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HOST, ACTION_JOIN -> {
                startForeground(NOTIFICATION_ID, notification("Подключение…", false))
                serviceScope.launch { startRoom(intent) }
            }
            ACTION_MUTE -> setMuted(intent.getBooleanExtra(EXTRA_MUTED, false))
            ACTION_NOISE_SUPPRESSION ->
                setNoiseSuppression(intent.getBooleanExtra(EXTRA_NOISE_SUPPRESSION, true))
            ACTION_LEAVE -> stopSelf()
        }
        return START_REDELIVER_INTENT
    }

    private suspend fun startRoom(intent: Intent) {
        closeRoom()
        runCatching {
            acquireLocks()
            val participantId = intent.getStringExtra(EXTRA_PARTICIPANT_ID) ?: UUID.randomUUID().toString()
            val participantName = intent.getStringExtra(EXTRA_PARTICIPANT_NAME).orEmpty()
            val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
            val noiseSuppression = intent.getBooleanExtra(EXTRA_NOISE_SUPPRESSION, true)
            val isHost = intent.action == ACTION_HOST
            val room = if (isHost) {
                val roomId = intent.getStringExtra(EXTRA_ROOM_ID) ?: UUID.randomUUID().toString()
                DiscoveredRoom(
                    roomId = roomId,
                    name = intent.getStringExtra(EXTRA_ROOM_NAME).orEmpty().ifBlank { "Комната" },
                    hostName = participantName,
                    locked = password.isNotBlank(),
                    hostAddress = "",
                    port = 0,
                )
            } else {
                DiscoveredRoom(
                    roomId = requireNotNull(intent.getStringExtra(EXTRA_ROOM_ID)),
                    name = intent.getStringExtra(EXTRA_ROOM_NAME).orEmpty(),
                    hostName = intent.getStringExtra(EXTRA_HOST_NAME).orEmpty(),
                    locked = intent.getBooleanExtra(EXTRA_LOCKED, false),
                    hostAddress = "",
                    port = 0,
                    gatewayEndpointId = intent.getStringExtra(EXTRA_GATEWAY_ENDPOINT),
                    hops = intent.getIntExtra(EXTRA_HOPS, 0),
                )
            }

            _session.value = RoomSession(room, participantId, emptyList(), isConnecting = true)
            val mesh = NearbyMeshTransport(
                context = this,
                room = room,
                localParticipant = Participant(participantId, participantName, isHost),
                password = password,
                scope = serviceScope,
            )
            transport = mesh
            launchStateCollectors(mesh)
            mesh.start()
            engine = MeshOpusAudioEngine(this, mesh, serviceScope).also { audio ->
                audio.setNoiseSuppression(noiseSuppression)
                val route = audio.start()
                _audioRoute.value = route
            }
            _noiseSuppression.value = noiseSuppression
            mediaSession.isActive = true
        }.onFailure {
            _errors.emit(it.message ?: "Не удалось начать разговор")
            stopSelf()
        }
    }

    private fun launchStateCollectors(mesh: NearbyMeshTransport) {
        serviceScope.launch {
            mesh.participants.collect { participants ->
                _session.value = _session.value?.copy(
                    participants = participants,
                    isConnecting = false,
                )
                val title = _session.value?.room?.name ?: "Moto Voice"
                updateNotification("$title · ${participants.size} чел.", _session.value?.isMuted == true)
            }
        }
        serviceScope.launch {
            mesh.errors.collect(_errors::emit)
        }
        serviceScope.launch {
            mesh.rangeStatus.collect { _rangeStatus.value = it }
        }
        serviceScope.launch {
            mesh.diagnostics.collect { _diagnostics.value = it }
        }
    }

    private fun setMuted(muted: Boolean) {
        engine?.setMuted(muted)
        _session.value = _session.value?.copy(isMuted = muted)
        val title = _session.value?.room?.name ?: "Moto Voice"
        updateNotification(title, muted)
    }

    private fun setNoiseSuppression(enabled: Boolean) {
        engine?.setNoiseSuppression(enabled)
        _noiseSuppression.value = enabled
    }

    private fun toggleMutedFromHeadset() {
        val nextMuted = !(_session.value?.isMuted ?: return)
        setMuted(nextMuted)
        if (ttsReady) {
            textToSpeech?.speak(
                if (nextMuted) "mute on" else "mute off",
                TextToSpeech.QUEUE_FLUSH,
                Bundle(),
                "motovoice-mute",
            )
        }
    }

    private fun setupMediaSession() {
        mediaSession = MediaSession(this, "MotoVoiceHeadsetControls").apply {
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE,
                    )
                    .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .build(),
            )
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (event != null && event.keyCode in MEDIA_TOGGLE_KEYS) {
                        if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                            toggleMutedFromHeadset()
                        }
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() = toggleMutedFromHeadset()
                override fun onPause() = toggleMutedFromHeadset()
            })
        }
    }

    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotoVoice::Room").apply {
                setReferenceCounted(false)
                acquire()
            }
        @Suppress("DEPRECATION")
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MotoVoice::Wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun closeRoom() {
        if (::mediaSession.isInitialized) mediaSession.isActive = false
        engine?.close()
        engine = null
        transport?.close()
        transport = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        _session.value = null
        _audioRoute.value = ""
        _rangeStatus.value = "Nearby/Wi‑Fi Direct"
        _diagnostics.value = MeshDiagnostics()
    }

    override fun onDestroy() {
        closeRoom()
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        if (::mediaSession.isInitialized) mediaSession.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.voice_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.voice_channel_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(text: String, muted: Boolean) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Moto Voice")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .addAction(
                0,
                if (muted) "Включить микрофон" else "Mute",
                servicePendingIntent(
                    ACTION_MUTE,
                    1,
                    Intent().putExtra(EXTRA_MUTED, !muted),
                ),
            )
            .addAction(0, "Выйти", servicePendingIntent(ACTION_LEAVE, 2))
            .build()

    private fun servicePendingIntent(action: String, requestCode: Int, extra: Intent = Intent()) =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, VoiceRoomService::class.java).setAction(action).putExtras(extra),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun updateNotification(text: String, muted: Boolean) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(text, muted))
    }

    companion object {
        private const val CHANNEL_ID = "voice_room"
        private const val NOTIFICATION_ID = 41
        private const val ACTION_HOST = "com.motovoice.HOST"
        private const val ACTION_JOIN = "com.motovoice.JOIN"
        private const val ACTION_MUTE = "com.motovoice.MUTE"
        private const val ACTION_NOISE_SUPPRESSION = "com.motovoice.NOISE_SUPPRESSION"
        private const val ACTION_LEAVE = "com.motovoice.LEAVE"
        private const val EXTRA_PARTICIPANT_ID = "participant_id"
        private const val EXTRA_PARTICIPANT_NAME = "participant_name"
        private const val EXTRA_PASSWORD = "password"
        private const val EXTRA_ROOM_ID = "room_id"
        private const val EXTRA_ROOM_NAME = "room_name"
        private const val EXTRA_HOST_NAME = "host_name"
        private const val EXTRA_LOCKED = "locked"
        private const val EXTRA_GATEWAY_ENDPOINT = "gateway_endpoint"
        private const val EXTRA_HOPS = "hops"
        private const val EXTRA_MUTED = "muted"
        private const val EXTRA_NOISE_SUPPRESSION = "noise_suppression"
        private val MEDIA_TOGGLE_KEYS = setOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_HEADSETHOOK,
        )

        private val _session = MutableStateFlow<RoomSession?>(null)
        val session: StateFlow<RoomSession?> = _session.asStateFlow()
        private val _audioRoute = MutableStateFlow("")
        val audioRoute: StateFlow<String> = _audioRoute.asStateFlow()
        private val _noiseSuppression = MutableStateFlow(true)
        val noiseSuppression: StateFlow<Boolean> = _noiseSuppression.asStateFlow()
        private val _rangeStatus = MutableStateFlow("Nearby/Wi‑Fi Direct")
        val rangeStatus: StateFlow<String> = _rangeStatus.asStateFlow()
        private val _diagnostics = MutableStateFlow(MeshDiagnostics())
        val diagnostics: StateFlow<MeshDiagnostics> = _diagnostics.asStateFlow()
        private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val errors: SharedFlow<String> = _errors.asSharedFlow()

        fun host(
            context: Context,
            participantId: String,
            participantName: String,
            roomName: String,
            password: String,
            noiseSuppression: Boolean,
        ) {
            val roomId = UUID.randomUUID().toString()
            start(
                context,
                Intent(context, VoiceRoomService::class.java)
                    .setAction(ACTION_HOST)
                    .putExtra(EXTRA_ROOM_ID, roomId)
                    .putExtra(EXTRA_PARTICIPANT_ID, participantId)
                    .putExtra(EXTRA_PARTICIPANT_NAME, participantName)
                    .putExtra(EXTRA_ROOM_NAME, roomName)
                    .putExtra(EXTRA_PASSWORD, password)
                    .putExtra(EXTRA_NOISE_SUPPRESSION, noiseSuppression),
            )
        }

        fun join(
            context: Context,
            participantId: String,
            participantName: String,
            room: DiscoveredRoom,
            password: String,
            noiseSuppression: Boolean,
        ) {
            start(
                context,
                Intent(context, VoiceRoomService::class.java)
                    .setAction(ACTION_JOIN)
                    .putExtra(EXTRA_PARTICIPANT_ID, participantId)
                    .putExtra(EXTRA_PARTICIPANT_NAME, participantName)
                    .putExtra(EXTRA_PASSWORD, password)
                    .putExtra(EXTRA_NOISE_SUPPRESSION, noiseSuppression)
                    .putExtra(EXTRA_ROOM_ID, room.roomId)
                    .putExtra(EXTRA_ROOM_NAME, room.name)
                    .putExtra(EXTRA_HOST_NAME, room.hostName)
                    .putExtra(EXTRA_LOCKED, room.locked)
                    .putExtra(EXTRA_GATEWAY_ENDPOINT, room.gatewayEndpointId)
                    .putExtra(EXTRA_HOPS, room.hops),
            )
        }

        fun mute(context: Context, muted: Boolean) {
            context.startService(
                Intent(context, VoiceRoomService::class.java)
                    .setAction(ACTION_MUTE)
                    .putExtra(EXTRA_MUTED, muted),
            )
        }

        fun setNoiseSuppression(context: Context, enabled: Boolean) {
            context.startService(
                Intent(context, VoiceRoomService::class.java)
                    .setAction(ACTION_NOISE_SUPPRESSION)
                    .putExtra(EXTRA_NOISE_SUPPRESSION, enabled),
            )
        }

        fun leave(context: Context) {
            context.startService(Intent(context, VoiceRoomService::class.java).setAction(ACTION_LEAVE))
        }

        private fun start(context: Context, intent: Intent) {
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
