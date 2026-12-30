package com.openchamber.ptt.voice

import com.openchamber.ptt.tts.SttEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MlKitSttClientTest {
    @Test
    fun `resolveSupportedLocale normalizes English variants to US`() {
        assertEquals(Locale.US, MlKitSttClient.resolveSupportedLocale(Locale.UK))
        assertEquals(Locale.US, MlKitSttClient.resolveSupportedLocale(Locale.CANADA))
        assertEquals(Locale.US, MlKitSttClient.resolveSupportedLocale(Locale.ENGLISH))
        assertEquals(Locale.US, MlKitSttClient.resolveSupportedLocale(Locale.US))
    }

    @Test
    fun `resolveSupportedLocale preserves non-English locales`() {
        assertEquals(Locale.FRANCE, MlKitSttClient.resolveSupportedLocale(Locale.FRANCE))
        assertEquals(Locale.JAPAN, MlKitSttClient.resolveSupportedLocale(Locale.JAPAN))
    }

    @Test
    fun `checkAvailability returns UNAVAILABLE with timeout detail and closes client off caller thread when checkStatus hangs`() = runBlocking {
        val callerThread = Thread.currentThread()
        val closedLatch = CountDownLatch(1)
        val closeThread = AtomicReference<Thread?>()
        val client = MlKitSttClient(
            ioDispatcher = Dispatchers.IO,
            checkStatusTimeoutMs = 100L,
            clientFactory = { _, _ -> Any() },
            statusChecker = { CompletableDeferred<Int>().await() },
            clientCloser = {
                closeThread.set(Thread.currentThread())
                closedLatch.countDown()
            },
        )

        val startMs = System.currentTimeMillis()
        val report = client.checkAvailability(SttEngine.MLKIT_GENAI_ADVANCED, context = null, locale = Locale.US)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(MlKitAvailability.UNAVAILABLE, report.availability)
        assertTrue("Expected timeout detail, got: ${report.detail}", report.detail?.contains("timed out after 100ms") == true)
        assertTrue("Expected locale detail, got: ${report.detail}", report.detail?.contains("locale=en-US") == true)
        assertTrue("Expected prompt timeout, took ${elapsedMs}ms", elapsedMs < 10_000L)
        assertTrue("Expected recognizer close on cancellation", closedLatch.await(5, TimeUnit.SECONDS))
        assertNotEquals(callerThread, closeThread.get())
    }

    @Test
    fun `checkAvailability closes late recognizer off caller thread when getClient finishes after timeout`() = runBlocking {
        val callerThread = Thread.currentThread()
        val releaseFactory = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val closeThread = AtomicReference<Thread?>()
        val client = MlKitSttClient(
            ioDispatcher = Dispatchers.IO,
            checkStatusTimeoutMs = 100L,
            clientFactory = { _, _ ->
                releaseFactory.await(15, TimeUnit.SECONDS)
                Any()
            },
            statusChecker = { 1 },
            clientCloser = {
                closeThread.set(Thread.currentThread())
                closedLatch.countDown()
            },
        )

        val report = client.checkAvailability(SttEngine.MLKIT_GENAI_BASIC, context = null, locale = Locale.US)
        assertEquals(MlKitAvailability.UNAVAILABLE, report.availability)
        assertTrue(report.detail?.contains("timed out after 100ms") == true)
        assertEquals("checkAvailability() must return before hung factory unblocks", 1L, releaseFactory.count)

        releaseFactory.countDown()
        assertTrue("Expected late recognizer to be closed after timeout", closedLatch.await(5, TimeUnit.SECONDS))
        assertNotEquals(callerThread, closeThread.get())
    }
}
