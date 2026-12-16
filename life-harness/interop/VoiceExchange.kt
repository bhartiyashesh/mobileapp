package life.harness.wire

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import javax.crypto.KeyGenerator
import life.harness.data.VoiceKind
import life.harness.data.VoiceTaskStore
import life.harness.live.LiveSession
import life.harness.live.VoiceIntent
import life.harness.live.VoiceStore

/** Real encrypted store under the test runner's temporary directory. No real microphone or radio. */
internal suspend fun exchangeVoice(
    incoming: DataInputStream,
    outgoing: DataOutputStream,
    directory: File,
) {
    val sample = ByteArray(640) { (it % 127).toByte() }
    val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    val source = "test-watch"
    // Reopen for every operation so reconciliation cannot read an in-memory job.
    fun queue() = VoiceTaskStore(directory, key)
    var commits = 0
    val store = object : VoiceStore {
        override suspend fun lookup(requestId: String): String? = queue().find(source, requestId)?.id

        override suspend fun save(
            requestId: String, intent: VoiceIntent, sampleRate: Int, pcm: ByteArray,
        ): String {
            check(lookup(requestId) == null && sampleRate == 16_000 && sample.contentEquals(pcm))
            check((requestId == "v-81-1" && intent == VoiceIntent.NOTE) ||
                (requestId == "v-81-3" && intent == VoiceIntent.ASK))
            val kind = if (intent == VoiceIntent.NOTE) VoiceKind.NOTE else VoiceKind.ASK
            val id = queue().enqueue(source, requestId, kind, sampleRate, pcm).id
            commits++
            return id
        }
    }

    var phone = LiveSession(81u, store)
    var now = 0L
    var count = 0
    fun send(frames: List<ByteArray>) {
        check(frames.isNotEmpty())
        for (frame in frames) {
            outgoing.writeByte(frame.size)
            outgoing.write(frame)
            count++
        }
        outgoing.writeByte(0)
        outgoing.flush()
    }

    suspend fun receive(): List<ByteArray> {
        val response = mutableListOf<ByteArray>()
        var parts = 0
        while (true) {
            val size = incoming.readUnsignedByte()
            if (size == 0) break
            val packet = ByteArray(size).also(incoming::readFully)
            check(LiveSession.isFrame(packet))
            response += phone.receive(packet, now++)
            count++
            parts++
        }
        check(parts > 0 && !phone.closed)
        return response
    }

    suspend fun capture() {
        send(receive()) // REQUEST -> armed
        check(phone.beginAudio(16_000, now++))
        check(phone.appendAudio(sample, now++))
    }

    send(phone.start(now++))
    check(receive().isEmpty()) // watch HELLO
    capture()
    check(receive().isEmpty() && queue().list().isEmpty()) // Finish without EOF cannot commit.
    send(phone.endAudio(complete = true, now++))
    check(queue().list().size == 1)

    capture()
    send(receive()) // Back -> CANCEL
    check(phone.endAudio(complete = true, now++).isEmpty() && queue().list().size == 1)

    capture()
    check(phone.endAudio(complete = true, now++).isEmpty() && queue().list().size == 1)
    val lost = HarnessWire.decode(receive(), 81u, 7u)
    check(lost.kind == WireKind.RECEIPT && queue().list().size == 2)
    phone.close()

    phone = LiveSession(82u, store)
    send(phone.start(now++))
    check(receive().isEmpty())
    val replay = receive()
    check(HarnessWire.decode(replay, 82u, 2u) == lost.copy(session = 82u, sequence = 2u))
    send(replay)
    check(commits == 2 && !phone.recording)
    phone.close()
    val jobs = queue().list()
    check(jobs.associate { it.requestId to it.kind } ==
        mapOf("v-81-1" to VoiceKind.NOTE, "v-81-3" to VoiceKind.ASK))
    for (job in jobs) {
        checkNotNull(queue().claim(job.id)).use { lease ->
            check(sample.contentEquals(lease.pcm))
            check(queue().complete(lease, "Synthetic transcript fixture"))
        }
    }
    check(queue().list().all { it.transcript == "Synthetic transcript fixture" })
    println("Voice exchange passed. $count frames delivered, 2 encrypted commits, 1 discard, lost receipt recovered.")
}
