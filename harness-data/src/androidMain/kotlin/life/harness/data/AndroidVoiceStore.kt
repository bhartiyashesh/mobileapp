package life.harness.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Open from an IO dispatcher with a stable local account + workspace identifier. */
object AndroidVoiceStore {
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized
    fun open(context: Context, profile: String = "local"): VoiceTaskStore {
        require(profile.isNotBlank() && profile.length <= 512)
        val id = sha256(profile.encodeToByteArray(throwOnInvalidSequence = true))
        val directory = File(context.applicationContext.noBackupFilesDir, "life-harness/voice/$id")
        if (!directory.mkdirs() && !directory.isDirectory) throw VoiceStoreException("STORAGE")
        val key = RandomAccessFile(File(directory, "key.lock"), "rw").use { handle ->
            handle.channel.lock().use {
                try {
                    val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
                    val alias = "life.harness.voice.v1.$id"
                    if (ks.containsAlias(alias)) {
                        ks.getKey(alias, null) as? SecretKey ?: throw VoiceStoreException("KEY_UNAVAILABLE")
                    } else {
                        if (File(directory, "voice.idx").exists()) throw VoiceStoreException("KEY_UNAVAILABLE")
                        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                        val spec = KeyGenParameterSpec.Builder(alias, purposes)
                            .setKeySize(256)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setRandomizedEncryptionRequired(true)
                            .build()
                        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
                            init(spec)
                        }.generateKey()
                    }
                } catch (_: GeneralSecurityException) {
                    throw VoiceStoreException("KEY_UNAVAILABLE")
                }
            }
        }
        return VoiceTaskStore(VoiceDisk(directory, key, ::sync), System::currentTimeMillis)
    }

    private fun sync(directory: File) {
        try {
            val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (_: ErrnoException) {
            throw VoiceStoreException("STORAGE")
        }
    }
}
