package com.openchamber.ptt.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidAudioTrackPlayer : PcmTrackPlayer {
    private val stopped = AtomicBoolean(false)
    private val trackLock = Any()
    private var audioTrack: AudioTrack? = null
    private var activeSampleRate: Int = 0
    private var activePrerollFrames: Int = 0
    private var activeStartSpeechFrame: Int = 0
    private var activeSpeechFramesInBuffer: Int = 0
    private var capturedSpeechFrameValue: Int? = null

    override suspend fun play(wav: WavAudio, useCommunicationUsage: Boolean) {
        playFromOffset(
            wav = wav,
            prerollFrames = 0,
            startSpeechFrame = 0,
            useCommunicationUsage = useCommunicationUsage,
            onProgress = null,
        )
    }

    override suspend fun playFromOffset(
        wav: WavAudio,
        prerollFrames: Int,
        startSpeechFrame: Int,
        useCommunicationUsage: Boolean,
        onProgress: ((positionMs: Long, durationMs: Long) -> Unit)?,
    ) {
        if (stopped.get() || wav.pcmData.isEmpty()) return

        val channelMask = when (wav.channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> throw WavParseException("Unsupported channel count for AudioTrack: ${wav.channels}")
        }

        val encoding = resolveAudioEncoding(wav)
        val bytesPerSample = wav.bitsPerSample / 8
        val frameSize = (wav.channels * bytesPerSample).coerceAtLeast(1)
        val totalWavFrames = wav.pcmData.size / frameSize
        val safePrerollFrames = prerollFrames.coerceIn(0, totalWavFrames)
        val safeStartSpeechFrame = startSpeechFrame.coerceAtLeast(0)
        val speechFramesInBuffer = (totalWavFrames - safePrerollFrames).coerceAtLeast(0)
        val fullSpeechFrames = safeStartSpeechFrame + speechFramesInBuffer
        val fullDurationMs = if (wav.sampleRate > 0) {
            ((fullSpeechFrames.toLong() * 1000L) / wav.sampleRate.toLong()).coerceAtLeast(1L)
        } else {
            1L
        }

        val minBufferSize = AudioTrack.getMinBufferSize(wav.sampleRate, channelMask, encoding)
        if (minBufferSize <= 0) {
            throw IllegalStateException(
                "Invalid AudioTrack minBufferSize ($minBufferSize) for ${wav.sampleRate}Hz/${wav.channels}ch/${wav.bitsPerSample}bit",
            )
        }

        val targetBufferSize = maxOf(minBufferSize * 2, WRITE_CHUNK_BYTES)
        val alignedBufferSize = ((targetBufferSize + frameSize - 1) / frameSize) * frameSize

        val attributes = AudioAttributes.Builder()
            .setUsage(
                if (useCommunicationUsage) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
                },
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(wav.sampleRate)
            .setChannelMask(channelMask)
            .setEncoding(encoding)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(alignedBufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            throw IllegalStateException("AudioTrack failed to initialize (state=${track.state})")
        }

        synchronized(trackLock) {
            if (stopped.get()) {
                runCatching { track.release() }
                throw CancellationException("TTS stopped")
            }
            audioTrack = track
            activeSampleRate = wav.sampleRate
            activePrerollFrames = safePrerollFrames
            activeStartSpeechFrame = safeStartSpeechFrame
            activeSpeechFramesInBuffer = speechFramesInBuffer
            capturedSpeechFrameValue = safeStartSpeechFrame
        }

        try {
            track.play()
            var lastReportedPosMs = -1L
            val initialPosMs = positionMsForSpeechFrame(
                speechFrame = safeStartSpeechFrame,
                sampleRate = wav.sampleRate,
                fullDurationMs = fullDurationMs,
            )
            onProgress?.invoke(initialPosMs, fullDurationMs)
            lastReportedPosMs = initialPosMs

            val pcm = wav.pcmData
            val alignedChunkSize = ((WRITE_CHUNK_BYTES / frameSize).coerceAtLeast(1)) * frameSize
            var offset = 0

            while (offset < pcm.size && !stopped.get() && currentCoroutineContext().isActive) {
                val length = minOf(alignedChunkSize, pcm.size - offset)
                val written = track.write(pcm, offset, length, AudioTrack.WRITE_BLOCKING)
                if (stopped.get() || !currentCoroutineContext().isActive) {
                    throw CancellationException("TTS stopped")
                }
                if (written < 0) {
                    throw IllegalStateException("AudioTrack.write failed with code $written")
                }
                if (written == 0) {
                    delay(10L)
                } else {
                    offset += written
                }
                val currentSpeechFrame = sampleCurrentSpeechFrame(
                    track = track,
                    prerollFrames = safePrerollFrames,
                    startSpeechFrame = safeStartSpeechFrame,
                    speechFramesInBuffer = speechFramesInBuffer,
                )
                synchronized(trackLock) {
                    if (!stopped.get()) {
                        capturedSpeechFrameValue = maxOf(capturedSpeechFrameValue ?: 0, currentSpeechFrame)
                    }
                }
                val posMs = positionMsForSpeechFrame(currentSpeechFrame, wav.sampleRate, fullDurationMs)
                if (posMs - lastReportedPosMs >= PROGRESS_EMIT_STEP_MS) {
                    lastReportedPosMs = posMs
                    onProgress?.invoke(posMs, fullDurationMs)
                }
            }

            if (stopped.get() || !currentCoroutineContext().isActive) {
                throw CancellationException("TTS stopped")
            }

            waitForDrain(
                track = track,
                totalFrames = totalWavFrames,
                sampleRate = wav.sampleRate,
                prerollFrames = safePrerollFrames,
                startSpeechFrame = safeStartSpeechFrame,
                speechFramesInBuffer = speechFramesInBuffer,
                fullDurationMs = fullDurationMs,
                lastReportedPosMs = lastReportedPosMs,
                onProgress = onProgress,
            )
            if (!stopped.get() && currentCoroutineContext().isActive) {
                synchronized(trackLock) {
                    capturedSpeechFrameValue = fullSpeechFrames
                }
                onProgress?.invoke(fullDurationMs, fullDurationMs)
            }
        } finally {
            synchronized(trackLock) {
                if (audioTrack === track) {
                    if (!stopped.get() && track.state == AudioTrack.STATE_INITIALIZED) {
                        val finalFrame = sampleCurrentSpeechFrame(
                            track = track,
                            prerollFrames = safePrerollFrames,
                            startSpeechFrame = safeStartSpeechFrame,
                            speechFramesInBuffer = speechFramesInBuffer,
                        )
                        capturedSpeechFrameValue = maxOf(capturedSpeechFrameValue ?: 0, finalFrame)
                    }
                    audioTrack = null
                }
            }
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
            }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    override fun capturedSpeechFrame(): Int? = synchronized(trackLock) { capturedSpeechFrameValue }

    override fun stopNow() {
        stopped.set(true)
        val track = synchronized(trackLock) {
            val active = audioTrack
            if (active != null && active.state == AudioTrack.STATE_INITIALIZED) {
                val frame = sampleCurrentSpeechFrame(
                    track = active,
                    prerollFrames = activePrerollFrames,
                    startSpeechFrame = activeStartSpeechFrame,
                    speechFramesInBuffer = activeSpeechFramesInBuffer,
                )
                capturedSpeechFrameValue = maxOf(capturedSpeechFrameValue ?: 0, frame)
            }
            active
        }
        track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.stop() }
        }
    }

    private suspend fun waitForDrain(
        track: AudioTrack,
        totalFrames: Int,
        sampleRate: Int,
        prerollFrames: Int,
        startSpeechFrame: Int,
        speechFramesInBuffer: Int,
        fullDurationMs: Long,
        lastReportedPosMs: Long,
        onProgress: ((positionMs: Long, durationMs: Long) -> Unit)?,
    ) {
        if (totalFrames <= 0) return

        val remainingFrames = (totalFrames.toLong() - (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL))
            .coerceAtLeast(0L)
        val expectedDrainMs = if (sampleRate > 0) (remainingFrames * 1000L) / sampleRate else 0L
        val deadlineMs = System.currentTimeMillis() + maxOf(MIN_DRAIN_WAIT_MS, expectedDrainMs + DRAIN_GRACE_MS)
        var lastEmit = lastReportedPosMs

        while (!stopped.get() && currentCoroutineContext().isActive) {
            val headPosition = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val speechFrame = sampleCurrentSpeechFrameFromHead(
                headPosition = headPosition,
                prerollFrames = prerollFrames,
                startSpeechFrame = startSpeechFrame,
                speechFramesInBuffer = speechFramesInBuffer,
            )
            synchronized(trackLock) {
                capturedSpeechFrameValue = maxOf(capturedSpeechFrameValue ?: 0, speechFrame)
            }
            val posMs = positionMsForSpeechFrame(speechFrame, sampleRate, fullDurationMs)
            if (posMs - lastEmit >= PROGRESS_EMIT_STEP_MS) {
                lastEmit = posMs
                onProgress?.invoke(posMs, fullDurationMs)
            }
            if (headPosition >= totalFrames.toLong()) {
                break
            }
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                break
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                break
            }
            delay(DRAIN_POLL_INTERVAL_MS)
        }
    }

    private fun sampleCurrentSpeechFrame(
        track: AudioTrack,
        prerollFrames: Int,
        startSpeechFrame: Int,
        speechFramesInBuffer: Int,
    ): Int {
        val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
        return sampleCurrentSpeechFrameFromHead(head, prerollFrames, startSpeechFrame, speechFramesInBuffer)
    }

    private fun sampleCurrentSpeechFrameFromHead(
        headPosition: Long,
        prerollFrames: Int,
        startSpeechFrame: Int,
        speechFramesInBuffer: Int,
    ): Int {
        val playedSpeechFrames = (headPosition - prerollFrames.toLong())
            .coerceIn(0L, speechFramesInBuffer.toLong())
        return startSpeechFrame + playedSpeechFrames.toInt()
    }

    private fun positionMsForSpeechFrame(
        speechFrame: Int,
        sampleRate: Int,
        fullDurationMs: Long,
    ): Long {
        if (sampleRate <= 0) return 0L
        return ((speechFrame.toLong() * 1000L) / sampleRate.toLong()).coerceIn(0L, fullDurationMs)
    }

    private fun resolveAudioEncoding(wav: WavAudio): Int {
        if (wav.audioFormat == WavAudio.FORMAT_IEEE_FLOAT && wav.bitsPerSample == 32) {
            return AudioFormat.ENCODING_PCM_FLOAT
        }
        if (wav.audioFormat != WavAudio.FORMAT_PCM) {
            throw WavParseException("Unsupported WAV encoding format=${wav.audioFormat}, bits=${wav.bitsPerSample}")
        }
        return when (wav.bitsPerSample) {
            8 -> AudioFormat.ENCODING_PCM_8BIT
            16 -> AudioFormat.ENCODING_PCM_16BIT
            24 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AudioFormat.ENCODING_PCM_24BIT_PACKED
            } else {
                throw WavParseException("24-bit PCM requires Android 12+ (API 31)")
            }
            32 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AudioFormat.ENCODING_PCM_32BIT
            } else {
                throw WavParseException("32-bit PCM requires Android 12+ (API 31)")
            }
            else -> throw WavParseException("Unsupported PCM bit depth: ${wav.bitsPerSample}")
        }
    }

    companion object {
        private const val WRITE_CHUNK_BYTES = 4096
        private const val DRAIN_POLL_INTERVAL_MS = 20L
        private const val MIN_DRAIN_WAIT_MS = 1_500L
        private const val DRAIN_GRACE_MS = 1_500L
        private const val PROGRESS_EMIT_STEP_MS = 250L
    }
}
