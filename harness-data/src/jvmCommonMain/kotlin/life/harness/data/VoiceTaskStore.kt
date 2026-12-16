package life.harness.data

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.SecretKey

enum class VoiceKind { NOTE, ASK, OUTLINE, SLIDES, QUESTION }
enum class VoiceState { QUEUED, RUNNING, READY, FAILED, EXPIRED }

class VoiceStoreException(val code: String) : IOException(code)

@ConsistentCopyVisibility
data class VoiceTask internal constructor(
    val id: String,
    val source: String,
    val requestId: String,
    val kind: VoiceKind,
    val sampleRate: Int,
    val createdAt: Long,
    val state: VoiceState = VoiceState.QUEUED,
    val sequence: Long = 1,
    val attempts: Int = 0,
    val leaseUntil: Long = 0,
    val transcript: String? = null,
    val result: String? = null,
    val error: String? = null,
    val parentId: String? = null,
    val question: String? = null,
) {
    // No source IDs, request IDs, text, results or audio in incidental diagnostics.
    override fun toString(): String = "VoiceTask(state=$state, sequence=$sequence)"
}

data class VoiceEvent(val sequence: Long, val state: VoiceState, val time: Long)

/** The worker owns this buffer. Wipe it on every outcome, including cancellation. */
class VoiceLease internal constructor(
    val task: VoiceTask,
    val pcm: ByteArray,
    internal val fence: String,
) : AutoCloseable {
    override fun close() = pcm.fill(0)
}

/**
 * Blocking local work queue. Open a separate store per local account and space.
 * [source] is a trusted, pairing-scoped principal supplied by the phone.
 * All callers must run on an IO dispatcher.
 */
