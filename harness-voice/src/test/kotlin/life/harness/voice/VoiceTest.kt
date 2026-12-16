package life.harness.voice

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VoiceTest {
    private fun fails(expected: VoiceFailure, operation: () -> Unit) {
        val error = assertFailsWith<VoiceException>(block = operation)
        assertEquals(expected, error.reason)
        assertEquals(expected.name, error.message)
    }

    @Test fun invalidZipNeverBecomesAvailable() {
        val root = Files.createTempDirectory("model").toFile()
        try {
            val model = EnglishModel(root)
            val broken = "not an archive".byteInputStream()
            fails(VoiceFailure.MODEL_INVALID) { model.install(broken) }
            assertFalse(model.isReady())
            assertTrue(root.walk().none { it.isFile })
            fails(VoiceFailure.MODEL_MISSING) { LocalDecoder.transcribe(model, ByteArray(3200), 16000) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun rejectsTruncationSilentlyMislabeledRateAndOversize() {
        for ((size, rate) in listOf(3199 to 16000, 3201 to 16000, 4000 to 48000,
            640002 to 16000, 320002 to 8000, 0 to 8000)
        ) {
            fails(VoiceFailure.INVALID_PCM) { LocalDecoder.feed(ByteArray(size), rate) { _, _ -> error("read") } }
        }
    }

    @Test fun signedNarrowbandConversionAndFullBandBlockBoundaries() {
        val narrow = ByteArray(1602)
        narrow[1] = 0x80.toByte()
        narrow[2] = 0xff.toByte()
        narrow[3] = 0x7f
        narrow[1600] = 8
        val samples = mutableListOf<Short>()
        var scratch: ShortArray? = null
        LocalDecoder.feed(narrow, 8000) { block, length ->
            scratch = block
            samples.addAll(block.take(length))
        }
        assertEquals(1602, samples.size)
        assertEquals(listOf<Short>(-32768, 0, 32767, 16383), samples.take(4))
        assertEquals(listOf<Short>(4, 8, 8), samples.takeLast(3))
        assertTrue(scratch!!.all { it == 0.toShort() })
        val blocks = mutableListOf<Int>()
        LocalDecoder.feed(ByteArray(640_000), 16000) { _, size -> blocks.add(size) }
        assertEquals(List(200) { 1600 }, blocks)
    }

    @Test fun stopReturnsOnlyCapturedSamplesAndClearsScratch() {
        var bytes: ByteArray? = null
        val session = PcmCapture(20)
        val result = session.capture({ audio, offset, count ->
            bytes = audio
            audio.fill(8, offset, offset + count)
            session.finish = true
            count
        }, { 0 }, {}, {})
        assertContentEquals(ByteArray(3200) { 8 }, result)
        assertTrue(bytes!!.all { it == 0.toByte() })
    }

    @Test fun automaticallyStopsAtLimitEvenWhenSourceNeverBlocks() {
        val result = PcmCapture(20).capture({ _, _, count -> count }, { 0 }, {}, {})
        assertEquals(640000, result.size)
    }

    @Test fun discardFocusLossAndRevocationDropEveryByte() {
        for (action in 0..2) {
            val session = PcmCapture(1)
            var scratch: ByteArray? = null
            fails(if (action == 2) VoiceFailure.PERMISSION else VoiceFailure.INTERRUPTED) {
                session.capture({ audio, _, count ->
                    scratch = audio
                    audio.fill(5)
                    when (action) {
                        0 -> session.discarded = true
                        1 -> session.interrupted = true
                        2 -> session.finish = true
                    }
                    count
                }, { 0 }, {}, { if (session.finish) fail(VoiceFailure.PERMISSION) })
            }
            assertTrue(scratch!!.all { it == 0.toByte() })
        }
    }

    @Test fun invalidReadsAndInputStallsAreNotFinalized() {
        for (bad in listOf(-1, 3, 3202)) {
            fails(VoiceFailure.RECORDER) { PcmCapture(1).capture({ _, _, _ -> bad }, { 0 }, {}, {}) }
        }
        var now = 0L
        fails(VoiceFailure.INTERRUPTED) {
            PcmCapture(20).capture({ _, _, _ -> 0 }, { now }, { now += 100 }, {})
        }
        fails(VoiceFailure.INVALID_PCM) {
            PcmCapture(20).apply { finish = true }.capture({ _, _, _ -> 0 }, { 0 }, {}, {})
        }
    }
}
