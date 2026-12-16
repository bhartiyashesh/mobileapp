package life.harness.wire

/** Application message types. Transport ACKs are outside this namespace. */
public enum class WireKind(public val id: Int) {
    HELLO(1), REQUEST(2), RECEIPT(3), STATUS(4), CARD(5), TOOL(6), CANCEL(7), ERROR(8);

    internal companion object {
        fun of(id: Int): WireKind = entries.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Unknown message type")
    }
}

public data class WireMessage(
    val kind: WireKind,
    val session: UInt,
    val sequence: UInt,
    val json: String,
)

/**
 * One AppMessage BYTE_ARRAY tuple per fragment. [DEFAULT_LIMIT] applies to the
 * tuple's *value* only, after negotiating both ends' available buffer sizes.
 * CRC32 detects corruption. It gives no caller or action authorization.
 */
public object HarnessWire {
    public const val KEY: Int = 1
    public const val HEADER: Int = 20
    public const val MAX_BODY: Int = 2048
    public const val HELLO_LIMIT: Int = 32
    public const val DEFAULT_LIMIT: Int = 96
    public const val MAX_LIMIT: Int = 240
    public const val TIMEOUT_MS: Long = 15_000L
    private const val VERSION = 1
    private const val MAX_PARTS = (MAX_BODY + HELLO_LIMIT - HEADER - 1) / (HELLO_LIMIT - HEADER)

    private fun payloadStride(session: UInt, sequence: UInt, limit: Int): Int {
        require(session != 0u && sequence != 0u) { "Zero session or sequence" }
        require(limit in HELLO_LIMIT..MAX_LIMIT) { "Invalid value limit" }
        return limit - HEADER
    }

    /** Supply compact JSON in the intended key order. No reformatting, even for non-ASCII values. */
    public fun encode(message: WireMessage, limit: Int = DEFAULT_LIMIT): List<ByteArray> {
        val stride = payloadStride(message.session, message.sequence, limit)
        require(message.kind != WireKind.HELLO || limit == HELLO_LIMIT) { "HELLO requires 32-byte profile" }
        require(message.json.length in 1..MAX_BODY)
        val body = try {
            message.json.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Invalid Unicode")
        }
        require(body.size <= MAX_BODY) { "Message too large" }
        WireJson.parse(message.json)
        val count = (body.size + stride - 1) / stride
        val checksum = crc32(body)
        return List(count) { part ->
            val from = part * stride
            val to = minOf(body.size, from + stride)
            val frame = ByteArray(HEADER + to - from)
            frame[0] = VERSION.toByte()
            frame[1] = message.kind.id.toByte()
            frame.putLE(2, message.session.toInt(), 4)
            frame.putLE(6, message.sequence.toInt(), 4)
            frame.putLE(10, part, 2)
            frame.putLE(12, count, 2)
            frame.putLE(14, body.size, 2)
            frame.putLE(16, checksum, 4)
            body.copyInto(frame, HEADER, from, to)
        }
    }

    public fun decode(
        frames: List<ByteArray>,
        session: UInt,
        sequence: UInt,
        limit: Int = DEFAULT_LIMIT,
    ): WireMessage {
        require(frames.size in 1..MAX_PARTS)
        val assembly = Assembly(session, sequence, limit)
        var result: WireMessage? = null
        for (frame in frames) {
            val completed = assembly.accept(frame, 0L)
            if (completed != null) result = completed
        }
        return requireNotNull(result) { "Missing fragment" }
    }

    /**
     * Single-consumer receiver for one expected session and sequence. Replace it
     * after completion, expiry, rejection or disconnect. Call [expire] on idle.
     * Supply a monotonic elapsed time in milliseconds from the connection owner.
     * Only a complete, verified message can be returned, and only once.
     */
    public class Assembly(
        private val session: UInt,
        private val sequence: UInt,
        limit: Int = DEFAULT_LIMIT,
    ) {
        private val stride = payloadStride(session, sequence, limit)
        private var closed = false
        private var lastMs: Long? = null
        private var body = ByteArray(0)
        private var present = BooleanArray(0)
        private var kind: WireKind? = null
        private var checksum = 0
        private var received = 0

        public fun expire(nowMs: Long): Boolean {
            val previous = lastMs
            if (previous != null && (nowMs < previous || nowMs - previous >= TIMEOUT_MS)) {
                discard()
            }
            return closed
        }

        public fun discard() {
            body.fill(0)
            closed = true
        }

        public fun accept(frame: ByteArray, nowMs: Long): WireMessage? {
            require(!closed) { "Assembly already closed" }
            try {
                require(nowMs >= 0L && !expire(nowMs)) { "Assembly expired" }
                require(frame.size in (HEADER + 1)..(HEADER + stride)) { "Invalid frame size" }
                require(frame[0].toInt() == VERSION) { "Unsupported version" }
                val incomingKind = WireKind.of(frame[1].toInt())
                require(incomingKind != WireKind.HELLO || stride == HELLO_LIMIT - HEADER)
                require(frame.getLE(2, 4).toUInt() == session) { "Wrong session" }
                require(frame.getLE(6, 4).toUInt() == sequence) { "Wrong sequence" }
                val part = frame.getLE(10, 2)
                val count = frame.getLE(12, 2)
                val length = frame.getLE(14, 2)
                val incomingChecksum = frame.getLE(16, 4)
                require(length in 1..MAX_BODY) { "Invalid message size" }
                require(count == (length + stride - 1) / stride && part < count) { "Bad fragment index" }
                val offset = part * stride
                require(frame.size - HEADER == minOf(stride, length - offset)) { "Invalid fragment size" }

                if (kind == null) {
                    kind = incomingKind
                    checksum = incomingChecksum
                    body = ByteArray(length)
                    present = BooleanArray(count)
                }
                require(kind == incomingKind && checksum == incomingChecksum && body.size == length) {
                    "Mixed fragments"
                }
                if (present[part]) {
                    for (i in HEADER until frame.size) {
                        require(frame[i] == body[offset + i - HEADER]) { "Conflicting duplicate" }
                    }
                    return null // Duplicate traffic must not keep an incomplete assembly alive.
                }
                frame.copyInto(body, offset, HEADER)
                present[part] = true
                lastMs = nowMs
                received++
                if (received < count) return null

                require(crc32(body) == checksum) { "Message checksum mismatch" }
                val json = try {
                    body.decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    throw IllegalArgumentException("Invalid UTF-8")
                }
                WireJson.parse(json)
                return WireMessage(incomingKind, session, sequence, json)
            } catch (invalid: IllegalArgumentException) {
                discard()
                throw invalid
            }
        }
    }

    private fun ByteArray.putLE(offset: Int, value: Int, width: Int) {
        for (i in 0 until width) this[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun ByteArray.getLE(offset: Int, width: Int): Int {
        var value = 0
        for (i in 0 until width) {
            value = value or ((this[offset + i].toInt() and 0xff) shl (8 * i))
        }
        return value
    }

    private fun crc32(data: ByteArray): Int {
        var crc = -1
        for (byte in data) {
            crc = crc xor (byte.toInt() and 0xff)
            repeat(8) {
                val mask = -(crc and 1)
                crc = (crc ushr 1) xor (0xedb88320u.toInt() and mask)
            }
        }
        return crc.inv()
    }
}
