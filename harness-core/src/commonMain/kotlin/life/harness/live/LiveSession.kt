package life.harness.live

import kotlin.coroutines.cancellation.CancellationException
import life.harness.wire.HarnessWire
import life.harness.wire.WireJson
import life.harness.wire.WireKind
import life.harness.wire.WireMessage

/**
 * Voice-v1 foreground session. Serialize every call, including close and PCM delivery.
 * Use a fresh unpredictable nonzero [sessionId] per trusted companion connection, a
 * monotonic millisecond clock, and a separate store scope for each paired source.
 * The session is not an authenticator. The owning adapter checks identity and grants.
 *
 * Return frames go to AppMessage key 1 in order. ACKs for individual transactions
 * belong to the adapter. Only a completed store commit can produce a RECEIPT here.
 */
public class LiveSession(private val sessionId: UInt, private val store: VoiceStore) {
    init { require(sessionId != 0u) }

    private enum class Phase { NEW, HELLO, IDLE, CLOSED }
    private var phase = Phase.NEW
    private var sent = 0u
    private var expected = 1u
    private var highWater = 0u
    private var partial: HarnessWire.Assembly? = null
    private var partialSince = 0L
    private var helloSince = 0L
    private var lastTime = 0L
    private var clip: Clip? = null
    // A cancelled stream can still be draining. Never let a late PCM callback
    // or EOF from it attach to a subsequent request.
    private var streamOpen = false
    public val closed: Boolean get() = phase == Phase.CLOSED
    public val recording: Boolean get() = streamOpen && clip?.invalid == false

    public fun start(nowMs: Long): List<ByteArray> {
        check(phase == Phase.NEW)
        require(nowMs >= 0)
        phase = Phase.HELLO
        helloSince = nowMs
        lastTime = nowMs
        return send(WireKind.HELLO, PHONE_HELLO)
    }

    public fun close() {
        phase = Phase.CLOSED
        partial?.discard()
        partial = null
        clearClip()
        streamOpen = false
    }

    /** Remaining delay for the sole idle timer. Null means no wakeup needed. */
    public fun nextTimeoutMs(nowMs: Long): Long? {
        if (closed || phase == Phase.NEW) return null
        if (nowMs < lastTime) return 0
        var delay = Long.MAX_VALUE
        if (phase == Phase.HELLO) delay = TIMEOUT - (nowMs - helloSince)
        if (partial != null) delay = minOf(delay, TIMEOUT - (nowMs - partialSince))
        clip?.let { delay = minOf(delay, it.remaining(nowMs)) }
        return if (delay == Long.MAX_VALUE) null else maxOf(0L, delay)
    }

    public fun tick(nowMs: Long): List<ByteArray> {
        if (!advance(nowMs)) return emptyList()
        val current = clip ?: return emptyList()
        if (current.remaining(nowMs) > 0) return emptyList()
        return abort(if (current.invalid) "INTERRUPTED" else "TIMEOUT")
    }

    private fun advance(nowMs: Long): Boolean {
        if (closed || phase == Phase.NEW) return false
        if (nowMs < lastTime ||
            (phase == Phase.HELLO && nowMs - helloSince >= TIMEOUT) ||
            (partial != null && nowMs - partialSince >= TIMEOUT)
        ) {
            close()
            return false
        }
        lastTime = nowMs
        return true
    }

