package life.harness.voice

import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer

/** One bounded utterance. No audio file, background service or remote fallback. */
internal object LocalDecoder {
    private const val OUTPUT_RATE = 16_000

    fun transcribe(model: EnglishModel, pcm: ByteArray, rate: Int): String {
        validate(pcm, rate)
        return model.read { folder ->
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                Model(folder.absolutePath).use { loaded ->
                    Recognizer(loaded, OUTPUT_RATE.toFloat()).use { recognizer ->
                        val segments = mutableListOf<String>()
                        fun append(result: String) {
                            val text = JSONObject(result).getString("text").trim()
                            if (text.isNotEmpty()) segments.add(text)
                        }
                        feed(pcm, rate) { samples, size ->
                            if (recognizer.acceptWaveForm(samples, size)) append(recognizer.result)
                        }
                        append(recognizer.finalResult)
                        checkActive()
                        if (segments.isEmpty()) fail(VoiceFailure.NO_SPEECH)
                        segments.joinToString(" ")
                    }
                }
            } catch (e: VoiceException) {
                throw e
            } catch (_: LinkageError) {
                fail(VoiceFailure.ENGINE)
            } catch (_: Exception) {
                fail(VoiceFailure.ENGINE)
            }
        }
    }

    private fun validate(pcm: ByteArray, rate: Int) {
        if (rate != 8000 && rate != OUTPUT_RATE ||
            pcm.size % 2 != 0 || pcm.size !in rate / 5..rate * 40
        ) fail(VoiceFailure.INVALID_PCM)
    }

    /** Convert little-endian signed mono PCM16 to 16 kHz in 100 ms blocks.
     * Vosk's small English model requires 16 kHz even for an 8 kHz source. */
    internal fun feed(pcm: ByteArray, rate: Int, deliver: (ShortArray, Int) -> Unit) {
        validate(pcm, rate)
        val block = ShortArray(OUTPUT_RATE / 10)
        try {
            var size = 0
            for (index in pcm.indices step 2) {
                val v = (pcm[index].toInt() and 255) or (pcm[index + 1].toInt() shl 8)
                block[size++] = v.toShort()
                if (rate == 8000) {
                    val next = if (index + 3 < pcm.size)
                        (pcm[index + 2].toInt() and 255) or (pcm[index + 3].toInt() shl 8)
                    else v
                    block[size++] = ((v + next) / 2).toShort()
                }
                if (size == block.size) {
                    checkActive()
                    deliver(block, size)
                    size = 0
                }
            }
            if (size > 0) deliver(block, size)
        } finally {
            block.fill(0)
        }
    }
}
