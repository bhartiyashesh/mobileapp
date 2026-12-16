package life.harness.live

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.startCoroutine
import kotlin.test.*
import life.harness.wire.HarnessWire
import life.harness.wire.WireJson
import life.harness.wire.WireKind
import life.harness.wire.WireMessage

class LiveSessionTest {
    private class FakeStore : VoiceStore {
        var lookupFails = false
        var failure: Exception? = null
        var job = "j-1"
        var borrowed: ByteArray? = null
        var saved: ByteArray? = null
        var saves = 0
        var request: String? = null
        var rate: Int? = null
        var intent: VoiceIntent? = null

        override suspend fun lookup(requestId: String): String? {
            check(!lookupFails) { "Revoked" }
            return if (request == requestId) job else null
        }

        override suspend fun save(
            requestId: String, intent: VoiceIntent, sampleRate: Int, pcm: ByteArray,
        ): String {
            borrowed = pcm
            failure?.let { throw it }
            saved = pcm.copyOf()
            saves++
            request = requestId
            rate = sampleRate
            this.intent = intent
            return job
        }
    }

    private class Peer(val session: UInt = 81u, val store: FakeStore = FakeStore()) {
        val phone = LiveSession(session, store)
        var now = 0L
        var sequence = 0u
        var reply = 0u

        fun decode(frames: List<ByteArray>, kind: WireKind): Map<String, Any?> {
            val msg = HarnessWire.decode(frames, session, ++reply, if (kind == WireKind.HELLO) 32 else 96)
            assertEquals(kind, msg.kind)
            return WireJson.parse(msg.json)
        }

        fun frames(body: String, kind: WireKind = WireKind.REQUEST): List<ByteArray> =
            HarnessWire.encode(WireMessage(kind, session, ++sequence, body), if (kind == WireKind.HELLO) 32 else 96)

        suspend fun submit(frames: List<ByteArray>): List<ByteArray> =
            frames.flatMap { phone.receive(it, now) }

        suspend fun hello() {
            assertFalse(phone.beginAudio(16_000, now))
            val boot = decode(phone.start(now), WireKind.HELLO)
            assertEquals("phone", boot["role"])
            assertEquals(listOf("voice-v1"), boot["caps"])
            assertEquals(15_000L, phone.nextTimeoutMs(now))
            val request = frames("""{"caps":["voice-v1"],"role":"watch","limit":96,"lastSeen":0}""", WireKind.HELLO)
            // Duplicate and out-of-order fragments are acceptable within one assembly.
            assertTrue(submit(listOf(request.last()) + request.reversed()).isEmpty())
            assertNull(phone.nextTimeoutMs(now))
            assertFalse(phone.closed)
        }

        suspend fun command(op: String, id: String = "v-$session-1"): List<ByteArray> {
            val packets = if (op == "cancel") frames("""{"requestId":"$id"}""", WireKind.CANCEL)
            else frames("""{"op":"$op","requestId":"$id"}""")
            return submit(packets)
        }

        suspend fun arm(op: String = "note", id: String = "v-$session-1") {
            val response = decode(command(op, id), WireKind.STATUS)
            assertEquals(mapOf("requestId" to id, "state" to "armed"), response)
        }

        fun error(frames: List<ByteArray>, code: String) {
            assertEquals(code, decode(frames, WireKind.ERROR)["code"])
        }

        suspend fun record(op: String = "note") {
            arm(op)
            assertTrue(phone.beginAudio(16_000, now))
            assertTrue(phone.appendAudio(byteArrayOf(3, 4), now))
        }
    }

    // The test backend completes synchronously. No dependency on a platform dispatcher.
    private fun scenario(block: suspend Peer.() -> Unit) {
        var result: Result<Unit>? = null
        block.startCoroutine(Peer(), Continuation(EmptyCoroutineContext) { result = it })
        assertNotNull(result).getOrThrow()
    }

    @Test
    fun finishThenEofAndReplayAcrossConnections() = scenario {
        hello()
        record()
        assertTrue(command("finish").isEmpty())
        assertTrue(command("finish").isEmpty())
        assertEquals(0, store.saves)
        val fragment = byteArrayOf(5, 6)
        assertTrue(phone.appendAudio(fragment, now))
        fragment.fill(0)
        val receipt = decode(phone.endAudio(true, now), WireKind.RECEIPT)
        assertEquals("queued", receipt["state"])
        assertEquals("v-81-1", receipt["requestId"])
        assertEquals("j-1", receipt["job"])
        assertEquals(WireJson.NumberToken("1"), receipt["event"])
        assertEquals(VoiceIntent.NOTE, store.intent)
        assertContentEquals(byteArrayOf(3, 4, 5, 6), store.saved)
        assertTrue(assertNotNull(store.borrowed).all { it == 0.toByte() })
        assertNull(phone.nextTimeoutMs(now))
        assertEquals(receipt, decode(command("finish"), WireKind.RECEIPT))
        phone.close()
        val reconnect = Peer(82u, store)
        reconnect.hello()
        assertEquals(receipt, reconnect.decode(reconnect.command("lookup", "v-81-1"), WireKind.RECEIPT))
        reconnect.error(reconnect.command("note", "v-81-1"), "STALE")
        assertEquals(1, store.saves)
        assertFalse(reconnect.phone.beginAudio(16_000, now))
    }

