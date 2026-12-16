package life.harness.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*

private fun testKey(offset: Int = 0) = SecretKeySpec(ByteArray(32) { (it + offset).toByte() }, "AES")

class VoiceTaskStoreTest {
    private val directory = Files.createTempDirectory("voice-store-test").toFile()
    private var now = 60_000L
    private val sourceId = "local-watch-grant-A"
    private val phrase = "Synthetic meeting content"
    private val samples = "SAMPLE0123456789".repeat(100).encodeToByteArray()
    private fun reopen() = VoiceTaskStore(directory, testKey()) { now }
    private val manifest get() = File(directory, "voice.idx")
    private val audio get() = directory.listFiles().orEmpty().filter { it.extension == "pcmse" }

    @AfterTest fun cleanup() { directory.deleteRecursively() }

    private fun submit(request: String = "req1", source: String = sourceId) =
        reopen().enqueue(source, request, VoiceKind.NOTE, 16_000, samples)

    private fun ready(): VoiceTask {
        val note = submit()
        reopen().claim(note.id)!!.use { assertTrue(reopen().complete(it, phrase)) }
        return reopen().read(note.id)!!
    }

    private fun rejected(code: String, action: () -> Unit) {
        assertEquals(code, assertFailsWith<VoiceStoreException>(block = action).code)
    }

    @Test fun sealedRestartAndReplay() {
        val first = submit()
        assertEquals(first, submit())
        assertEquals(first, reopen().find(sourceId, "req1"))
        assertEquals(1, audio.size)
        rejected("KEY_CONFLICT") {
            reopen().enqueue(sourceId, "req1", VoiceKind.ASK, 16_000, samples)
        }
        rejected("KEY_CONFLICT") {
            reopen().enqueue(sourceId, "req1", VoiceKind.NOTE, 16_000, byteArrayOf(1, 2))
        }
        for (file in directory.listFiles()!!) {
            val text = file.readBytes().decodeToString()
            assertFalse(text.contains("SAMPLE0123456789") || text.contains(sourceId))
        }
        val lease = reopen().claim()!!
        lease.use {
            assertContentEquals(samples, it.pcm)
            assertTrue(reopen().complete(it, phrase, "synthetic-result"))
            assertFalse(reopen().complete(it, phrase))
        }
        assertTrue(lease.pcm.all { it == 0.toByte() })
        assertEquals(0, audio.size)
        assertEquals(VoiceState.READY, submit().state)
        assertEquals(first.id, reopen().list().single().id)
        assertFalse(reopen().retry(first.id))
        assertNull(reopen().claim())
        val saved = reopen().read(first.id)!!
        assertEquals(phrase, saved.transcript)
        assertFalse(saved.toString().contains(phrase))
        val raw = manifest.readBytes().decodeToString()
        assertFalse(phrase in raw || "synthetic-result" in raw)
        assertEquals(listOf(1L, 2L, 3L), reopen().events(first.id).map { it.sequence })
        assertEquals(3L, reopen().events(first.id, 2L).single().sequence)
    }

    @Test fun deletionInvalidatesLeaseAndSurvivesRestart() {
        val first = submit()
        val other = submit(source = "other")
        assertNotEquals(first.id, other.id)
        val lease = reopen().claim(first.id)!!
        assertTrue(reopen().delete(first.id))
        assertFalse(reopen().delete(first.id))
        assertFalse(reopen().complete(lease, phrase))
        assertFalse(reopen().renew(lease))
        assertFalse(reopen().fail(lease, "INVALID_PCM"))
        assertFalse(reopen().retry(first.id))
        assertNull(reopen().read(first.id))
        assertEquals(other, reopen().list().single())
        assertEquals(1, audio.size)
        rejected("DELETED") { submit() }
        rejected("DELETED") { reopen().find(sourceId, "req1") }
    }

    @Test fun leaseExpiryRecoveryAndRenewalFenceOldWorker() {
        val task = submit()
        val old = reopen().claim()!!
        now += 20_000
        assertTrue(reopen().renew(old))
        now += 40_000
        assertNull(reopen().claim())
        now += 20_000
        assertFalse(reopen().complete(old, phrase))
        val current = reopen().claim(task.id)!!
        assertFalse(reopen().renew(old))
        assertFalse(reopen().fail(old, "MODEL_MISSING"))
        assertEquals(2, current.task.attempts)
        assertTrue(reopen().fail(current, "private failure details"))
        val failed = reopen().read(task.id)!!
        assertEquals("TRANSCRIPTION_FAILED", failed.error)
        assertNull(reopen().claim())
        assertTrue(reopen().retry(task.id))
        assertFalse(reopen().retry(task.id))
        reopen().claim()!!.use { assertTrue(reopen().complete(it, phrase)) }
        assertEquals((1L..7L).toList(), reopen().events(task.id).map { it.sequence })
    }

