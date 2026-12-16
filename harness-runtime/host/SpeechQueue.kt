package life.harness.runtime

import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import life.harness.data.*
import life.harness.live.LiveSession
import life.harness.voice.EnglishModel
import life.harness.voice.LocalDecoder
import life.harness.wire.*

/** Simulated AppMessage and already decoded PCM. Exercises production persistence and decoding. */
internal fun verifySpeechQueue(model: EnglishModel, directory: File, fixture: File, rate: Int) = runBlocking {
    val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    fun disk() = VoiceTaskStore(directory, key)
    var scheduled = false
    val store = DurablePeer(disk(), "test-grant", "watch", { true }) { scheduled = true }
    val live = LiveSession(81u, store)
    var input = 0u
    suspend fun submit(body: String, kind: WireKind = WireKind.REQUEST): List<ByteArray> =
        HarnessWire.encode(WireMessage(kind, 81u, ++input, body), if (kind == WireKind.HELLO) 32 else 96)
            .flatMap { live.receive(it, 0L) }
    check(HarnessWire.decode(live.start(0), 81u, 1u, 32).kind == WireKind.HELLO)
    check(submit("""{"caps":["voice-v1"],"role":"watch","limit":96,"lastSeen":0}""", WireKind.HELLO).isEmpty())
    val arm = submit("""{"op":"note","requestId":"v-81-1"}""")
    check(HarnessWire.decode(arm, 81u, 2u, 96).kind == WireKind.STATUS)
    check(live.beginAudio(rate, 0))
    fixture.inputStream().use { stream ->
        while (true) {
            val bytes = stream.readNBytes(640)
            if (bytes.isEmpty()) break
            check(live.appendAudio(bytes, 0))
            bytes.fill(0)
        }
    }
    check(live.endAudio(true, 0).isEmpty())
    check(!scheduled && disk().list().isEmpty())
    val finish = submit("""{"op":"finish","requestId":"v-81-1"}""")
    val receipt = HarnessWire.decode(finish, 81u, 3u, 96)
    check(scheduled && receipt.kind == WireKind.RECEIPT)
    val id = WireJson.parse(receipt.json)["job"] as String
    live.close()
    check(disk().read(id)?.state == VoiceState.QUEUED)
    val engine = TaskEngine(disk()) { bytes, hz -> LocalDecoder.transcribe(model, bytes, hz) }
    check(engine.consume())
    val transcript = checkNotNull(disk().read(id)?.transcript)
    check("call" in transcript && "tomorrow" in transcript)
    val slides = disk().requestAction(id, VoiceKind.SLIDES)
    val answer = disk().requestAction(id, VoiceKind.QUESTION, "tomorrow")
    repeat(2) { check(engine.consume()) }
    check(!engine.consume())
    check(transcript in checkNotNull(disk().read(slides)?.result))
    check("Source · " in checkNotNull(disk().read(answer)?.result))
    check(disk().delete(id) && disk().list().isEmpty())
    println("Synthetic ${rate} Hz note verified through commit, restart, recognition, draft, answer and removal.")
}