class VoiceTaskStore internal constructor(
    private val disk: VoiceDisk,
    private val clock: () -> Long,
) {
    constructor(
        directory: File,
        key: SecretKey,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(VoiceDisk(directory, key), clock)

    companion object {
        const val LEASE_MS = 60_000L
        const val RETENTION_MS = 86_400_000L
        private const val MAX_ATTEMPTS = 3
        private val failureCodes = setOf(
            "MODEL_MISSING", "MODEL_INVALID", "STORAGE", "INVALID_PCM", "NO_SPEECH",
            "ENGINE", "PERMISSION", "INTERRUPTED", "RECORDER", "BUSY", "TRANSCRIPTION_FAILED",
        )
    }

    fun enqueue(
        source: String,
        requestId: String,
        kind: VoiceKind,
        sampleRate: Int,
        pcm: ByteArray,
    ): VoiceTask {
        validateIds(source, requestId)
        require(kind == VoiceKind.NOTE || kind == VoiceKind.ASK)
        val seconds = if (kind == VoiceKind.NOTE) 20 else 12
        require(sampleRate in 8_000..48_000 && pcm.size in 2..(seconds * sampleRate * 2) && pcm.size % 2 == 0) {
            "Invalid PCM16 length or rate"
        }
        val samples = pcm.copyOf()
        try {
            val fingerprint = sha256(
                ByteBuffer.allocate(8).putInt(kind.ordinal).putInt(sampleRate).array(), samples,
            )
            return transaction { index, now ->
                index.checkAccess(source, requestId)?.let {
                    if (it.digest != fingerprint) throw VoiceStoreException("KEY_CONFLICT")
                    return@transaction it.task
                }
                index.reserveGrant(source)
                val id = index.allocateId(samples.size)
                val task = VoiceTask(id, source, requestId, kind, sampleRate, now)
                val material = disk.putAudio(id, samples)
                index.insert(task, fingerprint, material, samples.size)
            }
        } finally {
            samples.fill(0)
        }
    }

    /** A local action binds to one specific, immutable READY transcript. */
    fun enqueueAction(
        parentId: String,
        requestId: String,
        kind: VoiceKind,
        question: String? = null,
    ): VoiceTask {
        require(kind == VoiceKind.QUESTION || kind == VoiceKind.OUTLINE || kind == VoiceKind.SLIDES)
        if (kind == VoiceKind.QUESTION) require(!question.isNullOrBlank() && question.length <= 1024)
        else require(question == null)
        return transaction { index, now ->
            val parent = index.job(parentId)?.task ?: throw VoiceStoreException("PARENT_UNAVAILABLE")
            if (parent.parentId != null || parent.state != VoiceState.READY || parent.transcript == null) {
                throw VoiceStoreException("PARENT_UNAVAILABLE")
            }
            validateIds(parent.source, requestId)
            val digest = sha256(
                parentId.encodeToByteArray(), kind.name.encodeToByteArray(), byteArrayOf(0),
                question.orEmpty().encodeToByteArray(throwOnInvalidSequence = true),
            )
            index.checkAccess(parent.source, requestId)?.let {
                if (it.digest != digest) throw VoiceStoreException("KEY_CONFLICT")
                return@transaction it.task
            }
            val task = VoiceTask(
                index.allocateId(0), parent.source, requestId, kind, parent.sampleRate, now,
                parentId = parentId, question = question,
            )
            index.insert(task, digest, byteArrayOf(), 0)
        }
    }

    /** A lookup never resurrects an expired, deleted or revoked request. */
    fun find(source: String, requestId: String): VoiceTask? {
        validateIds(source, requestId)
        return transaction { index, _ -> index.checkAccess(source, requestId)?.task }
    }

    fun list(): List<VoiceTask> = transaction { index, _ -> index.jobs.asReversed().map { it.task } }

    fun read(id: String): VoiceTask? = transaction { index, _ -> index.job(id)?.task }

    /** The last 32 transitions are retained, without content. Use read() for a full snapshot. */
    fun events(id: String, after: Long = 0): List<VoiceEvent> = transaction { index, _ ->
        index.job(id)?.events?.filter { it.sequence > after }.orEmpty()
    }

    fun claim(id: String? = null): VoiceLease? {
        var pending: VoiceLease? = null
        try {
            return transaction { index, now ->
                for (record in index.jobs) {
                    val task = record.task
                    if (id != null && task.id != id) continue
                    val stale = task.state == VoiceState.RUNNING && task.leaseUntil <= now
                    if (task.state != VoiceState.QUEUED && !stale) continue
                    val pcm = try {
                        if (task.parentId != null) byteArrayOf() else disk.readAudio(record)
                    } catch (error: VoiceStoreException) {
                        if (error.code != "AUDIO_CORRUPT") throw error
                        // A damaged recording must not starve the rest of the queue.
                        index.change(record, now, VoiceState.EXPIRED) { copy(error = error.code) }
                        continue
                    }
                    val until = deadline(record, now)
                    record.fence = UUID.randomUUID().toString()
                    index.change(record, now, VoiceState.RUNNING) { copy(attempts = attempts + 1, leaseUntil = until) }
                    return@transaction VoiceLease(record.task, pcm, record.fence).also { pending = it }
                }
                null
            }
        } catch (error: Throwable) {
            pending?.close()
            throw error
        }
    }

    private fun deadline(record: VoiceRecord, now: Long): Long =
        if (record.audioBytes == 0) now + LEASE_MS else minOf(now + LEASE_MS, record.task.createdAt + RETENTION_MS)

    fun renew(lease: VoiceLease): Boolean = withLease(lease) { index, record, now ->
        record.task = record.task.copy(leaseUntil = deadline(record, now))
        index.dirty = true
    }

    fun complete(lease: VoiceLease, transcript: String, result: String? = null): Boolean {
        require(transcript.isNotBlank() && transcript.length <= MAX_TEXT && (result?.length ?: 0) <= MAX_RESULT)
        return withLease(lease) { index, record, now ->
            record.task.parentId?.let {
                require(!result.isNullOrBlank())
                require(index.job(it)?.task?.transcript == transcript)
            }
            index.change(record, now, VoiceState.READY) { copy(transcript = transcript, result = result) }
        }
    }

    fun fail(lease: VoiceLease, reason: String): Boolean = withLease(lease) { index, record, now ->
        index.change(record, now, VoiceState.FAILED) {
            copy(error = if (reason in failureCodes) reason else "TRANSCRIPTION_FAILED")
        }
    }

    /** Only an explicit user action should invoke this. Retrying never turns on a microphone. */
    fun retry(id: String): Boolean = transaction { index, now ->
        val record = index.job(id) ?: return@transaction false
        if (record.task.state != VoiceState.FAILED) return@transaction false
        index.change(record, now, VoiceState.QUEUED) { copy(attempts = 0) }
        true
    }

    fun delete(id: String): Boolean = transaction { index, _ ->
        val record = index.job(id) ?: return@transaction false
        val children = index.jobs.filter { it.task.parentId == id }
        for (item in children + record) {
            index.deleted.add(requestKey(item.task.source, item.task.requestId))
            index.remove(item)
        }
        true
    }

    /** Revocation is permanent for this grant. Re-pair under a new local identity. */
    fun revoke(source: String): Int {
        validateIds(source, "revoke")
        return transaction { index, _ ->
            val digest = sha256(source.encodeToByteArray())
            if (digest in index.revoked) return@transaction 0
            index.reserveGrant(source)
            index.revoked.add(digest)
            index.dirty = true
            val matches = index.jobs.filter { it.task.source == source }
            matches.forEach(index::remove)
            matches.size
        }
    }

    /** Call from the maintenance scheduler. Each transaction also enforces the same deadline. */
    fun purgeExpired(): Int = transaction { index, _ -> index.expired }

    private fun withLease(lease: VoiceLease, change: (VoiceIndex, VoiceRecord, Long) -> Unit): Boolean =
        transaction { index, now ->
            val record = index.job(lease.task.id) ?: return@transaction false
            if (record.task.state != VoiceState.RUNNING || record.fence != lease.fence ||
                record.task.sequence != lease.task.sequence || now >= record.task.leaseUntil
            ) return@transaction false
            change(index, record, now)
            true
        }

    private fun <T> transaction(operation: (VoiceIndex, Long) -> T): T = disk.transaction { index ->
        val now = clock()
        require(now in 0..Long.MAX_VALUE - RETENTION_MS)
        for (job in index.jobs) {
            val task = job.task
            if (job.audioBytes > 0 && (now < task.createdAt || now - task.createdAt >= RETENTION_MS)) {
                index.expired++
                index.change(job, now, VoiceState.EXPIRED) { copy(error = "AUDIO_EXPIRED") }
            } else if (task.state == VoiceState.RUNNING && task.leaseUntil <= now && task.attempts >= MAX_ATTEMPTS) {
                index.change(job, now, VoiceState.FAILED) { copy(error = "INTERRUPTED") }
            }
        }
        // Commit maintenance even when the requested operation will be rejected, e.g. a replay.
        if (index.dirty) disk.commit(index)
        operation(index, now)
    }
}

internal class VoiceRecord(
    var task: VoiceTask,
    val digest: String,
    var audioKey: ByteArray,
    var audioBytes: Int,
    var fence: String,
    val events: MutableList<VoiceEvent>,
) {
    fun clearAudio() {
        audioKey.fill(0)
        audioKey = byteArrayOf()
        audioBytes = 0
    }
}

internal class VoiceIndex {
    val jobs = mutableListOf<VoiceRecord>()
    val revoked = mutableSetOf<String>()
    val deleted = mutableSetOf<String>()
    var dirty = false
    var expired = 0

    fun job(id: String) = jobs.firstOrNull { it.task.id == id }

    fun reserveGrant(source: String) {
        val active = jobs.mapTo(mutableSetOf()) { it.task.source }
        if (source !in active && active.size + revoked.size >= MAX_GRANTS) throw VoiceStoreException("CAPACITY")
    }

    fun allocateId(audioBytes: Int): String {
        // Leave room for every live job to become a permanent deletion marker.
        if (jobs.size >= MAX_JOBS || jobs.size + deleted.size >= MAX_MARKERS ||
            jobs.sumOf { it.audioBytes } + audioBytes > MAX_AUDIO_BYTES
        ) throw VoiceStoreException("CAPACITY")
        val id = ByteArray(8).also(voiceRandom::nextBytes).toHexString()
        if (job(id) != null) throw VoiceStoreException("ID_COLLISION")
        return id
    }

    fun insert(task: VoiceTask, digest: String, audioKey: ByteArray, audioBytes: Int): VoiceTask {
        val first = VoiceEvent(task.sequence, task.state, task.createdAt)
        jobs.add(VoiceRecord(task, digest, audioKey, audioBytes, "", mutableListOf(first)))
        dirty = true
        return task
    }

    fun checkAccess(source: String, requestId: String): VoiceRecord? {
        if (sha256(source.encodeToByteArray()) in revoked) throw VoiceStoreException("REVOKED")
        if (requestKey(source, requestId) in deleted) throw VoiceStoreException("DELETED")
        val record = jobs.firstOrNull { it.task.source == source && it.task.requestId == requestId }
        if (record?.task?.state == VoiceState.EXPIRED) throw VoiceStoreException(record.task.error ?: "AUDIO_EXPIRED")
        return record
    }

    fun remove(record: VoiceRecord) {
        record.clearAudio()
        jobs.remove(record)
        dirty = true
    }

    fun change(
        record: VoiceRecord,
        now: Long,
        state: VoiceState,
        mutate: VoiceTask.() -> VoiceTask,
    ) {
        if (state != VoiceState.RUNNING) record.fence = ""
        if (state == VoiceState.READY || state == VoiceState.EXPIRED) record.clearAudio()
        val old = record.task
        record.task = old.copy(state = state, sequence = old.sequence + 1, leaseUntil = 0, error = null).mutate()
        record.events.add(VoiceEvent(record.task.sequence, state, now))
        if (record.events.size > MAX_EVENTS) record.events.removeAt(0)
        dirty = true
    }
}

internal fun sha256(vararg fields: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    fields.forEach(md::update)
    return md.digest().toHexString()
}

private fun requestKey(source: String, requestId: String) =
    sha256(source.encodeToByteArray(), byteArrayOf(0), requestId.encodeToByteArray())

private fun validateIds(source: String, requestId: String) {
    require(listOf(source, requestId).all {
        it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) && it.none(Char::isSurrogate)
    })
}
