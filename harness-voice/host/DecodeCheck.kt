package life.harness.voice

import java.io.File
import life.harness.runtime.verifySpeechQueue

/**
 * Only use synthetic data. Run with the official archive, a fresh work directory,
 * and matching 16 and 8 kHz little-endian PCM fixtures, in order.
 */
fun main(args: Array<String>) {
    val (archive, root, full, narrow) = args.map(::File)
    val model = EnglishModel(root)
    require(!model.isReady())
    archive.inputStream().use(model::install)
    check(model.isReady())
    check(runCatching { model.install("invalid".byteInputStream()) }.exceptionOrNull() is VoiceException)
    check(model.isReady())
    for ((pcm, rate) in listOf(full to 16000, narrow to 8000)) {
        verifySpeechQueue(model, root.resolve("jobs-$rate"), pcm, rate)
    }
    val silence = runCatching { LocalDecoder.transcribe(model, ByteArray(64000), 16000) }
    check((silence.exceptionOrNull() as VoiceException).reason == VoiceFailure.NO_SPEECH)
    val file = root.resolve("life-harness-speech/${EnglishModel.NAME}/conf/mfcc.conf")
    file.appendText("tamper")
    val tamper = runCatching { LocalDecoder.transcribe(model, full.readBytes(), 16000) }
    check((tamper.exceptionOrNull() as VoiceException).reason == VoiceFailure.MODEL_INVALID)
    check(!model.isReady())
    println("Silence and model tampering rejected.")
}
