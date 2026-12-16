package life.harness.voice

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

internal class EnglishModel(base: File) {
    companion object {
        const val NAME = "vosk-model-small-en-us-0.15"
        const val URL = "https://alphacephei.com/vosk/models/$NAME.zip"
        const val SHA256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
        private const val ZIP_BYTES = 41_205_931L
        private const val UNPACKED_BYTES = 70_898_967L
        private val files = mapOf(
            "am/final.mdl" to "75370a0137f9daf8f469dedd7daa4513ae7a621f03240c6e512e2b50b656a7b6",
            "graph/disambig_tid.int" to "9ad87cc166d0998f08f758f47a6223a120dfffcbee805c4849c3aa5e6bb3c0fc",
            "graph/HCLr.fst" to "5caafba3081e1646545ac6bff0dd7a318e53dcbdc86f237909ce1d2ac1293d34",
            "graph/Gr.fst" to "023c8b7e30704a9e37765c635c252e608a02f361235bf94abdcf2a5225d85b20",
            "graph/phones/word_boundary.int" to "da199d9c991e0e84681ddbb34627b915b26302d50a8fdaa23c51e2bc3a50b5c3",
            "conf/model.conf" to "8f14cb1eeb07c762c371db648c6be688d347236155ca0f64fb13b6567a8ce81f",
            "conf/mfcc.conf" to "1e2228006d01d805ad1c267fee9f79709ca87ac51bd82b0e3f5c69ba543f0fc4",
            "ivector/splice.conf" to "9f0c5f7c82d18eaf25d8bce470efa9f7741f88411fe428774bc0a9bb69a24756",
            "ivector/final.dubm" to "8c5d7dd69d2122313baaf19f61f35dd3fa18b70c62ac0687e311e1c46e6daca7",
            "ivector/global_cmvn.stats" to "33be09afcc80059847a275c3d043b51f1ab954c7c2438ddbbf4745e8ba144ff9",
            "ivector/final.ie" to "3f37faf90c375b9e4740b569398b5829ed9cc07d19be6d441f72c3b71d7efcc6",
            "ivector/online_cmvn.conf" to "a2f3571754b64297cb7efb2e7ca3df61995c5a45fcbb97188f90613552bb2dfe",
            "ivector/final.mat" to "ddd83586dc5f928cda8738b922c85ffe38fc789cb5f9151a712ca12f37265382",
            "README" to "c0cf286e4f7783306c5f6469b37db69228fb16803b03cae661edb2d7bba64ebb",
        )
    }

    private val root = base.resolve("life-harness-speech")
    private val current = root.resolve(NAME)
    private val staged = root.resolve("unpacking")
    private val archive = root.resolve("selected.zip")

    /** Cheap indication for UI. Full verification runs again before native code opens a model. */
    fun isReady(): Boolean = current.resolve(".complete").isFile

    // A single process-wide lock covers installation, verification and native access.
    fun install(input: InputStream): Unit = synchronized(Companion) {
        try {
            if (!root.mkdirs() && !root.isDirectory) fail(VoiceFailure.STORAGE)
            if (!staged.deleteRecursively() || !staged.mkdir()) fail(VoiceFailure.STORAGE)
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(archive).use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    checkActive()
                    val n = input.read(buffer)
                    if (n == -1) break
                    total += n
                    if (n <= 0 || total > ZIP_BYTES) fail(VoiceFailure.MODEL_INVALID)
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                }
                if (total != ZIP_BYTES || digest.hex() != SHA256) fail(VoiceFailure.MODEL_INVALID)
            }
            if (root.usableSpace < UNPACKED_BYTES + 1024 * 1024) fail(VoiceFailure.STORAGE)
            // Only operate on the exact pinned archive. Output names never come from ZIP metadata.
            ZipFile(archive).use { zip ->
                for ((path, expected) in files) {
                    val entry = zip.getEntry("$NAME/$path") ?: fail(VoiceFailure.MODEL_INVALID)
                    val target = staged.resolve(path)
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { source ->
                        FileOutputStream(target).use { out ->
                            source.copyTo(out)
                            out.fd.sync()
                        }
                    }
                    verify(target, expected)
                }
            }
            if (!staged.resolve(".complete").createNewFile()) fail(VoiceFailure.STORAGE)
            // Re-import never removes a working model before the replacement is verified.
            if (current.exists() && !current.deleteRecursively()) fail(VoiceFailure.STORAGE)
            if (!staged.renameTo(current)) fail(VoiceFailure.STORAGE)
        } catch (e: VoiceException) {
            throw e
        } catch (_: Exception) {
            fail(VoiceFailure.STORAGE)
        } finally {
            archive.delete()
            staged.deleteRecursively()
        }
    }

    fun <T> read(block: (File) -> T): T = synchronized(Companion) {
        if (!isReady()) fail(VoiceFailure.MODEL_MISSING)
        try {
            for ((path, expected) in files) verify(current.resolve(path), expected)
        } catch (e: VoiceException) {
            if (e.reason == VoiceFailure.MODEL_INVALID) current.resolve(".complete").delete()
            throw e
        } catch (_: Exception) {
            fail(VoiceFailure.STORAGE)
        }
        block(current)
    }

    private fun verify(file: File, expected: String) {
        if (!file.isFile) fail(VoiceFailure.MODEL_INVALID)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkActive()
                val n = source.read(buffer)
                if (n == -1) break
                digest.update(buffer, 0, n)
            }
        }
        if (digest.hex() != expected) fail(VoiceFailure.MODEL_INVALID)
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal fun checkActive() {
    if (Thread.currentThread().isInterrupted) fail(VoiceFailure.INTERRUPTED)
}