    public suspend fun receive(frame: ByteArray, nowMs: Long): List<ByteArray> {
        if (!advance(nowMs) || !isFrame(frame, sessionId)) return emptyList()
        val sequence = frame.uint(6)
        if (sequence < expected) return emptyList() // Retransmitted completed fragment.
        if (sequence != expected || expected == UInt.MAX_VALUE) {
            close()
            return emptyList()
        }
        val assembly = partial ?: HarnessWire.Assembly(
            sessionId, expected, if (phase == Phase.HELLO) HarnessWire.HELLO_LIMIT else HarnessWire.DEFAULT_LIMIT,
        ).also {
            partial = it
            partialSince = nowMs
        }
        val message = try {
            assembly.accept(frame, nowMs) ?: return emptyList()
        } catch (_: IllegalArgumentException) {
            close()
            return emptyList()
        }
        partial = null
        assembly.discard()
        expected++
        val fields = WireJson.parse(message.json)
        if (phase == Phase.HELLO) {
            if (message.kind == WireKind.HELLO && fields == WATCH_HELLO) phase = Phase.IDLE else close()
            return emptyList()
        }

        val id = fields["requestId"] as? String
        val parts = id?.let { REQUEST_ID.matchEntire(it) }
        val origin = parts?.groupValues?.get(1)?.toUIntOrNull()
        val counter = parts?.groupValues?.get(2)?.toUIntOrNull()
        if (id == null || origin == null || counter == null) {
            close()
            return emptyList()
        }
        val op = when {
            message.kind == WireKind.CANCEL && fields.size == 1 -> "cancel"
            message.kind == WireKind.REQUEST && fields.size == 2 -> fields["op"] as? String
            else -> null
        }
        if (op == null || (op == "cancel" && message.kind != WireKind.CANCEL)) {
            close()
            return emptyList()
        }

        // Consume the one-use counter before crossing the store boundary. In
        // particular, a rejected request must not reopen the mic if a grant
        // appears later. Committed IDs may still reconcile to the old receipt.
        val fresh = origin == sessionId && counter > highWater
        if (fresh && op != "lookup") highWater = counter
        val current = clip
        if (current != null) {
            if (current.remaining(nowMs) <= 0) return tick(nowMs)
            if (id != current.id) return error(id, "BUSY")
            return when (op) {
                "cancel" -> abort("CANCELLED")
                "finish" -> {
                    if (!current.started) return abort("INTERRUPTED")
                    if (!current.finished) {
                        current.finished = true
                        current.awaitOtherHalf(nowMs)
                    }
                    commitIfComplete(current)
                }
                // A repeated intent must never emit another armed message.
                current.op -> emptyList()
                else -> abort("INVALID")
            }
        }

        if (op == "cancel") return error(id, "CANCELLED")
        if (op != "lookup" && op != "ask" && op != "note" && op != "finish") return error(id, "INVALID")
        if (op != "lookup" && origin != sessionId) return error(id, "STALE")
        val prior = try {
            store.lookup(id)
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (_: Exception) {
            return error(id, "UNAVAILABLE")
        }
        if (prior != null) return receipt(id, prior)
        if (op == "lookup" || op == "finish") return error(id, "NOT_FOUND")
        if (!fresh) return error(id, "STALE")
        if (streamOpen) return error(id, "BUSY")
        clip = Clip(id, op, nowMs)
        return send(WireKind.STATUS, """{"requestId":"$id","state":"armed"}""")
    }

    /** Allocate the bounded writer before the adapter calls onReady. */
    public fun beginAudio(sampleRate: Int, nowMs: Long): Boolean {
        if (!advance(nowMs) || streamOpen) return false
        val current = clip ?: return false
        if (current.started || current.remaining(nowMs) <= 0) return false
        if (sampleRate != 8_000 && sampleRate != 16_000) {
            current.invalid = true
            return false
        }
        current.begin(sampleRate, nowMs)
        streamOpen = true
        return true
    }

    /** A false result tells the adapter to stop the transfer and call endAudio(false). */
    public fun appendAudio(pcm: ByteArray, nowMs: Long): Boolean {
        if (!advance(nowMs) || !recording) return false
        val current = clip ?: return false
        if (current.remaining(nowMs) <= 0 || !current.append(pcm)) {
            current.wipe()
            current.invalid = true
            return false
        }
        return true
    }

    /** Call once per accepted stream. Cancellation, missing frames or decode errors mean false. */
    public suspend fun endAudio(complete: Boolean, nowMs: Long): List<ByteArray> {
        if (!advance(nowMs) || !streamOpen) return emptyList()
        streamOpen = false
        val current = clip ?: return emptyList()
        if (current.remaining(nowMs) <= 0) return tick(nowMs)
        if (!complete || current.size == 0) return abort("INTERRUPTED")
        current.eof = true
        current.awaitOtherHalf(nowMs)
        return commitIfComplete(current)
    }

    private suspend fun commitIfComplete(current: Clip): List<ByteArray> {
        if (!current.finished || !current.eof) return emptyList()
        val payload = current.takeBytes()
        clearClip()
        return try {
            receipt(current.id, store.save(current.id, current.intent, current.rate, payload))
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (_: Exception) {
            error(current.id, "UNAVAILABLE")
        } finally {
            payload.fill(0)
        }
    }

    private fun receipt(id: String, job: String): List<ByteArray> {
        if (!JOB_ID.matches(job)) return error(id, "UNAVAILABLE")
        return send(WireKind.RECEIPT, """{"requestId":"$id","job":"$job","event":1,"state":"queued"}""")
    }

    private fun clearClip() {
        clip?.wipe()
        clip = null
    }

    private fun abort(code: String): List<ByteArray> {
        val id = clip?.id ?: return emptyList()
        clearClip()
        return error(id, code)
    }

    private fun error(id: String, code: String): List<ByteArray> =
        send(WireKind.ERROR, """{"requestId":"$id","code":"$code"}""")

    private fun send(kind: WireKind, body: String): List<ByteArray> {
        if (closed || sent == UInt.MAX_VALUE) {
            close()
            return emptyList()
        }
        val limit = if (kind == WireKind.HELLO) HarnessWire.HELLO_LIMIT else HarnessWire.DEFAULT_LIMIT
        return HarnessWire.encode(WireMessage(kind, sessionId, ++sent, body), limit)
    }

    private class Clip(val id: String, val op: String, private var since: Long) {
        val intent = if (op == "note") VoiceIntent.NOTE else VoiceIntent.ASK
        private val seconds = if (intent == VoiceIntent.NOTE) 20 else 12
        private var window = TIMEOUT
        private var data = ByteArray(0)
        var rate = 0
            private set
        var size = 0
            private set
        val started: Boolean get() = rate != 0
        var invalid = false
        var eof = false
        var finished = false

        fun remaining(now: Long): Long = if (invalid) 0L else window - (now - since)

        fun begin(sampleRate: Int, now: Long) {
            rate = sampleRate
            since = now
            window = seconds * 1_000L + 5_000L
            data = ByteArray(rate * 2 * seconds)
        }

        fun awaitOtherHalf(now: Long) {
            since = now
            window = TIMEOUT
        }

        fun append(pcm: ByteArray): Boolean {
            if (pcm.isEmpty() || pcm.size % 2 != 0 || pcm.size > data.size - size) return false
            pcm.copyInto(data, size)
            size += pcm.size
            return true
        }

        fun takeBytes(): ByteArray =
            if (data.size == size) data.also { data = ByteArray(0) } else data.copyOf(size)

        fun wipe() {
            data.fill(0)
            data = ByteArray(0)
            size = 0
        }
    }

    public companion object {
        private const val TIMEOUT = HarnessWire.TIMEOUT_MS
        private const val PHONE_HELLO = """{"role":"phone","limit":96,"lastSeen":0,"caps":["voice-v1"]}"""
        private val WATCH_HELLO = WireJson.parse(PHONE_HELLO.replace("phone", "watch"))
        private val REQUEST_ID = Regex("v-([1-9][0-9]{0,9})-([1-9][0-9]{0,9})")
        private val JOB_ID = Regex("[a-zA-Z0-9_-]{1,48}")

        /**
         * Cheap structural filter for admission to the adapter's bounded transport queue.
         * Does not advance any state. A positive result is never a business receipt.
         */
        public fun isFrame(frame: ByteArray, sessionId: UInt? = null): Boolean {
            val header = HarnessWire.HEADER
            if (frame.size !in (header + 1)..HarnessWire.DEFAULT_LIMIT || frame[0].toInt() != 1) return false
            val session = frame.uint(2)
            if (session == 0u || (sessionId != null && session != sessionId)) return false
            val seq = frame.uint(6)
            val limit = when (frame[1].toInt()) {
                WireKind.HELLO.id -> if (seq == 1u) HarnessWire.HELLO_LIMIT else return false
                WireKind.REQUEST.id, WireKind.CANCEL.id ->
                    if (seq > 1u) HarnessWire.DEFAULT_LIMIT else return false
                else -> return false
            }
            val stride = limit - header
            val part = frame.short(10)
            val count = frame.short(12)
            val size = frame.short(14)
            return size in 1..256 && count == (size + stride - 1) / stride &&
                part < count && frame.size - header == minOf(stride, size - part * stride)
        }

        private fun ByteArray.short(at: Int): Int =
            (this[at].toInt() and 255) or ((this[at + 1].toInt() and 255) shl 8)

        private fun ByteArray.uint(at: Int): UInt =
            short(at).toUInt() or (short(at + 2).toUInt() shl 16)
    }
}
