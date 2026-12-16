package life.harness.live

public enum class VoiceIntent { NOTE, ASK }

/**
 * Bound to one authorized owner, paired device and trusted app by the connection
 * owner. A revocation or tombstone must fail closed, including during a retry.
 */
public interface VoiceStore {
    /** Return the same opaque job handle after reconnect, or null for an unknown request. */
    public suspend fun lookup(requestId: String): String?

    /**
     * Atomically persist the private clip and its task, unique by source and requestId.
     * Return a stable 1..48 character ASCII [A-Za-z0-9_-] handle only after commit.
     * [pcm] is borrowed signed little-endian 16-bit mono and wiped when this call ends.
     * Never log or retain the borrowed instance. Recheck grants inside the transaction.
     */
    public suspend fun save(requestId: String, intent: VoiceIntent, sampleRate: Int, pcm: ByteArray): String
}
