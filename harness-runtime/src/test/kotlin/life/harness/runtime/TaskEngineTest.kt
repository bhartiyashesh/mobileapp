package life.harness.runtime

import kotlinx.coroutines.*
import life.harness.data.*
import life.harness.live.VoiceIntent
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*

class TaskEngineTest {
    private val root = Files.createTempDirectory("lh-engine").toFile()
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private var now = 100_000L
    private fun reopen() = VoiceTaskStore(root, key) { now }
    private val store = reopen()
    private var enabled = true
    private var wakes = 0
    private val pcm = ByteArray(320) { 7 }

    private fun peer(device: String, disk: VoiceTaskStore = store) =
        DurablePeer(disk, "grant", device, { enabled }) {
            assertTrue(reopen().list().isNotEmpty())
            wakes++
        }

    @AfterTest fun clean() { root.deleteRecursively() }

    @Test fun receiptSurvivesRestartAndCannotCrossWatches() = runBlocking {
        val handle = peer("flint").save("1", VoiceIntent.NOTE, 8_000, pcm)
        assertEquals(1, wakes)
        val restored = peer("flint", reopen())
        assertEquals(handle, restored.lookup("1"))
        assertEquals(handle, restored.save("1", VoiceIntent.NOTE, 8_000, pcm))
        assertNull(peer("emery").lookup("1"))
        val other = peer("emery").save("1", VoiceIntent.ASK, 16_000, pcm)
        assertNotEquals(handle, other)
        assertEquals(VoiceKind.ASK, store.read(other)?.kind)
        assertEquals(2, store.list().size)
    }

    @Test fun resumedWorkerCreatesDraftsAndAnswersOnlyFromItsSource() = runBlocking {
        val id = peer("emery").save("abc", VoiceIntent.NOTE, 16_000, pcm)
        val text = "Call the design team tomorrow morning"
        lateinit var buffer: ByteArray
        val engine = TaskEngine(reopen()) { bytes, rate ->
            assertContentEquals(pcm, bytes)
            assertEquals(16_000, rate)
            buffer = bytes
            text
        }
        assertTrue(engine.consume())
        assertTrue(buffer.all { it == 0.toByte() })
        assertEquals(text, reopen().read(id)?.transcript)
        val outline = store.requestAction(id, VoiceKind.OUTLINE)
        assertEquals(outline, reopen().requestAction(id, VoiceKind.OUTLINE))
        val slides = store.requestAction(id, VoiceKind.SLIDES)
        val answer = store.requestAction(id, VoiceKind.QUESTION, "design team")
        val miss = store.requestAction(id, VoiceKind.QUESTION, "volcano")
        val after = TaskEngine(reopen()) { _, _ -> error("No second transcription") }
        repeat(4) { assertTrue(after.consume()) }
        assertFalse(after.consume())
        fun result(child: String) = assertNotNull(reopen().read(child)?.result)
        assertContains(result(outline), text)
        assertContains(result(slides), "\n---\n")
        assertContains(result(answer), "Source · ")
        assertContains(result(miss), "couldn’t find support")
        assertTrue(store.delete(outline))
        assertNotEquals(outline, store.requestAction(id, VoiceKind.OUTLINE))
        assertTrue(store.delete(id))
        assertTrue(reopen().list().isEmpty())
    }

    @Test fun failedRecognitionIsRetryableWithoutAnotherRecording() = runBlocking {
        val id = peer("flint").save("abc", VoiceIntent.ASK, 8_000, pcm)
        val engine = TaskEngine(store) { _, _ -> throw LocalFailure("MODEL_MISSING") }
        assertTrue(engine.consume())
        assertEquals("MODEL_MISSING", reopen().read(id)?.error)
        assertFalse(engine.consume())
        assertTrue(reopen().retry(id))
        assertTrue(TaskEngine(store) { data, _ ->
            assertContentEquals(pcm, data)
            "spoken question"
        }.consume())
        assertEquals(VoiceState.READY, reopen().read(id)?.state)
    }

    @Test fun revokeDuringTranscriptionFencesLateOutputAndNewAudio() = runBlocking {
        val live = peer("flint")
        live.save("abc", VoiceIntent.NOTE, 8_000, pcm)
        val engine = TaskEngine(store) { _, _ ->
            enabled = false
            assertEquals(1, reopen().revoke("grant"))
            "late text"
        }
        assertTrue(engine.consume())
        assertTrue(reopen().list().isEmpty())
        assertFailsWith<IllegalStateException> { live.lookup("abc") }
        enabled = true // stale installer cannot bypass the disk fence
        assertFailsWith<VoiceStoreException> { live.save("new", VoiceIntent.NOTE, 8_000, pcm) }
        Unit
    }

    @Test fun cancelledWorkerReleasesPcmAndCannotPublish() = runBlocking {
        val id = peer("flint").save("123", VoiceIntent.NOTE, 16_000, pcm)
        lateinit var buffer: ByteArray
        val engine = TaskEngine(store) { bytes, _ ->
            buffer = bytes
            throw CancellationException()
        }
        assertFailsWith<CancellationException> { engine.consume() }
        assertTrue(buffer.all { it == 0.toByte() })
        val replacement = TaskEngine(reopen()) { _, _ -> "resumed" }
        assertFalse(replacement.consume())
        now += VoiceTaskStore.LEASE_MS + 1
        assertTrue(replacement.consume())
        assertEquals("resumed", store.read(id)?.transcript)
    }
}
