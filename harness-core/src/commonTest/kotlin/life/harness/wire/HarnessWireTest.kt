package life.harness.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun assertFrames(expected: List<ByteArray>, actual: List<ByteArray>) {
    assertEquals(expected.size, actual.size)
    expected.indices.forEach { i -> assertContentEquals(expected[i], actual[i], "Fragment $i") }
}

class HarnessWireTest {
    private val sample = golden[4] // Two-part CARD

    @Test
    fun matchesAllEightGoldenVectors() {
        assertEquals(WireKind.entries, golden.map { it.message.kind })
        for (vector in golden) {
            val (message, limit, frames) = Triple(vector.message, vector.limit, vector.frames)
            assertFrames(frames, HarnessWire.encode(message, limit))
            assertEquals(message, HarnessWire.decode(frames.reversed(), message.session, message.sequence, limit))
        }
    }

    @Test
    fun exactSizeLimitAndUtf8SplitAcrossFragments() {
        // 8 bytes of JSON punctuation/key plus 2040 UTF-8 bytes. Payload
        // offset 6 splits the first three-byte character at stride 13.
        val text = "€".repeat(680)
        val message = WireMessage(WireKind.TOOL, UInt.MAX_VALUE, UInt.MAX_VALUE, """{"k":"$text"}""")
        for (limit in listOf(32, 33, 96, 240)) {
            val frames = HarnessWire.encode(message, limit)
            if (limit == 32) assertEquals(171, frames.size)
            assertTrue(frames.all { it.size in 21..limit })
            assertEquals(message, HarnessWire.decode(frames.reversed(), UInt.MAX_VALUE, UInt.MAX_VALUE, limit))
        }
        assertFailsWith<IllegalArgumentException> { HarnessWire.encode(message.copy(json = message.json + " ")) }
    }

    @Test
    fun rejectsInvalidEnvelope() {
        val msg = sample.message
        assertFailsWith<IllegalArgumentException> { HarnessWire.encode(msg.copy(session = 0u)) }
        assertFailsWith<IllegalArgumentException> { HarnessWire.encode(msg.copy(sequence = 0u)) }
        for (limit in listOf(31, 241)) {
            assertFailsWith<IllegalArgumentException> { HarnessWire.encode(msg, limit) }
            assertFailsWith<IllegalArgumentException> { HarnessWire.decode(sample.frames, 81u, 5u, limit) }
        }
        assertFailsWith<IllegalArgumentException> { HarnessWire.encode(golden.first().message, 96) }
        assertFailsWith<IllegalArgumentException> { HarnessWire.decode(sample.frames, 82u, 5u) }
        assertFailsWith<IllegalArgumentException> { HarnessWire.decode(sample.frames, 81u, 6u) }
        assertFailsWith<IllegalArgumentException> { HarnessWire.decode(emptyList(), 81u, 5u) }
        assertFailsWith<IllegalArgumentException> { HarnessWire.decode(List(172) { sample.frames[0] }, 81u, 5u) }
    }

    @Test
    fun rejectsTruncatedMixedOrCorruptedPackets() {
        val (head, tail) = sample.frames
        fun ByteArray.changed(index: Int): ByteArray = copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
        val bad = listOf(
            listOf(head), listOf(tail), listOf(head, head),
            listOf(head.copyOf(20), tail), listOf(head.copyOf(95), tail),
            listOf(head.copyOf(97), tail), listOf(head, tail + 0.toByte()),
            listOf(head, head.changed(20), tail), listOf(head, tail.changed(20)),
            listOf(head, tail.changed(1)), listOf(head, tail.changed(16)),
            listOf(head.copyOf().also { it[1] = 9 }, tail),
            listOf(head.copyOf().also { it[15] = 9 }, tail),
        )
        for (frames in bad) {
            assertFailsWith<IllegalArgumentException> { HarnessWire.decode(frames, 81u, 5u) }
        }
        for (i in head.indices) {
            assertFailsWith<IllegalArgumentException>("Byte $i") {
                HarnessWire.decode(listOf(head.changed(i), tail), 81u, 5u)
            }
        }
    }

    @Test
    fun rejectsMalformedBodiesWithValidChecksums() {
        // Invalid UTF-8, non-object, duplicate field. Independent zlib CRCs.
        for (hex in listOf(
            "0102510000000200000000000100090071284d3a7b226b223a22ff227d",
            "0102510000000200000000000100020029bb4c0d5b5d",
            "01025100000002000000000001000d00eebbaa307b2278223a312c2278223a327d",
        )) {
            assertFailsWith<IllegalArgumentException> { HarnessWire.decode(listOf(hex.hexToByteArray()), 81u, 2u) }
        }
    }

    @Test
    fun boundedJsonMatchesWatchProfile() {
        val json = """{"a_2":{"b":[-1.25E+3,true,false,null,{}]},"x":"\uD834\uDD1E\/\t"}"""
        val msg = sample.message.copy(json = json)
        assertEquals(msg, HarnessWire.decode(HarnessWire.encode(msg), 81u, 5u))
        assertEquals("\uD834\uDD1E/\t", WireJson.parse(json)["x"])
        val tooDeep = """{"a":""" + "[".repeat(12) + "]".repeat(12) + "}"
        val tooManyKeys = (1..49).joinToString(",", "{", "}") { """"$it":0""" }
        for (invalid in listOf(
            "", "[]", "null", "{}x", """{"x":null,"x":true}""", """{"x":[1,]}""", """{"x":1,}""",
            """{"x":01}""", """{"x":NaN}""", """{"x":0e}""", """{"x":-}""", """{"x":1.}""",
            """{"x":"\uD800"}""", """{"x":"\uDC00"}""", """{"x":"\u0000"}""", """{"x":"\x"}""",
            """{"x":"\u123"}""", """{"x y":1}""", """{"\u0078":1}""", """{"":"x"}""",
            "{\"x\":\"\uD800\"}", tooDeep, tooManyKeys,
        )) {
            assertFailsWith<IllegalArgumentException> { HarnessWire.encode(msg.copy(json = invalid)) }
        }
    }

    @Test
    fun duplicatesNeverCompleteTwiceOrExtendDeadline() {
        val (head, tail) = sample.frames
        val receiver = HarnessWire.Assembly(81u, 5u)
        assertNull(receiver.accept(tail, 10L))
        assertNull(receiver.accept(tail, 100L))
        assertEquals(sample.message, receiver.accept(head, 101L))
        assertNull(receiver.accept(head, 102L))
        assertNull(receiver.accept(tail, 103L))
        val idle = HarnessWire.Assembly(81u, 5u)
        assertNull(idle.accept(head, 10L))
        assertNull(idle.accept(head, 15_009L))
        assertFalse(idle.expire(15_009L))
        assertTrue(idle.expire(15_010L))
        assertFailsWith<IllegalArgumentException> { idle.accept(tail, 15_010L) }
    }

    @Test
    fun rejectionAndDisconnectCloseTheReceiver() {
        val (head, tail) = sample.frames
        val receiver = HarnessWire.Assembly(81u, 5u)
        receiver.accept(head, 50L)
        assertFailsWith<IllegalArgumentException> { receiver.accept(tail, 49L) }
        assertFailsWith<IllegalArgumentException> { receiver.accept(tail, 51L) }
        val offline = HarnessWire.Assembly(81u, 5u)
        offline.accept(head, 0)
        offline.discard()
        assertFailsWith<IllegalArgumentException> { offline.accept(tail, 1) }
    }
}
