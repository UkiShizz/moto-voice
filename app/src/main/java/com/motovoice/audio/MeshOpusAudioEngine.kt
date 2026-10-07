package com.motovoice.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import androidx.core.content.ContextCompat
import com.motovoice.mesh.MeshLinkQuality
import com.motovoice.mesh.NearbyMeshTransport
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

class MeshOpusAudioEngine(
    context: Context,
    private val transport: NearbyMeshTransport,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val routeManager = AudioRouteManager(appContext)
    private val running = AtomicBoolean(false)
    private val jitterBuffers = ConcurrentHashMap<String, StreamJitterBuffer>()
    private val decoders = ConcurrentHashMap<String, OpusDecoder>()
    private val lastAudioSequence = ConcurrentHashMap<String, Long>()
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var packetJob: Job? = null
    @Volatile private var muted = false
    @Volatile private var noiseSuppressionEnabled = true
    private var previousMicSample = 0f
    private var previousFilteredSample = 0f

    fun start(): String {
        check(
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        ) { "Нет разрешения на микрофон" }
        val route = routeManager.startCommunicationMode()
        val inputBuffer = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, ENCODING),
            FRAME_SAMPLES * 8,
        )
        val outputBuffer = maxOf(
            AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, ENCODING),
            FRAME_SAMPLES * 24,
        )
        audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(inputBuffer)
            .build()
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(outputBuffer)
            .build()

        audioRecord?.audioSessionId?.let { sessionId ->
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = noiseSuppressionEnabled
                }
            }
        }
        running.set(true)
        packetJob = scope.launch {
            transport.audioPackets.collect { packet ->
                val previous = lastAudioSequence[packet.originId] ?: Long.MIN_VALUE
                if (packet.sequence <= previous) return@collect
                val batch = transport.decryptAudio(packet) ?: return@collect
                val encodedFrames = runCatching { OpusBatchCodec.decode(batch) }.getOrNull()
                    ?: return@collect
                lastAudioSequence[packet.originId] = packet.sequence
                val decoder = decoders.getOrPut(packet.originId) {
                    OpusDecoder(SAMPLE_RATE, CHANNELS)
                }
                val jitter = jitterBuffers.getOrPut(packet.originId) { StreamJitterBuffer() }
                encodedFrames.forEach { encoded ->
                    val decoded = ShortArray(FRAME_SAMPLES)
                    val count = runCatching {
                        decoder.decode(encoded, 0, encoded.size, decoded, 0, FRAME_SAMPLES, false)
                    }.getOrDefault(0)
                    if (count > 0) {
                        jitter.offer(decoded.copyOf(count))
                    }
                }
            }
        }
        startCaptureThread()
        startPlaybackThread()
        return route
    }

    fun setMuted(value: Boolean) {
        muted = value
        transport.setMuted(value)
    }

    fun setNoiseSuppression(enabled: Boolean) {
        noiseSuppressionEnabled = enabled
        noiseSuppressor?.enabled = enabled
        if (!enabled) {
            previousMicSample = 0f
            previousFilteredSample = 0f
        }
    }

    private fun startCaptureThread() {
        Thread({
            val recorder = audioRecord ?: return@Thread
            val encoder = OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP)
            encoder.useVBR = true
            encoder.useConstrainedVBR = true
            encoder.complexity = 8
            val pcm = ShortArray(FRAME_SAMPLES)
            val encoded = ByteArray(MAX_OPUS_PACKET)
            val batch = ArrayList<ByteArray>(MAX_FRAMES_PER_BATCH)
            var framesSinceAdaptation = ADAPT_EVERY_FRAMES
            var targetBatchFrames = 3
            recorder.startRecording()
            while (running.get()) {
                val read = recorder.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (read == FRAME_SAMPLES && !muted) {
                    if (noiseSuppressionEnabled) applyWindFilter(pcm)
                    if (++framesSinceAdaptation >= ADAPT_EVERY_FRAMES) {
                        framesSinceAdaptation = 0
                        targetBatchFrames = configureEncoder(encoder, transport.linkQuality.value)
                    }
                    val size = encoder.encode(pcm, 0, FRAME_SAMPLES, encoded, 0, encoded.size)
                    if (size > 0) batch += encoded.copyOf(size)
                    if (batch.size >= targetBatchFrames) {
                        transport.sendAudio(OpusBatchCodec.encode(batch))
                        batch.clear()
                    }
                } else if (muted) {
                    batch.clear()
                }
            }
        }, "MotoVoice-OpusCapture").apply { priority = Thread.MAX_PRIORITY }.start()
    }

    private fun startPlaybackThread() {
        Thread({
            val player = audioTrack ?: return@Thread
            val mixed = ShortArray(FRAME_SAMPLES)
            player.play()
            while (running.get()) {
                mixed.fill(0)
                val quality = transport.linkQuality.value
                jitterBuffers.values.forEach { it.setLinkQuality(quality) }
                val frames = jitterBuffers.values.mapNotNull { it.nextFrame() }
                if (frames.isEmpty()) {
                    player.write(SILENCE, 0, SILENCE.size, AudioTrack.WRITE_BLOCKING)
                    continue
                }
                for (sample in mixed.indices) {
                    var sum = 0
                    frames.forEach { frame -> if (sample < frame.size) sum += frame[sample].toInt() }
                    mixed[sample] = sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                player.write(mixed, 0, mixed.size, AudioTrack.WRITE_BLOCKING)
            }
        }, "MotoVoice-OpusPlayback").apply { priority = Thread.MAX_PRIORITY }.start()
    }

    private fun configureEncoder(encoder: OpusEncoder, quality: MeshLinkQuality): Int {
        when (quality) {
            MeshLinkQuality.GOOD -> {
                encoder.bitrate = 24_000
                encoder.packetLossPercent = 3
                encoder.useInbandFEC = false
                return 2
            }
            MeshLinkQuality.FAIR -> {
                encoder.bitrate = 18_000
                encoder.packetLossPercent = 10
                encoder.useInbandFEC = true
                return 3
            }
            MeshLinkQuality.POOR -> {
                encoder.bitrate = 12_000
                encoder.packetLossPercent = 20
                encoder.useInbandFEC = true
                return 4
            }
        }
    }

    private fun applyWindFilter(pcm: ShortArray) {
        // 120 Hz first-order high-pass: removes wind/engine rumble before Opus.
        val alpha = 0.955f
        for (index in pcm.indices) {
            val input = pcm[index].toFloat()
            val filtered = alpha * (previousFilteredSample + input - previousMicSample)
            previousMicSample = input
            previousFilteredSample = filtered
            pcm[index] = filtered.toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    fun close() {
        running.set(false)
        packetJob?.cancel()
        runCatching { audioRecord?.stop() }
        runCatching { audioTrack?.stop() }
        echoCanceler?.release()
        noiseSuppressor?.release()
        audioRecord?.release()
        audioTrack?.release()
        jitterBuffers.clear()
        decoders.clear()
        lastAudioSequence.clear()
        routeManager.stop()
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val CHANNELS = 1
        private const val FRAME_SAMPLES = 320
        private const val MAX_FRAMES_PER_BATCH = 4
        private const val ADAPT_EVERY_FRAMES = 50
        private const val MAX_OPUS_PACKET = 400
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private val SILENCE = ShortArray(FRAME_SAMPLES)
    }

    private class StreamJitterBuffer {
        private val frames = ArrayDeque<ShortArray>()
        private var primed = false
        private var lastFrame: ShortArray? = null
        private var consecutiveLosses = 0
        private var targetFrames = 6
        private var stableFrames = 0

        @Synchronized
        fun offer(frame: ShortArray) {
            if (frames.size >= MAX_BUFFER_FRAMES) {
                frames.removeFirst()
                targetFrames = (targetFrames + 1).coerceAtMost(MAX_TARGET_FRAMES)
                stableFrames = 0
            }
            frames.addLast(frame)
        }

        @Synchronized
        fun setLinkQuality(quality: MeshLinkQuality) {
            val minimum = when (quality) {
                MeshLinkQuality.GOOD -> MIN_TARGET_FRAMES
                MeshLinkQuality.FAIR -> 6
                MeshLinkQuality.POOR -> 9
            }
            if (targetFrames < minimum) targetFrames = minimum
        }

        @Synchronized
        fun nextFrame(): ShortArray? {
            if (!primed) {
                if (frames.size < targetFrames) return null
                primed = true
            }
            frames.removeFirstOrNull()?.let {
                lastFrame = it
                consecutiveLosses = 0
                stableFrames++
                if (stableFrames >= STABLE_FRAMES_BEFORE_REDUCE &&
                    targetFrames > MIN_TARGET_FRAMES
                ) {
                    targetFrames--
                    stableFrames = 0
                }
                return it
            }
            primed = false
            consecutiveLosses++
            stableFrames = 0
            targetFrames = (targetFrames + 1).coerceAtMost(MAX_TARGET_FRAMES)
            val previous = lastFrame ?: return null
            if (consecutiveLosses > CONCEALMENT_FRAMES) return null
            val gain = if (consecutiveLosses == 1) 0.55f else 0.25f
            return ShortArray(previous.size) { index -> (previous[index] * gain).toInt().toShort() }
        }

        companion object {
            private const val MIN_TARGET_FRAMES = 4
            private const val MAX_TARGET_FRAMES = 12
            private const val MAX_BUFFER_FRAMES = 18
            private const val CONCEALMENT_FRAMES = 2
            private const val STABLE_FRAMES_BEFORE_REDUCE = 500
        }
    }
}
