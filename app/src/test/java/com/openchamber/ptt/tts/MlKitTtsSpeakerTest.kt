package com.openchamber.ptt.tts

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse
import com.google.mlkit.genai.texttospeech.VoiceInfo
import com.openchamber.ptt.voice.MlKitAvailability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MlKitTtsSpeakerTest {
    private class FakeClientHandle(
        private val onGetSupportedVoices: suspend (Locale) -> List<VoiceInfo> = { emptyList() },
        private val onCheckStatus: suspend (VoiceInfo) -> Int = { 0 },
        private val onSynthesizeText: (String, VoiceInfo, Boolean, Int) -> Flow<SpeechSynthesizerResponse> =
            { _, _, _, _ -> emptyFlow() },
        private val onStop: () -> Unit = {},
        private val onClose: () -> Unit = {},
    ) : MlKitTtsClientHandle {
        override suspend fun getSupportedVoices(locale: Locale): List<VoiceInfo> =
            onGetSupportedVoices(locale)

        override suspend fun checkStatus(voice: VoiceInfo): Int = onCheckStatus(voice)

        override fun download(voice: VoiceInfo): Flow<DownloadStatus> = emptyFlow()

        override fun synthesizeText(
            text: String,
            voice: VoiceInfo,
            useCommunicationUsage: Boolean,
            queueMode: Int,
        ): Flow<SpeechSynthesizerResponse> =
            onSynthesizeText(text, voice, useCommunicationUsage, queueMode)

        override fun stop() = onStop()

        override fun close() = onClose()
    }

    @Test
    fun `shutdown does not block on hung getClient and closes late client off caller thread`() = runBlocking {
        val callerThread = Thread.currentThread()
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val closeLatch = CountDownLatch(1)
        val closeThread = AtomicReference<Thread?>()

        val speaker = MlKitTtsSpeaker(
            defaultLocale = Locale.US,
            ioDispatcher = Dispatchers.IO,
            probeTimeoutMs = 15_000L,
            clientFactory = {
                factoryEntered.countDown()
                releaseFactory.await(15, TimeUnit.SECONDS)
                FakeClientHandle(
                    onStop = { stopLatch.countDown() },
                    onClose = {
                        closeThread.set(Thread.currentThread())
                        closeLatch.countDown()
                    },
                )
            },
        )

        val probeJob = launch(Dispatchers.IO) {
            speaker.inspectStatus(context = null)
        }
        assertTrue("Expected getClient factory to start", factoryEntered.await(5, TimeUnit.SECONDS))

        val shutdownStartMs = System.currentTimeMillis()
        speaker.shutdown()
        val shutdownElapsedMs = System.currentTimeMillis() - shutdownStartMs
        assertEquals("shutdown() must return before getClient unblocks", 1L, releaseFactory.count)
        assertTrue("Expected non-blocking shutdown, took ${shutdownElapsedMs}ms", shutdownElapsedMs < 10_000L)

        releaseFactory.countDown()
        assertTrue("Expected late client stop()", stopLatch.await(5, TimeUnit.SECONDS))
        assertTrue("Expected late client close()", closeLatch.await(5, TimeUnit.SECONDS))
        assertNotEquals(callerThread, closeThread.get())
        probeJob.join()
    }

    @Test
    fun `inspectStatus returns UNAVAILABLE with timeout diagnostic when probe hangs`() = runBlocking {
        val speaker = MlKitTtsSpeaker(
            defaultLocale = Locale.US,
            ioDispatcher = Dispatchers.IO,
            probeTimeoutMs = 100L,
            clientFactory = {
                FakeClientHandle(
                    onGetSupportedVoices = { CompletableDeferred<List<VoiceInfo>>().await() },
                )
            },
        )

        val startMs = System.currentTimeMillis()
        val (status, voices) = speaker.inspectStatus(context = null)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(MlKitAvailability.UNAVAILABLE, status.availability)
        assertTrue(voices.isEmpty())
        assertTrue("Expected timeout detail, got: ${status.detail}", status.detail?.contains("timed out after 100ms") == true)
        assertTrue("Expected prompt timeout, took ${elapsedMs}ms", elapsedMs < 10_000L)
        speaker.shutdown()
    }

    @Test
    fun `warmAvailableVoices returns promptly when getClient hangs`() = runBlocking {
        val releaseFactory = CountDownLatch(1)
        val speaker = MlKitTtsSpeaker(
            defaultLocale = Locale.US,
            ioDispatcher = Dispatchers.IO,
            probeTimeoutMs = 100L,
            clientFactory = {
                releaseFactory.await(15, TimeUnit.SECONDS)
                FakeClientHandle()
            },
        )

        try {
            val startMs = System.currentTimeMillis()
            val voices = speaker.warmAvailableVoices()
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue(voices.isEmpty())
            assertEquals("warmAvailableVoices() must return before hung factory unblocks", 1L, releaseFactory.count)
            assertTrue("Expected prompt timeout, took ${elapsedMs}ms", elapsedMs < 10_000L)
        } finally {
            speaker.shutdown()
            releaseFactory.countDown()
        }
    }

    @Test
    fun `delayed stop finishes before subsequent speakFromChunk starts synthesize`() = runBlocking {
        val voice = VoiceInfo::class.java
            .getDeclaredConstructor(String::class.java, Locale::class.java, VoiceInfo.Gender::class.java, String::class.java)
            .apply { isAccessible = true }
            .newInstance("star01", Locale.US, VoiceInfo.Gender.FEMALE, "")
        val events = Collections.synchronizedList(mutableListOf<String>())
        val stopStarted = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val synthesizeStarted = CountDownLatch(1)

        val speaker = MlKitTtsSpeaker(
            defaultLocale = Locale.US,
            ioDispatcher = Dispatchers.IO,
            probeTimeoutMs = 10_000L,
            clientFactory = {
                FakeClientHandle(
                    onGetSupportedVoices = { listOf(voice) },
                    onCheckStatus = { FeatureStatus.AVAILABLE },
                    onStop = {
                        events += "stop_start"
                        stopStarted.countDown()
                        releaseStop.await(10, TimeUnit.SECONDS)
                        events += "stop_end"
                    },
                    onSynthesizeText = { text, _, _, _ ->
                        flow {
                            events += "synthesize_start:$text"
                            synthesizeStarted.countDown()
                            events += "synthesize_end:$text"
                        }
                    },
                )
            },
        )

        try {
            val (status, _) = speaker.inspectStatus(context = null)
            assertEquals(MlKitAvailability.AVAILABLE, status.availability)

            speaker.stop()
            val speakJob = launch(Dispatchers.IO) {
                speaker.speakFromChunk(
                    text = "Utterance B",
                    preferredVoiceName = voice.name,
                    useCommunicationUsage = false,
                )
            }

            assertTrue("Expected stop() to start", stopStarted.await(5, TimeUnit.SECONDS))
            assertFalse(
                "Expected synthesize() to wait for in-flight stop() to finish",
                synthesizeStarted.await(150, TimeUnit.MILLISECONDS),
            )

            releaseStop.countDown()
            speakJob.join()

            assertEquals(
                listOf(
                    "stop_start",
                    "stop_end",
                    "synthesize_start:Utterance B",
                    "synthesize_end:Utterance B",
                ),
                events.toList(),
            )
        } finally {
            releaseStop.countDown()
            speaker.shutdown()
        }
    }
}
