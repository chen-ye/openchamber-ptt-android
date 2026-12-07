package com.openchamber.ptt.audio

import com.openchamber.ptt.tts.WavAudio
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

@OptIn(ExperimentalCoroutinesApi::class)
class AudioOutputCoordinatorTest {
    @Test
    fun `prependDitheredPreroll prepends deterministic bounded TPDF dither and preserves speech bytes`() {
        val speechPcm = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08)
        val wav = WavAudio(
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
            pcmData = speechPcm,
            audioFormat = WavAudio.FORMAT_PCM,
        )

        val out1 = AudioPreroll.prependDitheredPreroll(wav, prerollMs = 160)
        val out2 = AudioPreroll.prependDitheredPreroll(wav, prerollMs = 160)

        val expectedPrerollSamples = (24_000 * 160 / 1000) * 1
        val expectedPrerollBytes = expectedPrerollSamples * 2
        assertEquals(expectedPrerollBytes + speechPcm.size, out1.pcmData.size)
        assertArrayEquals(out1.pcmData, out2.pcmData)

        var sumSquares = 0.0
        for (i in 0 until expectedPrerollSamples) {
            val lo = out1.pcmData[i * 2].toInt() and 0xFF
            val hi = out1.pcmData[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            assertTrue("Sample $sample exceeded ±3 LSB", sample in -3..3)
            sumSquares += sample.toDouble() * sample.toDouble()
        }
        val rms = sqrt(sumSquares / expectedPrerollSamples)
        assertTrue("Expected non-zero RMS for TPDF dither, got $rms", rms > 0.5)

        val trailing = out1.pcmData.copyOfRange(expectedPrerollBytes, out1.pcmData.size)
        assertArrayEquals(speechPcm, trailing)
    }

    @Test
    fun `prependDitheredPreroll handles stereo, edge cases, and non-16-bit formats with frame alignment`() {
        val emptyWav = WavAudio(24_000, 1, 16, ByteArray(0), WavAudio.FORMAT_PCM)
        assertSame(emptyWav, AudioPreroll.prependDitheredPreroll(emptyWav, 160))

        val speechStereo = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val stereoWav = WavAudio(48_000, 2, 16, speechStereo, WavAudio.FORMAT_PCM)
        assertSame(stereoWav, AudioPreroll.prependDitheredPreroll(stereoWav, prerollMs = 0))
        val stereoOut = AudioPreroll.prependDitheredPreroll(stereoWav, prerollMs = 160)
        val expectedStereoPrerollBytes = (48_000 * 160 / 1000) * 2 * 2
        assertEquals(expectedStereoPrerollBytes + speechStereo.size, stereoOut.pcmData.size)
        assertArrayEquals(
            speechStereo,
            stereoOut.pcmData.copyOfRange(expectedStereoPrerollBytes, stereoOut.pcmData.size),
        )

        val pcm8Speech = byteArrayOf(0x70, 0x90.toByte())
        val pcm8 = WavAudio(16_000, 1, 8, pcm8Speech, WavAudio.FORMAT_PCM)
        val pcm8Out = AudioPreroll.prependDitheredPreroll(pcm8, prerollMs = 10)
        val expected8PrerollBytes = (16_000 * 10 / 1000) * 1
        assertEquals(expected8PrerollBytes + pcm8Speech.size, pcm8Out.pcmData.size)
        for (i in 0 until expected8PrerollBytes) {
            assertEquals(0x80.toByte(), pcm8Out.pcmData[i])
        }
        assertArrayEquals(
            pcm8Speech,
            pcm8Out.pcmData.copyOfRange(expected8PrerollBytes, pcm8Out.pcmData.size),
        )

        val floatSpeech = ByteArray(8) { 0x3F }
        val floatWav = WavAudio(24_000, 2, 32, floatSpeech, WavAudio.FORMAT_IEEE_FLOAT)
        val floatOut = AudioPreroll.prependDitheredPreroll(floatWav, prerollMs = 10)
        val expectedFloatPrerollBytes = (24_000 * 10 / 1000) * 2 * 4
        assertEquals(expectedFloatPrerollBytes + floatSpeech.size, floatOut.pcmData.size)
        assertEquals(0, floatOut.pcmData.size % 8)
        assertArrayEquals(
            floatSpeech,
            floatOut.pcmData.copyOfRange(expectedFloatPrerollBytes, floatOut.pcmData.size),
        )
    }

