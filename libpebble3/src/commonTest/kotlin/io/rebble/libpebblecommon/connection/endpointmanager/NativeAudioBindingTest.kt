package io.rebble.libpebblecommon.connection.endpointmanager

import io.rebble.libpebblecommon.connection.ConnectedPebble
import io.rebble.libpebblecommon.connection.NativeAudioCompanion
import io.rebble.libpebblecommon.connection.NativeAudioRegistration
import io.rebble.libpebblecommon.connection.installNativeAudioCompanion
import io.rebble.libpebblecommon.connection.nativeAudioRegistration
import io.rebble.libpebblecommon.services.appmessage.AppMessageData
import io.rebble.libpebblecommon.services.appmessage.AppMessageResult
import io.rebble.libpebblecommon.services.appmessage.AppMessageTransactionSequence
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class NativeAudioBindingTest {
    private val id = Uuid.parse("49b98d22-b8cf-47e9-89e4-069b72cbc715")
    private val digest = "a".repeat(64)

    private class Link : ConnectedPebble.AppMessages {
        override val transactionSequence = AppMessageTransactionSequence().iterator()
        val sent = mutableListOf<AppMessageData>()
        val results = mutableListOf<AppMessageResult>()

        override fun inboundAppMessages(appUuid: Uuid): Flow<AppMessageData> =
            error("The lifecycle manager owns the only collector")

        override suspend fun sendAppMessage(appMessageData: AppMessageData): AppMessageResult {
            sent.add(appMessageData)
            return AppMessageResult.ACK(appMessageData.transactionId)
        }

        override suspend fun sendAppMessageResult(appMessageResult: AppMessageResult) {
            results.add(appMessageResult)
        }
    }

    private class Receiver(private val link: Link) : NativeAudioCompanion {
        var received = 0
        var stopped = false
        override fun accepts(frame: ByteArray): Boolean = frame.first() == 1.toByte()

        override suspend fun run(incoming: Flow<ByteArray>, send: suspend (ByteArray) -> Boolean) {
            try {
                incoming.collect { bytes ->
                    check(link.results.first() is AppMessageResult.ACK)
                    received++
                    repeat(257) { check(send(bytes)) }
                }
            } finally {
                stopped = true
            }
        }

        override suspend fun streamAudio(sampleRate: Int, pcm: Flow<ByteArray>, onReady: suspend () -> Unit): Boolean {
            onReady()
            awaitCancellation()
        }
    }

    @Test
    fun onlyOneValidKeyReceivesTransportAckAndTransactionsWrap() = runTest {
        val link = Link()
        val receiver = Receiver(link)
        val binding = NativeAudioBinding(NativeAudioRegistration(id, digest) { null }, receiver, link, backgroundScope)
        val inbound = Channel<AppMessageData>(16)
        binding.start(inbound.receiveAsFlow())
        inbound.send(AppMessageData(8u, id, mapOf(1 to ubyteArrayOf(1u))))
        inbound.send(AppMessageData(9u, id, mapOf(1 to byteArrayOf(1)), 2))
        inbound.send(AppMessageData(10u, id, mapOf(1 to "wrong type")))
        inbound.send(AppMessageData(11u, id, mapOf(2 to byteArrayOf(1))))
        inbound.send(AppMessageData(12u, Uuid.NIL, mapOf(1 to byteArrayOf(1))))
        inbound.send(AppMessageData(13u, id, mapOf(1 to byteArrayOf(0))))
        inbound.send(AppMessageData(14u, id, mapOf(1 to ByteArray(241) { 1 })))
        runCurrent()
        assertEquals((8..14).toList(), link.results.map { it.transactionId.toInt() })
        assertTrue(link.results.first() is AppMessageResult.ACK)
        assertTrue(link.results.drop(1).all { it is AppMessageResult.NACK })
        assertEquals(1, receiver.received)
        assertEquals((0..256).map { it.toUByte() }, link.sent.map { it.transactionId })
        assertTrue(link.sent.all { it.uuid == id && it.data.keys == setOf(1) })
        binding.stop()
        assertTrue(receiver.stopped)
    }

    @Test
    fun revocationDetachesStreamAndRejectsLateAudio() = runTest {
        val link = Link()
        val receiver = Receiver(link)
        val registration = NativeAudioRegistration(id, digest) { receiver }
        val binding = NativeAudioBinding(registration, receiver, link, backgroundScope)
        binding.start(Channel<AppMessageData>().receiveAsFlow())
        var ready = false
        val active = async { binding.streamAudio(16000, emptyFlow()) { ready = true } }
        runCurrent()
        assertTrue(ready)
        registration.lifetime.cancel()
        assertFalse(binding.active)
        runCurrent()
        assertTrue(active.isCompleted)
        assertFalse(active.await())
        assertTrue(receiver.stopped)
        assertFalse(binding.streamAudio(16000, emptyFlow()) { error("late ready") })
        binding.stop()
    }

    @Test
    fun registrationIsExclusiveAndStaleRemovalCannotRevokeItsReplacement() {
        assertFailsWith<IllegalArgumentException> { installNativeAudioCompanion(id.toString(), "bad") { null } }
        val remove = installNativeAudioCompanion(id.toString(), digest) { null }
        try {
            assertFailsWith<IllegalStateException> { installNativeAudioCompanion(id.toString(), digest) { null } }
        } finally {
            remove()
        }
        val next = installNativeAudioCompanion(id.toString(), digest) { null }
        try {
            remove()
            assertTrue(nativeAudioRegistration.value?.lifetime?.isActive == true)
        } finally {
            next()
        }
        assertNull(nativeAudioRegistration.value)
    }

    @Test
    fun unknownUuidOrPackageAndOversizedInputAreRejected() {
        val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val registration = NativeAudioRegistration(id, sha256) { null }
        fun archive(body: String) = Buffer().apply { write(body.encodeToByteArray()) }
        assertTrue(registration.acceptsArchive(id) { archive("abc") })
        assertFalse(registration.acceptsArchive(id) { archive("abd") })
        assertFalse(registration.acceptsArchive(Uuid.NIL) { error("unrelated package") })
        assertFalse(registration.acceptsArchive(id) { Buffer().apply { write(ByteArray(1_048_577)) } })
        registration.lifetime.cancel()
        assertFalse(registration.acceptsArchive(id) { error("already removed") })
    }
}
