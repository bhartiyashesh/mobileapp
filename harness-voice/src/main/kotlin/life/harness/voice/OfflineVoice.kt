package life.harness.voice

import android.content.Context
import java.io.InputStream

/** English, on-device only. Install and decode on a worker thread. */
class OfflineVoice(context: Context) {
    companion object {
        const val MODEL_URL = EnglishModel.URL
        const val MODEL_SHA256 = EnglishModel.SHA256
    }

    private val model = EnglishModel(context.applicationContext.noBackupFilesDir)

    fun isReady(): Boolean = model.isReady()

    /** Caller owns the user-selected stream. The app never downloads a model. */
    fun installModel(input: InputStream) = model.install(input)

    /** The caller retains ownership of the PCM and must clear it after use. */
    fun transcribe(pcm: ByteArray, sampleRate: Int = 16_000): String =
        LocalDecoder.transcribe(model, pcm, sampleRate)
}