    @Test fun crashBudgetRequiresExplicitRetry() {
        val task = submit()
        repeat(3) {
            reopen().claim()!!.close()
            now += VoiceTaskStore.LEASE_MS
        }
        assertNull(reopen().claim())
        assertEquals("INTERRUPTED", reopen().read(task.id)!!.error)
        assertTrue(reopen().retry(task.id))
        assertNotNull(reopen().claim())
    }

    @Test fun hardDeadlinePurgesRecordingDuringLease() {
        val first = submit()
        now += VoiceTaskStore.RETENTION_MS - 5_000
        val lease = reopen().claim()!!
        assertEquals(now + 5_000, lease.task.leaseUntil)
        now += 5_000
        assertEquals(1, reopen().purgeExpired())
        assertEquals(0, reopen().purgeExpired())
        rejected("AUDIO_EXPIRED") { submit() }
        assertEquals(VoiceState.EXPIRED, reopen().read(first.id)!!.state)
        assertFalse(reopen().retry(first.id))
        assertFalse(reopen().complete(lease, phrase))
        assertTrue(audio.isEmpty())
    }

    @Test fun queueCanPersistAndCascadeDerivedActions() {
        val parent = ready()
        val store = reopen()
        val outline = store.enqueueAction(parent.id, "r2", VoiceKind.OUTLINE)
        assertEquals(outline, reopen().enqueueAction(parent.id, "r2", VoiceKind.OUTLINE))
        rejected("KEY_CONFLICT") { store.enqueueAction(parent.id, "r2", VoiceKind.SLIDES) }
        val question = store.enqueueAction(parent.id, "r3", VoiceKind.QUESTION, "Whose action?")
        rejected("KEY_CONFLICT") { store.enqueueAction(parent.id, "r3", VoiceKind.QUESTION, "Other?") }
        now += 2 * VoiceTaskStore.RETENTION_MS
        val markdown = "森".repeat(32_768)
        reopen().claim(outline.id)!!.use { lease ->
            assertTrue(lease.pcm.isEmpty())
            assertEquals(parent.id, lease.task.parentId)
            assertFailsWith<IllegalArgumentException> { store.complete(lease, "altered", markdown) }
            assertTrue(reopen().complete(lease, phrase, markdown))
        }
        assertEquals(markdown, reopen().read(outline.id)!!.result)
        rejected("PARENT_UNAVAILABLE") { store.enqueueAction(outline.id, "r4", VoiceKind.SLIDES) }
        val running = reopen().claim(question.id)!!
        assertEquals("Whose action?", running.task.question)
        assertTrue(store.delete(parent.id))
        assertFalse(reopen().complete(running, phrase, "answer"))
        assertTrue(reopen().list().isEmpty())
        for (id in listOf("req1", "r2", "r3")) rejected("DELETED") { submit(id) }
    }

    @Test fun revokeDropsPendingAndReadyJobsAndDeniesTheGrant() {
        val parent = ready()
        reopen().enqueueAction(parent.id, "r2", VoiceKind.SLIDES)
        val lease = reopen().claim()!!
        submit("r3")
        assertEquals(3, reopen().revoke(sourceId))
        assertEquals(0, reopen().revoke(sourceId))
        assertFalse(reopen().complete(lease, phrase, "slide"))
        assertTrue(audio.isEmpty())
        assertTrue(reopen().list().isEmpty())
        rejected("REVOKED") { reopen().find(sourceId, "req1") }
        rejected("REVOKED") { submit("new-request") }
        assertEquals(VoiceState.QUEUED, submit(source = "new-grant").state)
    }

    @Test fun tamperAndWrongKeyAreNeverTreatedAsAnEmptyStore() {
        val first = submit()
        val original = manifest.readBytes()
        rejected("AUTHENTICATION") { VoiceTaskStore(directory, testKey(1)) { now }.list() }
        assertContentEquals(original, manifest.readBytes())
        manifest.writeBytes(original.copyOf().apply { this[3] = 2 })
        rejected("VERSION") { submit() }
        manifest.writeBytes(original.copyOf().apply { this[lastIndex]++ })
        rejected("AUTHENTICATION") { reopen().list() }
        manifest.writeBytes(original)
        assertEquals(first, reopen().list().single())
        val recording = audio.single()
        recording.writeBytes(recording.readBytes().apply { this[lastIndex]++ })
        val next = submit("next")
        assertEquals(next.id, reopen().claim()!!.use { lease ->
            assertTrue(reopen().complete(lease, phrase))
            lease.task.id
        })
        assertEquals("AUDIO_CORRUPT", reopen().read(first.id)!!.error)
        rejected("AUDIO_CORRUPT") { reopen().find(sourceId, "req1") }
        assertTrue(reopen().delete(first.id))
        assertTrue(audio.isEmpty())
    }