    @Test
    fun eofAloneNeverCommitsAndLateFinishCannotResurrect() = scenario {
        hello()
        record("ask")
        assertTrue(phone.endAudio(true, now).isEmpty())
        assertFalse(phone.beginAudio(16_000, now))
        assertEquals(0, store.saves)
        assertEquals(1L, phone.nextTimeoutMs(14_999L))
        now = 15_000L
        error(phone.tick(now), "TIMEOUT")
        error(command("finish"), "NOT_FOUND")
        error(command("ask"), "STALE")
        assertEquals(0, store.saves)
    }

    @Test
    fun acceptsBothRatesAndExactDurationButRejectsOversize() = scenario {
        hello()
        arm("ask")
        assertTrue(phone.beginAudio(8_000, now))
        assertTrue(phone.appendAudio(ByteArray(12 * 16_000) { 2 }, now))
        assertTrue(phone.endAudio(true, now).isEmpty())
        decode(command("finish"), WireKind.RECEIPT)
        assertEquals(VoiceIntent.ASK, store.intent)
        assertEquals(8_000, store.rate)
        assertEquals(12 * 16_000, store.saved?.size)
        assertTrue(assertNotNull(store.borrowed).all { it == 0.toByte() })
        arm("note", "v-81-2")
        assertTrue(phone.beginAudio(16_000, now))
        assertTrue(phone.appendAudio(ByteArray(640_000), now))
        assertFalse(phone.appendAudio(ByteArray(2), now))
        error(phone.endAudio(true, now), "INTERRUPTED")
        error(command("finish", "v-81-2"), "NOT_FOUND")
        assertEquals(1, store.saves)
    }

    @Test
    fun rejectsUnarmedUnsupportedEmptyOrTruncatedAudio() = scenario {
        hello()
        assertFalse(phone.beginAudio(16_000, now))
        assertFalse(phone.appendAudio(ByteArray(32), now))
        arm()
        assertFalse(phone.beginAudio(44_100, now))
        error(phone.tick(now), "INTERRUPTED")
        arm(id = "v-81-2")
        assertTrue(phone.beginAudio(16_000, now))
        error(phone.endAudio(true, now), "INTERRUPTED")
        arm(id = "v-81-3")
        assertTrue(phone.beginAudio(8_000, now))
        assertFalse(phone.appendAudio(ByteArray(3), now))
        error(phone.endAudio(true, now), "INTERRUPTED")
        arm(id = "v-81-4")
        error(command("finish", "v-81-4"), "INTERRUPTED")
        assertFalse(phone.beginAudio(16_000, now))
        assertEquals(0, store.saves)
    }

    @Test
    fun anAbortedStreamMustDrainBeforeAnotherClip() = scenario {
        hello()
        record()
        assertTrue(command("note").isEmpty())
        assertFalse(phone.beginAudio(8_000, now))
        error(command("cancel"), "CANCELLED")
        assertFalse(phone.recording)
        assertFalse(phone.appendAudio(ByteArray(640), now))
        error(command("note", "v-81-2"), "BUSY")
        assertTrue(phone.endAudio(true, now).isEmpty())
        error(command("note"), "STALE")
        arm(id = "v-81-3")
        assertTrue(phone.beginAudio(16_000, now))
        assertTrue(phone.appendAudio(ByteArray(640), now))
        assertTrue(command("finish", "v-81-3").isEmpty())
        error(phone.endAudio(false, now), "INTERRUPTED")
        assertEquals(0, store.saves)
    }

    @Test
    fun storageFailureRevocationAndHostCancellationNeverAcknowledge() = scenario {
        hello()
        store.lookupFails = true
        error(command("note"), "UNAVAILABLE")
        assertFalse(phone.beginAudio(16_000, now))
        store.lookupFails = false
        error(command("note"), "STALE")
        arm(id = "v-81-2")
        assertTrue(phone.beginAudio(16_000, now))
        assertTrue(phone.appendAudio(byteArrayOf(3, 4), now))
        store.failure = IllegalStateException("Low storage")
        assertTrue(command("finish", "v-81-2").isEmpty())
        error(phone.endAudio(true, now), "UNAVAILABLE")
        assertTrue(assertNotNull(store.borrowed).all { it == 0.toByte() })
        arm("ask", "v-81-3")
        assertTrue(phone.beginAudio(16_000, now))
        assertTrue(phone.appendAudio(byteArrayOf(7, 8), now))
        assertTrue(phone.endAudio(true, now).isEmpty())
        store.failure = CancellationException("Permission revoked")
        assertFailsWith<CancellationException> { command("finish", "v-81-3") }
        assertTrue(phone.closed)
        assertTrue(assertNotNull(store.borrowed).all { it == 0.toByte() })
        assertEquals(0, store.saves)
    }