    @Test
    fun `coordinator awaits active cue drain plus 70ms gap and resolves warm sink preroll as 0`() = runTest {
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { testScheduler.currentTime })

        coordinator.onCueStarted(durationMs = 200)
        advanceTimeBy(50L)
        runCurrent()

        val deferred = async {
            coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
        }
        runCurrent()
        // 150ms remaining + 70ms gap = 220ms wait
        assertTrue(!deferred.isCompleted)

        advanceTimeBy(219L)
        runCurrent()
        assertTrue(!deferred.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(deferred.isCompleted)
        assertEquals(0, deferred.await())
        assertEquals(270L, testScheduler.currentTime)
    }

    @Test
    fun `coordinator returns 160ms preroll when cold on A2DP and 0ms when warm or SCO pinned`() = runTest {
        var nowMs = 1_000L
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { nowMs })

        // SCO pinned never adds A2DP cold-sink preroll
        assertEquals(0, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = true))

        // Cold A2DP sink returns 160ms
        assertEquals(160, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))

        coordinator.onSpeechPlaybackStarted()
        nowMs += 500L
        coordinator.onSpeechPlaybackFinished()

        // Warm within 2500ms threshold -> 0ms
        nowMs += 2_500L
        assertEquals(0, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))

        // Idle past 2500ms threshold -> 160ms again
        nowMs += 2_501L
        assertEquals(160, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))
    }

    @Test
    fun `stopAll clears active cue end time immediately`() = runTest {
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { testScheduler.currentTime })
        coordinator.onCueStarted(durationMs = 500)
        coordinator.stopAll()

        val preroll = coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(0, preroll)
    }

    @Test
    fun `invalidateSinkWarmth clears A2DP warmth and preserves 160ms preroll on subsequent media playback`() = runTest {
        var nowMs = 1_000L
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { nowMs })

        // Warm sink via speech playback
        coordinator.onSpeechPlaybackStarted()
        nowMs += 100L
        coordinator.onSpeechPlaybackFinished()
        assertEquals(0, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))

        // Transitioning through SCO/Telecom invalidates sink warmth -> next media playback gets 160ms preroll
        coordinator.invalidateSinkWarmth()
        assertEquals(160, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))

        // Warm via media cue, then invalidate again -> 160ms preroll returns
        coordinator.onCueStarted(durationMs = 150, useCommunicationUsage = false)
        nowMs += 200L
        coordinator.onCueStopped(useCommunicationUsage = false)
        assertEquals(0, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))

        coordinator.invalidateSinkWarmth()
        assertEquals(160, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))
    }

    @Test
    fun `SCO cues with useCommunicationUsage true drain properly without warming A2DP media sink`() = runTest {
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { testScheduler.currentTime })

        // Start a 200ms SCO cue while A2DP sink is cold
        coordinator.onCueStarted(durationMs = 200L, useCommunicationUsage = true)
        advanceTimeBy(50L)
        runCurrent()

        // Subsequent media playback still waits for cue drain + 70ms gap, and STILL gets 160ms A2DP preroll
        val deferred = async {
            coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
        }
        runCurrent()
        assertTrue(!deferred.isCompleted)

        advanceTimeBy(220L)
        runCurrent()
        assertTrue(deferred.isCompleted)
        assertEquals(160, deferred.await())

        // Explicit onCueStopped(useCommunicationUsage = true) and stopAll() after SCO cue also keep media sink cold
        coordinator.onCueStarted(durationMs = 300L, useCommunicationUsage = true)
        advanceTimeBy(100L)
        coordinator.onCueStopped(useCommunicationUsage = true)
        assertEquals(160, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))

        coordinator.onCueStarted(durationMs = 300L, useCommunicationUsage = true)
        coordinator.stopAll()
        assertEquals(160, coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false))
    }

    @Test
    fun `explicit completionSignal waits past heuristic estimate for cold on-device init and applies post-cue gap`() = runTest {
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { testScheduler.currentTime })
        val cueDone = CompletableDeferred<Unit>()

        // Heuristic estimate is 500ms, but cold TextToSpeech init stretches real completion to 1_800ms
        coordinator.onCueStarted(
            durationMs = 500L,
            useCommunicationUsage = false,
            completionSignal = cueDone,
        )

        val drain = async {
            coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
        }
        runCurrent()
        assertFalse(drain.isCompleted)

        // Past the 500ms heuristic estimate, drain MUST still wait for explicit completionSignal
        advanceTimeBy(1_500L)
        runCurrent()
        assertFalse(drain.isCompleted)

        // Cue finishes at t=1_800ms -> drains after 70ms post-cue gap (t=1_870ms) with warm sink (0ms preroll)
        advanceTimeBy(300L)
        runCurrent()
        coordinator.onCueStopped(useCommunicationUsage = false, completionSignal = cueDone)
        runCurrent()
        assertFalse(drain.isCompleted)

        advanceTimeBy(69L)
        runCurrent()
        assertFalse(drain.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(drain.isCompleted)
        assertEquals(0, drain.await())
        assertEquals(1_870L, testScheduler.currentTime)
    }

    @Test
    fun `stale completionSignal stop cannot clear a newer cue, hung cue caps at MAX_ON_DEVICE_CUE_WAIT_MS, and SCO cue keeps A2DP cold`() = runTest {
        val coordinator = AudioOutputCoordinator(clockElapsedMs = { testScheduler.currentTime })

        // 1. Stale token cannot wipe a newer cue's completionSignal
        val sig1 = CompletableDeferred<Unit>()
        val sig2 = CompletableDeferred<Unit>()
        coordinator.onCueStarted(durationMs = 400L, useCommunicationUsage = true, completionSignal = sig1)
        coordinator.onCueStarted(durationMs = 400L, useCommunicationUsage = true, completionSignal = sig2)
        coordinator.onCueStopped(useCommunicationUsage = true, completionSignal = sig1)

        val drainSco = async {
            coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
        }
        runCurrent()
        assertFalse(drainSco.isCompleted)

        advanceTimeBy(150L)
        coordinator.onCueStopped(useCommunicationUsage = true, completionSignal = sig2)
        advanceTimeBy(AudioOutputCoordinator.DEFAULT_POST_CUE_GAP_MS)
        runCurrent()
        assertTrue(drainSco.isCompleted)
        // SCO cue must not warm A2DP media sink -> 160ms cold preroll preserved
        assertEquals(160, drainSco.await())

        // 2. Hung on-device cue is bounded by MAX_ON_DEVICE_CUE_WAIT_MS (6_000ms) + 70ms gap
        val hungSig = CompletableDeferred<Unit>()
        val startMs = testScheduler.currentTime
        coordinator.onCueStarted(durationMs = 500L, useCommunicationUsage = false, completionSignal = hungSig)
        val drainHung = async {
            coordinator.awaitCueDrainAndResolvePrerollMs(useCommunicationUsage = false)
        }
        advanceTimeBy(AudioOutputCoordinator.MAX_ON_DEVICE_CUE_WAIT_MS + AudioOutputCoordinator.DEFAULT_POST_CUE_GAP_MS - 1L)
        runCurrent()
        assertFalse(drainHung.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(drainHung.isCompleted)
        assertEquals(
            startMs + AudioOutputCoordinator.MAX_ON_DEVICE_CUE_WAIT_MS + AudioOutputCoordinator.DEFAULT_POST_CUE_GAP_MS,
            testScheduler.currentTime,
        )
    }
}
