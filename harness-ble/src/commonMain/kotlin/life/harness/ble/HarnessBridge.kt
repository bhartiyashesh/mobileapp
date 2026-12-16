package life.harness.ble

import io.rebble.libpebblecommon.connection.NativeAudioCompanion
import io.rebble.libpebblecommon.connection.installNativeAudioCompanion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import life.harness.live.LiveSession
import life.harness.live.VoiceIntent
import life.harness.live.VoiceStore
import kotlin.time.TimeSource

private const val APP_UUID = "49b98d22-b8cf-47e9-89e4-069b72cbc715"

/**
 * Install once after opt-in, before launching the watch app. [newSessionId] must
 * use a cryptographic random source. [storeFor] must deny unpaired or revoked
 * owners, and the store must recheck permission inside its durable transaction.
 * Invoke the returned function on opt-out or before any profile change.
 */
public fun installHarnessBridge(
    allowedPbwSha256: String,
    newSessionId: () -> UInt,
    storeFor: (deviceId: String) -> VoiceStore?,
): () -> Unit {
    val enabled = MutableStateFlow(true)
    val uninstall = installNativeAudioCompanion(APP_UUID, allowedPbwSha256) { deviceId ->
        val store = storeFor(deviceId) ?: return@installNativeAudioCompanion null
        val id = newSessionId().takeIf { it != 0u } ?: return@installNativeAudioCompanion null
        val origin = TimeSource.Monotonic.markNow()
        HarnessEndpoint(
            id, store,
            authorized = { enabled.value && storeFor(deviceId) != null },
            now = { origin.elapsedNow().inWholeMilliseconds },
        )
    }
    return {
        enabled.value = false
        uninstall()
    }
}

internal class HarnessEndpoint(
    private val id: UInt,
    store: VoiceStore,
    private val authorized: () -> Boolean,
    private val now: () -> Long,
) : NativeAudioCompanion {
    private val session = LiveSession(id, object : VoiceStore {
        override suspend fun lookup(requestId: String): String? {
            currentCoroutineContext().ensureActive()
            check(authorized())
            return store.lookup(requestId)
        }

        override suspend fun save(requestId: String, intent: VoiceIntent, sampleRate: Int, pcm: ByteArray): String {
            currentCoroutineContext().ensureActive()
            check(authorized())
            return store.save(requestId, intent, sampleRate, pcm)
        }
    })
    private val lock = Mutex()
    private val outgoing = Channel<ByteArray>(16)
    private val reschedule = Channel<Unit>(Channel.CONFLATED)
    private var stream: Channel<ByteArray>? = null

    override fun accepts(frame: ByteArray): Boolean =
        LiveSession.isFrame(frame, id) && authorized()

    // Called only while holding lock. Sending never blocks ingestion or microphone callbacks.
    private fun publish(frames: List<ByteArray>) {
        if (!session.recording) stream?.cancel()
        if (session.closed || frames.any { outgoing.trySend(it).isFailure }) {
            session.close()
            outgoing.close()
        }
        reschedule.trySend(Unit)
    }

    override suspend fun run(incoming: Flow<ByteArray>, send: suspend (ByteArray) -> Boolean) {
        try {
            if (!authorized()) return
            lock.withLock { publish(session.start(now())) }
            coroutineScope {
                val timer = launch {
                    while (true) {
                        val wait = lock.withLock { session.nextTimeoutMs(now()) }
                        if (wait == null) reschedule.receive()
                        else if (withTimeoutOrNull(wait) { reschedule.receive() } == null) {
                            lock.withLock { publish(session.tick(now())) }
                        }
                    }
                }
                val reader = launch {
                    incoming.collect { frame ->
                        lock.withLock {
                            if (!authorized()) session.close()
                            publish(session.receive(frame, now()))
                        }
                    }
                    outgoing.close()
                }
                try {
                    for (frame in outgoing) {
                        if (!authorized() || !send(frame)) break
                    }
                } finally {
                    timer.cancel()
                    reader.cancel()
                }
            }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    session.close()
                    stream?.cancel()
                    outgoing.cancel()
                    reschedule.cancel()
                }
            }
        }
    }

    override suspend fun streamAudio(
        sampleRate: Int,
        pcm: Flow<ByteArray>,
        onReady: suspend () -> Unit,
    ): Boolean = coroutineScope {
        val chunks = Channel<ByteArray>(16, onUndeliveredElement = { it.fill(0) })
        val accepted = lock.withLock {
            if (stream != null || !authorized()) return@withLock false
            val started = session.beginAudio(sampleRate, now())
            if (started) stream = chunks
            reschedule.trySend(Unit)
            started
        }
        if (!accepted) return@coroutineScope false

        // Subscribe to the shared audio stream before reporting readiness.
        val producer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                pcm.collect { chunks.send(it) }
                chunks.close()
            } catch (failure: Throwable) {
                chunks.close(failure)
            }
        }
        var complete = false
        try {
            if (!authorized() || !lock.withLock { session.recording }) return@coroutineScope false
            onReady()
            for (chunk in chunks) {
                val stored = try {
                    lock.withLock { session.appendAudio(chunk, now()) }
                } finally {
                    chunk.fill(0)
                }
                if (!stored) return@coroutineScope false
            }
            currentCoroutineContext().ensureActive()
            lock.withLock {
                currentCoroutineContext().ensureActive()
                if (!authorized() || !session.recording) return@coroutineScope false
                publish(session.endAudio(true, now()))
                complete = true
            }
            true
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        } catch (_: Exception) {
            false
        } finally {
            producer.cancel()
            chunks.cancel()
            withContext(NonCancellable) {
                lock.withLock {
                    stream = null
                    if (!complete) publish(session.endAudio(false, now()))
                }
            }
        }
    }
}