    @Test
    fun staleOrMalformedRequestsCannotChooseOwnerOrInjectCommands() = scenario {
        hello()
        error(command("lookup", "v-77-42"), "NOT_FOUND")
        error(command("slides"), "INVALID")
        error(command("note"), "STALE")
        error(command("note", "v-78-1"), "STALE")
        val old = frames("""{"requestId":"v-81-2","op":"note"}""")
        decode(submit(old), WireKind.STATUS)
        assertTrue(submit(old).isEmpty())
        val extra = frames("""{"requestId":"v-81-2","op":"finish","owner":"unsafe"}""")
        assertTrue(submit(extra).isEmpty())
        assertTrue(phone.closed)
        assertFalse(phone.beginAudio(16_000, now))
        assertEquals(0, store.saves)
    }

    @Test
    fun mismatchedHelloAndBadFrameAdmissionFailClosed() = scenario {
        phone.start(now)
        val invalid = frames("""{"role":"watch","limit":96,"lastSeen":0,"caps":["demo-m01"]}""", WireKind.HELLO)
        assertFalse(LiveSession.isFrame(ByteArray(0)))
        val first = invalid.first()
        assertTrue(LiveSession.isFrame(first, 81u))
        assertFalse(LiveSession.isFrame(first, 82u))
        assertFalse(LiveSession.isFrame(first.copyOf(first.size - 1)))
        for (index in listOf(0, 1, 2, 6, 10, 12, 14)) {
            assertFalse(LiveSession.isFrame(first.copyOf().also { it[index] = 99 }, 81u))
        }
        assertTrue(submit(invalid).isEmpty())
        assertTrue(phone.closed)
    }

    @Test
    fun corruptAndExpiredFragmentsNeverArm() = scenario {
        val unauthenticated = Peer()
        unauthenticated.hello()
        val bad = unauthenticated.frames("""{"requestId":"v-81-1","op":"note"}""").single()
        bad[17] = (bad[17].toInt() xor 1).toByte()
        assertTrue(unauthenticated.submit(listOf(bad)).isEmpty())
        assertTrue(unauthenticated.phone.closed)
        hello()
        val long = frames("""{"requestId":"v-81-1","op":"note"}""" + " ".repeat(60))
        assertTrue(phone.receive(long.first(), 1).isEmpty())
        assertTrue(phone.receive(long.first(), 14_999).isEmpty())
        assertEquals(2L, phone.nextTimeoutMs(14_999))
        assertTrue(phone.tick(15_001).isEmpty())
        assertTrue(phone.closed)
        assertFalse(phone.beginAudio(16_000, 15_002))
    }

    @Test
    fun duplicateCancelAndInterleavedRequestsNeverRestartTheMic() = scenario {
        hello()
        error(command("cancel"), "CANCELLED")
        error(command("ask"), "STALE")
        arm(id = "v-81-2")
        error(command("note", "v-81-3"), "BUSY")
        error(command("cancel", "v-81-2"), "CANCELLED")
        error(command("note", "v-81-3"), "STALE")
        assertFalse(phone.beginAudio(16_000, now))
        assertEquals(0, store.saves)
    }

    @Test
    fun invalidJobHandleNeverEscapesOntoTheWire() = scenario {
        hello()
        record()
        store.job = "not an opaque ID"
        assertTrue(phone.endAudio(true, now).isEmpty())
        error(command("finish"), "UNAVAILABLE")
        error(command("lookup"), "UNAVAILABLE")
        assertEquals(1, store.saves)
    }

    @Test
    fun recordingTimeoutAndCloseClearPendingWrites() = scenario {
        hello()
        arm()
        now = 15_000
        error(phone.tick(now), "TIMEOUT")
        assertFalse(phone.beginAudio(16_000, now))
        arm("ask", "v-81-2")
        assertTrue(phone.beginAudio(16_000, now))
        assertEquals(17_000L, phone.nextTimeoutMs(now))
        now += 17_000
        error(phone.tick(now), "TIMEOUT")
        assertTrue(phone.endAudio(true, now).isEmpty())
        arm("note", "v-81-3")
        assertTrue(phone.beginAudio(16_000, now))
        assertEquals(25_000L, phone.nextTimeoutMs(now))
        assertTrue(phone.appendAudio(ByteArray(320), now))
        assertTrue(phone.endAudio(true, now).isEmpty())
        phone.close()
        assertTrue(command("finish", "v-81-3").isEmpty())
        assertNull(phone.nextTimeoutMs(now))
        assertEquals(0, store.saves)
    }
}
