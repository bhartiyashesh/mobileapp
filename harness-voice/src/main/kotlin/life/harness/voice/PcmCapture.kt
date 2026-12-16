package life.harness.voice

/** One short, user-started capture. Negative/partial samples and gaps never become notes. */
internal class PcmCapture(private val maxSeconds: Int) {
    companion object {
        const val RATE = 16_000
        const val BYTES_PER_SECOND = RATE * 2
        const val BLOCK = BYTES_PER_SECOND / 10
    }

    @Volatile var interrupted = false
    @Volatile var finish = false
    @Volatile var discarded = false

    fun capture(
        read: (ByteArray, Int, Int) -> Int,
        now: () -> Long,
        waitForSamples: () -> Unit,
        checkInput: () -> Unit,
    ): ByteArray {
        if (maxSeconds !in 1..20) fail(VoiceFailure.INVALID_PCM)
        val audio = ByteArray(BYTES_PER_SECOND * maxSeconds)
        val started = now()
        var last = started
        var nextCheck = started
        var offset = 0
        try {
            while (offset < audio.size) {
                val at = now()
                if (discarded || interrupted || at - last > 500) fail(VoiceFailure.INTERRUPTED)
                if (at >= nextCheck) {
                    checkInput()
                    nextCheck = at + 100
                }
                if (finish || at >= started + maxSeconds * 1000L) break
                val count = minOf(BLOCK, audio.size - offset)
                val n = read(audio, offset, count)
                if (n !in 0..count || n % 2 != 0) fail(VoiceFailure.RECORDER)
                if (n == 0) {
                    waitForSamples()
                } else {
                    offset += n
                    last = at
                }
            }
            checkInput()
            if (discarded || interrupted) fail(VoiceFailure.INTERRUPTED)
            if (offset < BLOCK) fail(VoiceFailure.INVALID_PCM)
            // A stalled source should never look like a shorter, complete recording.
            if (now() - started > offset * 1000L / BYTES_PER_SECOND + 500) fail(VoiceFailure.INTERRUPTED)
            return audio.copyOf(offset)
        } finally {
            audio.fill(0)
        }
    }
}
