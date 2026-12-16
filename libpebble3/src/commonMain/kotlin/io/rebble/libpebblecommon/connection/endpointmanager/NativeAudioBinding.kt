package io.rebble.libpebblecommon.connection.endpointmanager

import io.rebble.libpebblecommon.connection.CompanionApp
import io.rebble.libpebblecommon.connection.ConnectedPebble
import io.rebble.libpebblecommon.connection.NativeAudioCompanion
import io.rebble.libpebblecommon.connection.NativeAudioRegistration
import io.rebble.libpebblecommon.connection.PebbleBleIdentifier
import io.rebble.libpebblecommon.connection.PebbleBtClassicIdentifier
import io.rebble.libpebblecommon.connection.bt.isBonded
import io.rebble.libpebblecommon.connection.bt.isBondedClassic
import io.rebble.libpebblecommon.connection.endpointmanager.audio.AudioStreamTarget
import io.rebble.libpebblecommon.connection.nativeAudioRegistration
import io.rebble.libpebblecommon.disk.pbw.PbwApp
import io.rebble.libpebblecommon.js.CompanionAppDevice
import io.rebble.libpebblecommon.plugin.PluginPermissions
import io.rebble.libpebblecommon.services.appmessage.AppMessageData
import io.rebble.libpebblecommon.services.appmessage.AppMessageResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.RawSource
import kotlinx.io.buffered
import kotlinx.io.readByteArray
import okio.ByteString.Companion.toByteString
import kotlin.uuid.Uuid

private const val MAX_PBW = 1_048_576
private const val FRAME_KEY = 1
private const val MAX_FRAME = 240

/** Check the complete cached package before reading its manifest. */
internal fun NativeAudioRegistration.acceptsArchive(running: Uuid, source: () -> RawSource): Boolean {
    if (running != uuid || !lifetime.isActive) return false
    return source().buffered().use {
        !it.request(MAX_PBW + 1L) && it.readByteArray().toByteString().sha256().hex() == pbwSha256
    }
}

internal suspend fun nativeAudioBinding(
    running: Uuid,
    pbw: PbwApp,
    device: CompanionAppDevice,
    scope: CoroutineScope,
): NativeAudioBinding? {
    val registration = nativeAudioRegistration.value ?: return null
    if (registration.uuid != running) return null
    val deviceId = device.identifier.asString
    val fw = device.watchInfo.runningFwVersion
    if (deviceId.isBlank() || fw.isRecovery || fw.major < 4 ||
        (fw.major == 4 && (fw.minor < 44 || (fw.minor == 44 && fw.patch < 3)))) return null

    val trusted = try {
        withContext(Dispatchers.IO) {
            // Use only an existing bond. Never initiate pairing or scan here.
            val bonded = when (val peer = device.identifier) {
                is PebbleBleIdentifier -> isBonded(peer)
                is PebbleBtClassicIdentifier -> isBondedClassic(peer)
                else -> false
            }
            bonded && registration.acceptsArchive(running) { pbw.source() } &&
                !pbw.hasPKJS && pbw.info.manifestVersion >= 2 && pbw.info.plugin == null &&
                Uuid.parse(pbw.info.uuid) == running &&
                device.watchInfo.platform.watchType.codename in pbw.info.targetPlatforms &&
                pbw.info.usesPermissions.any { it.name == PluginPermissions.WATCH_MICROPHONE && it.plugin == null }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
    if (!trusted || !registration.lifetime.isActive) return null
    val endpoint = try {
        registration.open(deviceId)
    } catch (_: Exception) {
        null
    } ?: return null
    return NativeAudioBinding(registration, endpoint, device, scope)
}

/** Only the lifecycle manager collects device.inboundAppMessages. */
internal class NativeAudioBinding(
    registration: NativeAudioRegistration,
    private val endpoint: NativeAudioCompanion,
    private val transport: ConnectedPebble.AppMessages,
    parent: CoroutineScope,
) : CompanionApp, AudioStreamTarget {
    override val uuid = registration.uuid
    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    val active: Boolean get() = lifetime.isActive
    private val scope = CoroutineScope(parent.coroutineContext + lifetime)
    private val sender = Mutex()
    private class QueuedFrame(val bytes: ByteArray, val acknowledged: CompletableDeferred<Unit>)
    private val frames = Channel<QueuedFrame>(8)

    init {
        val detach = registration.lifetime.invokeOnCompletion { lifetime.cancel() }
        lifetime.invokeOnCompletion {
            detach.dispose()
            frames.cancel()
        }
    }

    override suspend fun start(incomingAppMessages: Flow<AppMessageData>) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                incomingAppMessages.collect { message ->
                    val frame = frameFrom(message)
                    val queued = frame?.takeIf { endpoint.accepts(it) }?.let {
                        QueuedFrame(it, CompletableDeferred())
                    }
                    if (queued != null && frames.trySend(queued).isSuccess) {
                        transport.sendAppMessageResult(AppMessageResult.ACK(message.transactionId))
                        queued.acknowledged.complete(Unit)
                    } else {
                        transport.sendAppMessageResult(AppMessageResult.NACK(message.transactionId))
                    }
                }
            } catch (_: Exception) {
                // Never forward arbitrary host exceptions to the app's crash logger.
            } finally {
                lifetime.cancel()
            }
        }
        scope.launch {
            try {
                endpoint.run(frames.receiveAsFlow().map {
                    it.acknowledged.await()
                    it.bytes
                }, ::send)
            } catch (_: Exception) {
                // Peer and transport failures terminate this launch. No automatic replay.
            } finally {
                lifetime.cancel()
            }
        }
    }

    private fun frameFrom(message: AppMessageData): ByteArray? {
        if (message.uuid != uuid || message.data.size != 1 || message.tupleCount != 1) return null
        val bytes = when (val value = message.data[FRAME_KEY]) {
            is ByteArray -> value
            is UByteArray -> value.asByteArray()
            else -> return null
        }
        return bytes.takeIf { it.size in 1..MAX_FRAME }?.copyOf()
    }

    private suspend fun send(frame: ByteArray): Boolean = sender.withLock {
        if (!lifetime.isActive || frame.size !in 1..MAX_FRAME) return false
        val id = transport.transactionSequence.next()
        val result = transport.sendAppMessage(AppMessageData(id, uuid, mapOf(FRAME_KEY to frame.copyOf())))
        result is AppMessageResult.ACK && result.transactionId == id
    }

    override suspend fun streamAudio(
        sampleRate: Int,
        pcm: Flow<ByteArray>,
        onReady: suspend () -> Unit,
    ): Boolean = supervisorScope {
        if (!lifetime.isActive) return@supervisorScope false
        // Keep the stock permission coroutine as parent. Closing the app or
        // uninstalling the registration also cancels this particular stream.
        val stream = async(start = CoroutineStart.LAZY) {
            val guardedPcm = pcm.onEach { lifetime.ensureActive() }.onCompletion {
                if (it == null) lifetime.ensureActive()
            }
            endpoint.streamAudio(sampleRate, guardedPcm) {
                lifetime.ensureActive()
                onReady()
            }
        }
        val detach = lifetime.invokeOnCompletion { stream.cancel() }
        try {
            stream.await()
        } catch (_: CancellationException) {
            ensureActive()
            false
        } catch (_: Exception) {
            false
        } finally {
            detach.dispose()
        }
    }

    override suspend fun stop() {
        lifetime.cancelAndJoin()
    }
}
