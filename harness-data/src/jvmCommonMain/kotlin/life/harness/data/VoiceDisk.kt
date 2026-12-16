package life.harness.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val MAX_JOBS = 64
internal const val MAX_TEXT = 16_384
internal const val MAX_RESULT = 32_768
internal const val MAX_AUDIO_BYTES = 24 * 1024 * 1024
internal const val MAX_MARKERS = 16_384
internal const val MAX_GRANTS = 1_024
internal const val MAX_EVENTS = 32

private const val MAX_MANIFEST_BYTES = 12 * 1024 * 1024
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
private const val KEY_BYTES = 32
private const val WRAP_BYTES = NONCE_BYTES + KEY_BYTES + TAG_BYTES
private const val HEADER_SIZE = 4
private val HEADER = byteArrayOf(0x4c, 0x48, 0x56, 1)
private val audioPattern = Regex("[0-9a-f]{16}\\.pcmse")
internal val voiceRandom = SecureRandom()
private val processLock = Any()

/**
 * The only commit point is the atomic replacement of the authenticated index.
 * Audio files are immutable. Only a committed index contains the keys to open them.
 */
internal class VoiceDisk(
    private val directory: File,
    private val key: SecretKey,
    private val syncDirectory: (File) -> Unit = {
        FileChannel.open(it.toPath(), StandardOpenOption.READ).use { channel -> channel.force(true) }
    },
) {
    private val manifest = File(directory, "voice.idx")
    private val temporary = File(directory, "voice.tmp")

    fun <T> transaction(action: (VoiceIndex) -> T): T = synchronized(processLock) {
        if (!directory.mkdirs() && !directory.isDirectory) throw VoiceStoreException("STORAGE")
        try {
            RandomAccessFile(File(directory, "queue.lock"), "rw").use { handle ->
                handle.channel.lock().use {
                    val index = if (manifest.exists()) load() else VoiceIndex()
                    try {
                        // A process may have been killed after writing audio or committing a deletion.
                        sweep(index)
                        val result = action(index)
                        if (index.dirty) commit(index)
                        result
                    } finally {
                        index.jobs.forEach { it.audioKey.fill(0) }
                    }
                }
            }
        } catch (e: VoiceStoreException) {
            throw e
        } catch (_: GeneralSecurityException) {
            // An invalidated key or damaged ciphertext must never silently reset the store.
            throw VoiceStoreException("AUTHENTICATION")
        } catch (_: IOException) {
            throw VoiceStoreException("STORAGE")
        }
    }

    fun putAudio(id: String, pcm: ByteArray): ByteArray {
        val target = audioFile(id)
        if (target.exists()) throw VoiceStoreException("ID_COLLISION")
        val material = freshKey()
        try {
            write(target, seal(SecretKeySpec(material, "AES"), id.encodeToByteArray(), pcm))
            return material
        } catch (e: Throwable) {
            material.fill(0)
            throw e
        }
    }

    fun readAudio(job: VoiceRecord): ByteArray {
        val file = audioFile(job.task.id)
        if (file.length() != (job.audioBytes + NONCE_BYTES + TAG_BYTES).toLong()) {
            throw VoiceStoreException("AUDIO_CORRUPT")
        }
        return try {
            open(SecretKeySpec(job.audioKey, "AES"), job.task.id.encodeToByteArray(), file.readBytes())
        } catch (_: BadPaddingException) {
            throw VoiceStoreException("AUDIO_CORRUPT")
        }
    }

    fun commit(index: VoiceIndex) {
        val clear = encode(index)
        val material = freshKey()
        try {
            // Limit hardware-backed Keystore operations to the small content-key envelope.
            val wrap = seal(key, HEADER, material)
            val encrypted = seal(SecretKeySpec(material, "AES"), HEADER, clear)
            if (HEADER_SIZE + wrap.size + encrypted.size > MAX_MANIFEST_BYTES) {
                throw VoiceStoreException("CAPACITY")
            }
            write(manifest, HEADER, wrap, encrypted)
            index.dirty = false
            sweep(index)
        } finally {
            material.fill(0)
            clear.fill(0)
        }
    }

    private fun load(): VoiceIndex {
        if (manifest.length() !in (HEADER_SIZE + WRAP_BYTES + NONCE_BYTES + TAG_BYTES).toLong()..MAX_MANIFEST_BYTES.toLong()) {
            throw VoiceStoreException("CORRUPT")
        }
        val bytes = manifest.readBytes()
        if (!bytes.copyOfRange(0, HEADER_SIZE).contentEquals(HEADER)) throw VoiceStoreException("VERSION")
        val off = HEADER_SIZE + WRAP_BYTES
        val material = open(key, HEADER, bytes.copyOfRange(HEADER_SIZE, off))
        try {
            val clear = open(SecretKeySpec(material, "AES"), HEADER, bytes.copyOfRange(off, bytes.size))
            return try {
                decode(clear)
            } finally {
                clear.fill(0)
            }
        } finally {
            material.fill(0)
        }
    }

    private fun audioFile(id: String) = File(directory, "$id.pcmse")

    private fun sweep(index: VoiceIndex) {
        val live = index.jobs.filter { it.audioBytes != 0 }.map { audioFile(it.task.id).name }.toSet()
        var changed = false
        for (file in directory.listFiles() ?: throw VoiceStoreException("STORAGE")) {
            if (file == temporary || (file.name.matches(audioPattern) && file.name !in live)) {
                Files.deleteIfExists(file.toPath())
                changed = true
            }
        }
        if (changed) syncDirectory(directory)
    }

    private fun write(file: File, vararg fields: ByteArray) {
        try {
            FileOutputStream(temporary).use { stream ->
                fields.forEach(stream::write)
                stream.fd.sync()
            }
            Files.move(
                temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
            syncDirectory(directory)
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }
}

private fun freshKey() = ByteArray(KEY_BYTES).also(voiceRandom::nextBytes)

private fun seal(key: SecretKey, aad: ByteArray, input: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    // Android Keystore enforces randomized encryption and generates its own nonce.
    cipher.init(Cipher.ENCRYPT_MODE, key)
    if (cipher.iv.size != NONCE_BYTES) throw VoiceStoreException("IV")
    cipher.updateAAD(aad)
    return cipher.iv + cipher.doFinal(input)
}

private fun open(key: SecretKey, aad: ByteArray, input: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, input, 0, NONCE_BYTES))
    cipher.updateAAD(aad)
    return cipher.doFinal(input, NONCE_BYTES, input.size - NONCE_BYTES)
}

