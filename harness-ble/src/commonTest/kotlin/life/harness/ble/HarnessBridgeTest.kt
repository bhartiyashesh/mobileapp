package life.harness.ble

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import life.harness.live.VoiceIntent
import life.harness.live.VoiceStore
import life.harness.wire.HarnessWire
import life.harness.wire.WireKind
import life.harness.wire.WireMessage
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessBridgeTest {
    private class Peer(private val test: TestScope) : VoiceStore {
        var granted = true
        var failSend = false
        val saved = mutableListOf<ByteArray>()
        val endpoint = HarnessEndpoint(21u, this, { granted }, { test.testScheduler.currentTime })
        private val incoming = Channel<ByteArray>(16)
        val replies = mutableListOf<ByteArray>()
        private var sequence = 1u
        val worker = test.backgroundScope.launch {
            endpoint.run(incoming.receiveAsFlow()) { replies.add(it); !failSend }
        }

        override suspend fun lookup(requestId: String): String? = if (saved.isEmpty()) null else "task1"

        override suspend fun save(requestId: String, intent: VoiceIntent, sampleRate: Int, pcm: ByteArray): String {
            assertEquals("v-21-1", requestId)
            assertEquals(VoiceIntent.NOTE, intent)
            assertEquals(16000, sampleRate)
            saved.add(pcm.copyOf())
            return "task1"
        }

        fun arm() {
            test.runCurrent()
            assertEquals(WireKind.HELLO, HarnessWire.decode(replies, 21u, 1u, 32).kind)
            replies.clear()
            send(WireKind.HELLO, """{"role":"watch","limit":96,"lastSeen":0,"caps":["voice-v1"]}""", 32)
            request("note")
            assertTrue(HarnessWire.decode(replies, 21u, 2u).json.contains("armed"))
            replies.clear()
        }

        fun request(op: String) = if (op == "cancel") {
            send(WireKind.CANCEL, """{"requestId":"v-21-1"}""")
        } else {
            send(WireKind.REQUEST, """{"requestId":"v-21-1","op":"$op"}""")
        }

        private fun send(kind: WireKind, json: String, limit: Int = 96) {
            HarnessWire.encode(WireMessage(kind, 21u, sequence++, json), limit).forEach {
                assertTrue(endpoint.accepts(it))
                assertTrue(incoming.trySend(it).isSuccess)
            }
            test.runCurrent()
        }
    }

    @Test
    fun subscribesBeforeReadyAndCommitsOnlyAfterExplicitFinish() = runTest {
        val peer = Peer(this)
        peer.arm()
        val pcm = byteArrayOf(1, 0, 2, 0)
        var listening = false
        val samples = flow { listening = true; emit(pcm) }
        assertTrue(peer.endpoint.streamAudio(16000, samples) { assertTrue(listening) })
        assertContentEquals(ByteArray(4), pcm)
        assertTrue(peer.saved.isEmpty())
        peer.request("finish")
        assertContentEquals(byteArrayOf(1, 0, 2, 0), peer.saved.single())
        assertEquals(WireKind.RECEIPT, HarnessWire.decode(peer.replies, 21u, 3u).kind)
        peer.request("finish")
        assertEquals(1, peer.saved.size)
    }

    @Test
    fun refusesUnarmedAudioStaleSessionAndInvalidFrames() = runTest {
        val peer = Peer(this)
        runCurrent()
        val wrong = WireMessage(WireKind.REQUEST, 35u, 2u, """{"requestId":"v-35-1","op":"ask"}""")
        assertFalse(peer.endpoint.accepts(HarnessWire.encode(wrong).single()))
        assertFalse(peer.endpoint.accepts(byteArrayOf(1)))
        assertFalse(peer.endpoint.streamAudio(16000, flowOf(ByteArray(2))) { error("unexpected ready") })
        assertTrue(peer.saved.isEmpty())
    }

    @Test
    fun failedPcmOrLostGrantDoesNotProduceAReceipt() = runTest {
        for (failure in listOf("grant", "codec", "odd")) {
            val peer = Peer(this)
            peer.arm()
            val pcm = flow {
                emit(ByteArray(if (failure == "odd") 1 else 4))
                if (failure == "codec") error("simulated decode failure")
            }
            val complete = peer.endpoint.streamAudio(16000, pcm) { peer.granted = failure != "grant" }
            assertFalse(complete)
            if (peer.granted) peer.request("finish")
            assertTrue(peer.saved.isEmpty())
            assertTrue(peer.replies.none { it[1].toInt() == WireKind.RECEIPT.id })
            peer.worker.cancelAndJoin()
        }
    }

    @Test
    fun discardTimeoutAndDisconnectStopEvenASilentStream() = runTest {
        for (action in listOf("stop", "cancel", "timeout")) {
            val peer = Peer(this)
            peer.arm()
            var ready = false
            val active = async {
                peer.endpoint.streamAudio(16000, flow { emit(ByteArray(4)); awaitCancellation() }) { ready = true }
            }
            runCurrent()
            assertTrue(ready)
            when (action) {
                "stop" -> peer.worker.cancelAndJoin()
                "cancel" -> peer.request("cancel")
                "timeout" -> advanceTimeBy(26000)
            }
            runCurrent()
            assertTrue(active.isCompleted)
            assertFalse(active.await())
            assertTrue(peer.saved.isEmpty())
            peer.worker.cancelAndJoin()
        }
    }

    @Test
    fun nackClosesSessionWithoutAutomaticRetry() = runTest {
        val peer = Peer(this)
        peer.failSend = true
        runCurrent()
        assertTrue(peer.worker.isCompleted)
        assertEquals(1, peer.replies.size)
        assertFalse(peer.endpoint.streamAudio(16000, flowOf(ByteArray(4))) { error("unexpected ready") })
    }
}
