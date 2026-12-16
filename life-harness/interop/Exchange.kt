package life.harness.wire

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files

/**
 * Host-only exchange with the real watch bridge. Frozen frames in commonTest
 * provide an independent oracle for both directions. No Bluetooth required.
 */
suspend fun main(args: Array<String>) {
    val watch = ProcessBuilder(args.single()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val incoming = DataInputStream(watch.inputStream)
        val outgoing = DataOutputStream(watch.outputStream)
        var count = 0

        fun send(vector: WireFixture) {
            val packets = HarnessWire.encode(vector.message, vector.limit)
            check(packets.size == vector.frames.size)
            packets.forEachIndexed { i, packet ->
                check(packet.contentEquals(vector.frames[i])) { "Phone frame mismatch at $count" }
                outgoing.writeByte(packet.size)
                outgoing.write(packet)
                count++
            }
            outgoing.writeByte(0)
            outgoing.flush()
        }

        fun receive(vector: WireFixture) {
            val packets = vector.frames.map { expected ->
                val size = incoming.readUnsignedByte()
                check(size == expected.size) { "Watch frame length mismatch at $count" }
                val packet = ByteArray(size)
                incoming.readFully(packet)
                check(packet.contentEquals(expected)) { "Watch frame mismatch at $count" }
                count++
                packet
            }
            check(incoming.readUnsignedByte() == 0) { "Unexpected watch frame" }
            val message = vector.message
            check(HarnessWire.decode(packets, message.session, message.sequence, vector.limit) == message)
        }

        check(exchange.size == 5)
        val (phoneHello, watchHello, request, receipt, ready) = exchange
        send(phoneHello)
        receive(watchHello)
        receive(request)
        send(receipt)
        send(ready)
        val temporary = Files.createTempDirectory("harness-voice-test-").toFile()
        try {
            exchangeVoice(incoming, outgoing, temporary)
        } finally {
            temporary.deleteRecursively()
        }
        outgoing.close()
        check(incoming.read() == -1) { "Trailing watch data" }
        incoming.close()
        check(watch.waitFor() == 0) { "Watch peer failed" }
        println("Kotlin/C exchange passed. $count frames, 5 messages, watch preview reached.")
    } finally {
        if (watch.isAlive) watch.destroyForcibly()
    }
}