private fun DataOutputStream.string(value: String?) {
    if (value == null) {
        writeInt(-1)
        return
    }
    val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
    try {
        writeInt(bytes.size)
        write(bytes)
    } finally {
        bytes.fill(0)
    }
}

private fun DataInputStream.string(): String? {
    val len = readInt()
    if (len == -1) return null
    if (len !in 0..MAX_RESULT * 3) throw VoiceStoreException("CORRUPT")
    val bytes = ByteArray(len)
    return try {
        readFully(bytes)
        bytes.decodeToString(throwOnInvalidSequence = true)
    } finally {
        bytes.fill(0)
    }
}

private class Scratch : ByteArrayOutputStream() {
    fun wipe() = buf.fill(0)
}

private fun encode(index: VoiceIndex): ByteArray {
    val bytes = Scratch()
    try {
        with(DataOutputStream(bytes)) {
            for (set in listOf(index.revoked, index.deleted)) {
                writeInt(set.size)
                set.forEach(::writeUTF)
            }
            writeInt(index.jobs.size)
            for (record in index.jobs) {
                val task = record.task
                writeUTF(task.id)
                writeUTF(task.source)
                writeUTF(task.requestId)
                writeUTF(task.kind.name)
                writeInt(task.sampleRate)
                writeLong(task.createdAt)
                writeUTF(task.state.name)
                writeLong(task.sequence)
                writeInt(task.attempts)
                writeLong(task.leaseUntil)
                string(task.transcript)
                string(task.result)
                string(task.error)
                string(task.parentId)
                string(task.question)
                writeUTF(record.digest)
                writeInt(record.audioBytes)
                write(record.audioKey)
                writeUTF(record.fence)
                writeInt(record.events.size)
                for (event in record.events) {
                    writeLong(event.sequence)
                    writeUTF(event.state.name)
                    writeLong(event.time)
                }
            }
        }
        return bytes.toByteArray()
    } finally {
        bytes.wipe()
    }
}

private fun DataInputStream.count(max: Int): Int =
    readInt().also { if (it !in 0..max) throw VoiceStoreException("CORRUPT") }

private fun decode(clear: ByteArray): VoiceIndex = with(DataInputStream(ByteArrayInputStream(clear))) {
    val index = VoiceIndex()
    repeat(count(MAX_GRANTS)) { index.revoked.add(readUTF()) }
    repeat(count(MAX_MARKERS)) { index.deleted.add(readUTF()) }
    repeat(count(MAX_JOBS)) {
        val task = VoiceTask(
            readUTF(), readUTF(), readUTF(), VoiceKind.valueOf(readUTF()), readInt(), readLong(),
            VoiceState.valueOf(readUTF()), readLong(), readInt(), readLong(), string(), string(), string(), string(), string(),
        )
        if (!audioPattern.matches(task.id + ".pcmse")) throw VoiceStoreException("CORRUPT")
        val digest = readUTF()
        val audioBytes = count(48_000 * 2 * 20)
        val audioKey = if (audioBytes == 0) byteArrayOf() else ByteArray(KEY_BYTES).also(::readFully)
        val fence = readUTF()
        val events = MutableList(count(MAX_EVENTS)) {
            VoiceEvent(readLong(), VoiceState.valueOf(readUTF()), readLong())
        }
        index.jobs.add(VoiceRecord(task, digest, audioKey, audioBytes, fence, events))
    }
    if (available() != 0) throw VoiceStoreException("CORRUPT")
    index
}
