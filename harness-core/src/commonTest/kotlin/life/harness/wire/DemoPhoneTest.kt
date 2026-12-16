package life.harness.wire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private const val WATCH_APP = "49b98d22-b8cf-47e9-89e4-069b72cbc715"

/**
 * Test-only peer for the watch's one-request demo. No Bluetooth, storage or
 * provider calls. The fixture binding exists only after both HELLOs.
 */
private class DemoPhone(private val session: UInt, watchApp: String, enabled: Boolean = false) {
    init {
        require(enabled && watchApp == WATCH_APP && session != 0u)
    }

    private enum class Phase { START, HELLO, REQUEST, DONE }
    private var phase = Phase.START

    fun start(): List<ByteArray> {
        require(phase == Phase.START)
        phase = Phase.HELLO
        val hello = """{"role":"phone","limit":96,"lastSeen":0,"caps":["demo-m01"]}"""
        return HarnessWire.encode(WireMessage(WireKind.HELLO, session, 1u, hello), HarnessWire.HELLO_LIMIT)
    }

    fun confirm(frames: List<ByteArray>) {
        require(phase == Phase.HELLO)
        val reply = HarnessWire.decode(frames, session, 1u, HarnessWire.HELLO_LIMIT)
        require(reply.kind == WireKind.HELLO)
        val expected = """{"role":"watch","limit":96,"lastSeen":0,"caps":["demo-m01"]}"""
        require(WireJson.parse(reply.json) == WireJson.parse(expected))
        phase = Phase.REQUEST
    }

    fun request(frames: List<ByteArray>): List<List<ByteArray>> {
        require(phase == Phase.REQUEST)
        val request = HarnessWire.decode(frames, session, 2u)
        require(request.kind == WireKind.REQUEST && request.json.encodeToByteArray().size <= 256)
        val fields = WireJson.parse(request.json)
        require(fields.keys == setOf("requestId", "op", "source"))
        val id = fields["requestId"]
        require(id is String && Regex("watch-A-[1-9][0-9]{0,9}").matches(id))
        phase = Phase.DONE
        if (fields["op"] != "slides" || fields["source"] != "e7") {
            val error = """{"requestId":"$id","code":"INPUT_REQUIRED"}"""
            return listOf(HarnessWire.encode(WireMessage(WireKind.ERROR, session, 2u, error)))
        }
        // One synthetic m01 job per fixture session. Never resolve e7 outside this test.
        val queued = """{"requestId":"$id","job":"j2","event":1,"state":"queued"}"""
        val ready = """{"job":"j2","event":2,"state":"ready","label":"Draft ready"}"""
        return listOf(
            HarnessWire.encode(WireMessage(WireKind.RECEIPT, session, 2u, queued)),
            HarnessWire.encode(WireMessage(WireKind.STATUS, session, 3u, ready)),
        )
    }
}

class DemoPhoneTest {
    private val watchHello = exchange[1]
    private val watchRequest = exchange[2]
    private fun peer() = DemoPhone(81u, WATCH_APP, enabled = true)

    @Test
    fun exchangesWatchFramesOnce() {
        val phone = peer()
        assertFrames(exchange[0].frames, phone.start())
        phone.confirm(watchHello.frames)
        val responses = phone.request(watchRequest.frames)
        assertEquals(2, responses.size)
        assertFrames(exchange[3].frames, responses[0])
        assertFrames(exchange[4].frames, responses[1])
        assertFailsWith<IllegalArgumentException> { phone.request(watchRequest.frames) }
    }

    @Test
    fun requiresOptInAppSessionAndCapability() {
        assertFailsWith<IllegalArgumentException> { DemoPhone(81u, WATCH_APP) }
        assertFailsWith<IllegalArgumentException> { DemoPhone(81u, "other", enabled = true) }
        val phone = peer()
        phone.start()
        assertFailsWith<IllegalArgumentException> { phone.request(watchRequest.frames) }
        for (invalid in listOf(
            watchHello.message.copy(session = 82u),
            watchHello.message.copy(json = watchHello.message.json.replace("demo-m01", "cards")),
            watchHello.message.copy(json = watchHello.message.json.replace("96", "240")),
            watchHello.message.copy(json = watchHello.message.json.replace("watch", "phone")),
        )) {
            assertFailsWith<IllegalArgumentException> { phone.confirm(HarnessWire.encode(invalid, 32)) }
        }
        assertFailsWith<IllegalArgumentException> { phone.request(watchRequest.frames) }
    }

    @Test
    fun handlesReorderedFieldsAndPersistedRequestId() {
        val phone = peer()
        phone.start()
        phone.confirm(watchHello.frames)
        val json = """{"op":"slides","source":"e7","requestId":"watch-A-381"}"""
        val responses = phone.request(HarnessWire.encode(watchRequest.message.copy(json = json)))
        val queued = HarnessWire.decode(responses.first(), 81u, 2u)
        assertEquals("watch-A-381", WireJson.parse(queued.json)["requestId"])
    }

    @Test
    fun rejectsExtraActionsAndRequiresSelectionForUnknownSources() {
        val phone = peer()
        phone.start()
        phone.confirm(watchHello.frames)
        val extra = """{"requestId":"watch-A-1","op":"slides","source":"e7","publish":true}"""
        assertFailsWith<IllegalArgumentException> {
            phone.request(HarnessWire.encode(watchRequest.message.copy(json = extra)))
        }
        val unknown = watchRequest.message.json.replace("e7", "e8")
        val result = phone.request(HarnessWire.encode(watchRequest.message.copy(json = unknown)))
        val error = HarnessWire.decode(result.single(), 81u, 2u)
        assertEquals(WireKind.ERROR, error.kind)
        assertEquals("""{"requestId":"watch-A-1","code":"INPUT_REQUIRED"}""", error.json)
    }
}