    @Test fun onlyOneConcurrentClaimAndOneIdempotentReceipt() {
        val pool = Executors.newFixedThreadPool(6)
        try {
            val ids = List(12) { pool.submit<String> { submit().id } }.map { it.get() }
            assertEquals(1, ids.distinct().size)
            val claims = List(12) { pool.submit<VoiceLease?> { reopen().claim() } }.mapNotNull { it.get() }
            assertEquals(1, claims.size)
            assertEquals(1, audio.size)
            assertTrue(reopen().complete(claims.single(), phrase))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun validatesInputBeforePublishingAnyJob() {
        val store = reopen()
        for (pcm in listOf(byteArrayOf(), byteArrayOf(1), ByteArray(384_002))) {
            assertFailsWith<IllegalArgumentException> { store.enqueue(sourceId, "x", VoiceKind.ASK, 16_000, pcm) }
        }
        assertFailsWith<IllegalArgumentException> { store.enqueue(sourceId, "x", VoiceKind.NOTE, 7_999, samples) }
        assertFailsWith<IllegalArgumentException> { store.enqueue(sourceId, "x", VoiceKind.SLIDES, 16_000, samples) }
        assertTrue(store.list().isEmpty())
        val pending = submit()
        rejected("PARENT_UNAVAILABLE") { store.enqueueAction(pending.id, "a", VoiceKind.SLIDES) }
        assertFailsWith<IllegalArgumentException> { store.enqueueAction(pending.id, "a", VoiceKind.QUESTION) }
    }

    @Test fun noReceiptAfterSyncFailureAndNoDuplicateAfterUncertainCommit() {
        for (point in listOf(1, 2)) {
            var writes = 0
            val fault = VoiceDisk(directory, testKey()) { if (++writes == point) throw IOException() }
            rejected("STORAGE") { VoiceTaskStore(fault) { now }.enqueue(sourceId, "id", VoiceKind.NOTE, 16_000, samples) }
            assertEquals(point - 1, reopen().list().size)
            assertEquals(point - 1, audio.size)
        }
        val prior = reopen().list().single()
        assertEquals(prior, submit("id"))
    }

    @Test fun queueCapacityLeavesSpaceForDeletion() {
        val parent = ready()
        repeat(MAX_JOBS - 1) { reopen().enqueueAction(parent.id, "step-$it", VoiceKind.SLIDES) }
        rejected("CAPACITY") { submit("extra") }
        assertTrue(reopen().delete(parent.id))
        assertTrue(reopen().list().isEmpty())
        rejected("DELETED") { submit("step-2") }
        assertNotNull(submit("extra"))
    }

    @Test fun separateJvmDiesWithActiveLeaseAndLaterWorkerReclaimsOnce() {
        val classes = listOf(CrashWriter::class.java, VoiceTaskStore::class.java, Unit::class.java)
        val path = classes.map { File(requireNotNull(it.protectionDomain).codeSource.location.toURI()).path }
            .distinct().joinToString(File.pathSeparator)
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-cp", path,
            CrashWriter::class.java.name, directory.path, now.toString(),
        ).inheritIO().start()
        assertTrue(process.waitFor(20, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        val job = reopen().list().single()
        assertEquals(VoiceState.RUNNING, job.state)
        assertNull(reopen().claim())
        now += VoiceTaskStore.LEASE_MS
        reopen().claim()!!.use {
            assertEquals(job.id, it.task.id)
            assertTrue(reopen().complete(it, phrase))
        }
        assertNull(reopen().claim())
        assertTrue(audio.isEmpty())
    }
}

/** Only launched as a short-lived isolated fixture process by the restart test. */
private object CrashWriter {
    @JvmStatic fun main(args: Array<String>) {
        val store = VoiceTaskStore(File(args[0]), testKey()) { args[1].toLong() }
        store.enqueue("synthetic", "req", VoiceKind.NOTE, 16_000, byteArrayOf(1, 2))
        checkNotNull(store.claim())
        Runtime.getRuntime().halt(0)
    }
}
