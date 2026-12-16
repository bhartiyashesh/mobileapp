package io.rebble.libpebblecommon.connection

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.uuid.Uuid

/**
 * Trusted in-process endpoint for one foreground launch on one paired watch.
 * [accepts] is a nonblocking envelope check. A transport ACK means that a frame
 * entered our bounded queue, never that work finished or storage succeeded.
 */
public interface NativeAudioCompanion {
    public fun accepts(frame: ByteArray): Boolean

    /** One ordered stream of key-1 byte arrays. A failed send ends this session. */
    public suspend fun run(incoming: Flow<ByteArray>, send: suspend (ByteArray) -> Boolean)

    /** Decoded PCM16 LE mono, subject to the normal WatchMicrophone grant. */
    public suspend fun streamAudio(
        sampleRate: Int,
        pcm: Flow<ByteArray>,
        onReady: suspend () -> Unit,
    ): Boolean
}

/**
 * One optional host-owned registration. Install before opening the watch app.
 * Only a known native PBW on a Bluetooth connection may reach [open]. Returning
 * null denies the session. Removing a registration invalidates current sessions.
 */
public fun installNativeAudioCompanion(
    uuid: String,
    pbwSha256: String,
    open: (deviceId: String) -> NativeAudioCompanion?,
): () -> Unit {
    require(pbwSha256.length == 64 && pbwSha256.all { it in '0'..'9' || it in 'a'..'f' })
    val registration = NativeAudioRegistration(Uuid.parse(uuid), pbwSha256, open)
    check(nativeAudioRegistration.compareAndSet(null, registration)) {
        "A native audio companion is already installed"
    }
    return {
        registration.lifetime.cancel()
        nativeAudioRegistration.compareAndSet(registration, null)
    }
}

internal class NativeAudioRegistration(
    val uuid: Uuid,
    val pbwSha256: String,
    val open: (String) -> NativeAudioCompanion?,
) {
    val lifetime = Job()
}

internal val nativeAudioRegistration = MutableStateFlow<NativeAudioRegistration?>(null)
