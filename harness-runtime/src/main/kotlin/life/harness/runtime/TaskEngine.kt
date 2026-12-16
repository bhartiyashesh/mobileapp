package life.harness.runtime

import kotlinx.coroutines.*
import life.harness.core.HarnessCore
import life.harness.data.*
import life.harness.live.*
import java.security.MessageDigest

/** No text or PCM goes into WorkManager data, telemetry, or the watch's status channel. */
internal class TaskEngine(
    private val store: VoiceTaskStore,
    private val transcribe: (ByteArray, Int) -> String,
) {
    suspend fun consume(): Boolean = withContext(Dispatchers.IO) {
        val lease = store.claim() ?: return@withContext false
        lease.use {
            coroutineScope {
                val pulse = launch {
                    while (isActive) {
                        delay(20_000L)
                        if (!store.renew(lease)) break
                    }
                }
                try {
                    val task = lease.task
                    val text: String
                    val result: String?
                    if (task.parentId == null) {
                        text = transcribe(lease.pcm, task.sampleRate).trim()
                        result = null
                    } else {
                        val parent = store.read(requireNotNull(task.parentId))
                        check(parent?.state == VoiceState.READY && parent.source == task.source)
                        text = requireNotNull(parent.transcript)
                        val source = HarnessCore.importTranscript(
                            text, "Voice note", id = requireNotNull(task.parentId),
                        )
                        result = when (task.kind) {
                            VoiceKind.OUTLINE -> HarnessCore.draft(source).markdown(slides = false)
                            VoiceKind.SLIDES -> HarnessCore.draft(source).markdown(slides = true)
                            VoiceKind.QUESTION -> {
                                val answer = HarnessCore.ask(source, requireNotNull(task.question))
                                if (!answer.supported) answer.text else buildString {
                                    appendLine(answer.text)
                                    appendLine()
                                    append("Source · ")
                                    append(answer.refs.joinToString { ref ->
                                        requireNotNull(HarnessCore.resolve(source, ref)).locator
                                    })
                                }
                            }
                            else -> error("Invalid action")
                        }
                    }
                    ensureActive()
                    store.complete(lease, text, result)
                } catch (e: CancellationException) {
                    // Let the lease expire. A stopped worker never publishes late output.
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    store.fail(lease, (e as? LocalFailure)?.code ?: "TRANSCRIPTION_FAILED")
                } finally {
                    pulse.cancel()
                }
            }
        }
        true
    }
}

internal class LocalFailure(val code: String) : Exception(code)

/** One random grant per enable. Reconnecting the same watch retains request identity. */
internal class DurablePeer(
    private val store: VoiceTaskStore,
    private val source: String,
    device: String,
    private val authorized: () -> Boolean,
    private val schedule: () -> Unit,
) : VoiceStore {
    private val prefix = MessageDigest.getInstance("SHA-256").digest(device.encodeToByteArray()).toHexString()
    override suspend fun lookup(requestId: String): String? = withContext(Dispatchers.IO) {
        check(authorized())
        val existing = store.find(source, "$prefix-$requestId")
        check(authorized())
        if (existing?.state == VoiceState.QUEUED) schedule()
        existing?.id
    }

    override suspend fun save(
        requestId: String, intent: VoiceIntent, sampleRate: Int, pcm: ByteArray,
    ): String = withContext(Dispatchers.IO) {
        ensureActive()
        check(authorized())
        val kind = if (intent == VoiceIntent.NOTE) VoiceKind.NOTE else VoiceKind.ASK
        // revoke(source) fences this write under the same store lock as enqueue.
        val job = store.enqueue(source, "$prefix-$requestId", kind, sampleRate, pcm)
        check(authorized())
        schedule()
        job.id
    }
}

/** Reuse a visible draft. After deliberate deletion a new request must have a fresh ID. */
internal fun VoiceTaskStore.requestAction(
    parent: String, kind: VoiceKind, question: String? = null,
): String = synchronized(this) {
    require(question == null || question.length <= 512)
    list().firstOrNull {
        it.parentId == parent && it.kind == kind && it.question == question
    }?.id ?: enqueueAction(parent, java.util.UUID.randomUUID().toString(), kind, question).id
}
