package life.harness.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Main-thread controller for one short note. Request RECORD_AUDIO separately. Call discard
 * on pause, focus loss and disposal. No restart, background service or disk recording.
 */
class PhoneRecorder(context: Context) {
    private companion object {
        // An old Activity's discard and a replacement Activity's start can overlap.
        val usingInput = AtomicBoolean(false)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(AudioManager::class.java)
    private var active: PcmCapture? = null

    val isRecording: Boolean get() = active != null

    /** On success the caller owns the buffer and must wipe it after encrypted enqueue. */
    fun start(
        maxSeconds: Int = 20,
        onCaptured: (ByteArray) -> Unit,
        onFailure: (VoiceFailure) -> Unit,
    ) {
        checkMain()
        if (active != null) return onFailure(VoiceFailure.BUSY)
        if (maxSeconds !in 1..20) return onFailure(VoiceFailure.INVALID_PCM)
        val manager = audio ?: return onFailure(VoiceFailure.RECORDER)
        val session = PcmCapture(maxSeconds)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener({ change ->
                if (change < 0) session.interrupted = true
            }, main)
            .build()
        if (!usingInput.compareAndSet(false, true)) return onFailure(VoiceFailure.BUSY)
        var record: AudioRecord? = null
        var focused = false
        try {
            validate(manager)
            if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                fail(VoiceFailure.BUSY)
            }
            focused = true
            val min = AudioRecord.getMinBufferSize(
                PcmCapture.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (min <= 0) fail(VoiceFailure.RECORDER)
            val source = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .apply { if (Build.VERSION.SDK_INT >= 30) setPrivacySensitive(true) }
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(PcmCapture.RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(min, PcmCapture.BYTES_PER_SECOND / 2))
                .build()
            record = source
            if (source.state != AudioRecord.STATE_INITIALIZED) fail(VoiceFailure.RECORDER)
            source.startRecording()
            validate(manager, source)
            active = session
            Thread({
                var failure: VoiceFailure? = null
                val pcm = try {
                    session.capture(
                        read = { buffer, offset, size ->
                            source.read(buffer, offset, size, AudioRecord.READ_NON_BLOCKING)
                        },
                        now = SystemClock::elapsedRealtime,
                        waitForSamples = { Thread.sleep(10) },
                        checkInput = { validate(manager, source) },
                    )
                } catch (e: Exception) {
                    failure = e.failure()
                    null
                } finally {
                    release(source, manager, request)
                }
                if (!main.post {
                    if (active !== session || session.discarded) {
                        pcm?.fill(0)
                        return@post
                    }
                    active = null
                    when {
                        session.interrupted -> {
                            pcm?.fill(0)
                            onFailure(VoiceFailure.INTERRUPTED)
                        }
                        pcm == null -> onFailure(failure ?: VoiceFailure.RECORDER)
                        else -> onCaptured(pcm)
                    }
                }) pcm?.fill(0)
            }, "harness-note").start()
        } catch (e: Exception) {
            active = null
            release(record, manager, if (focused) request else null)
            onFailure(e.failure())
        }
    }

    fun stop() {
        checkMain()
        active?.finish = true
    }

    fun discard() {
        checkMain()
        active?.discarded = true
        active = null
    }

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper())

    private fun validate(manager: AudioManager, record: AudioRecord? = null) {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail(VoiceFailure.PERMISSION)
        }
        if (manager.mode != AudioManager.MODE_NORMAL || manager.isMicrophoneMute ||
            record != null && record.recordingState != AudioRecord.RECORDSTATE_RECORDING ||
            Build.VERSION.SDK_INT >= 29 && record?.activeRecordingConfiguration?.isClientSilenced == true
        ) fail(VoiceFailure.INTERRUPTED)
    }

    private fun release(record: AudioRecord?, manager: AudioManager, request: AudioFocusRequest?) {
        try { record?.stop() } catch (_: RuntimeException) { /* input may already be gone */ }
        try { record?.release() } catch (_: RuntimeException) { /* always abandon focus */ }
        if (request != null) {
            try { manager.abandonAudioFocusRequest(request) } catch (_: RuntimeException) { /* best effort */ }
        }
        usingInput.set(false)
    }

    private fun Exception.failure() = when (this) {
        is VoiceException -> reason
        is SecurityException -> VoiceFailure.PERMISSION
        is InterruptedException -> VoiceFailure.INTERRUPTED
        else -> VoiceFailure.RECORDER
    }
}
