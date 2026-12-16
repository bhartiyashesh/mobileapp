package life.harness.voice

/** The only supported diagnostic values. Do not log user text, audio, paths or native errors. */
enum class VoiceFailure {
    MODEL_MISSING, MODEL_INVALID, STORAGE, INVALID_PCM, NO_SPEECH,
    ENGINE, PERMISSION, INTERRUPTED, RECORDER, BUSY,
}

class VoiceException(val reason: VoiceFailure) : Exception(reason.name)

internal fun fail(reason: VoiceFailure): Nothing = throw VoiceException(reason)
