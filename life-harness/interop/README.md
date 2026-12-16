# Voice exchange on a host

From the mobileapp checkout run `sh life-harness/interop/test_exchange.sh` with a C11 compiler, JDK 17 and Kotlin/JVM 2.5. The command compiles the C watch bridge, Kotlin session and JVM encrypted queue. It uses anonymous pipes, synthetic PCM, a fresh AES key and a temporary directory. It exercises no physical microphone, Bluetooth radio, speech recognizer or cloud account.

The legacy demo checks 13 frames against frozen vectors. The voice test exchanges 33 delivered frames. A simulated Up hold starts a note, a Down hold followed by Back discards a request, and a second Down hold starts an Ask clip. It intentionally drops the last receipt. Both peers reopen with a fresh session. The watch sends one lookup, receives the original commit acknowledgment and opens no new stream. Each store operation reopens the encrypted files. The test claims both persisted tasks, checks decrypted PCM and saves an explicitly synthetic transcript fixture.

## Foreground voice-v1 contract

Use AppMessage key 1 with a single byte array. The v1 header, fragmentation and CRC rules are unchanged. HELLO uses 32-byte frames. Other frames use 96 bytes. Both directions start at sequence 1. Control messages from the watch are limited to 256 bytes after reassembly. The adapter checks the paired source, active app, pinned package and permissions. A CRC, random session ID, request ID or transport ACK cannot authorize recording.

| Sender | Message | Effect |
| --- | --- | --- |
| Phone, then watch | HELLO with role, limit 96, lastSeen 0 and the sole capability voice-v1 | Bind a fresh nonzero session. No recording starts. |
| Watch | REQUEST with requestId and op note or ask | A deliberate hold reserves a new counter. The source identity comes exclusively from the adapter. |
| Phone | STATUS with requestId and state armed | Accept a single stream. The watch must still be awaiting this exact request in the foreground. |
| Audio endpoint | WatchMicrophone stream | Admit PCM after app and grant checks. A successful setup or EOF alone creates no task. |
| Watch | CANCEL with requestId | Drop uncommitted PCM and signal CANCELLED. Drain the old stream before admitting another. |
| Watch | REQUEST with requestId and op finish | Middle confirms the clip. A complete, nonempty audio EOF is required as well. Either may arrive first. |
| Phone | RECEIPT with requestId, job, event 1 and state queued | The local audio and task committed. This replays the initial event only. Review later processing on the phone. |
| Watch | REQUEST with original requestId and op lookup | On reattachment only the original scoped receipt or a redacted error is returned. Lookup cannot arm audio. |
| Phone | ERROR with requestId and code | Never display a save or transcription success from this message. |

The ID format is `v-<session>-<counter>` with canonical nonzero decimal UInt values. A new hold consumes a fresh counter even after a refusal. A replay can read an existing receipt but cannot arm another recording. Job handles use at most 48 ASCII letters, digits, underscores or hyphens. No transcript, raw samples, provider identifier or private label belongs in these frames.

## Bounds and recovery

- Serialize callbacks within the companion. Arm, incomplete control message and a pending half of the Finish/EOF pair each expire after 15 seconds. A stopped connection invalidates the whole session.
- Use signed little-endian mono PCM16 at 8 or 16 kHz. Accept at most 20 seconds for a note and 12 for Ask. The extra five seconds on the stream timer allow for transport latency. Byte limits still apply.
- The debug watch path stages one bounded clip in memory, up to 640,000 bytes. A right-sized copy can briefly coexist with this buffer and store-owned copies. Wipe staging and borrowed buffers on release. A crash before commit loses the unconfirmed clip. No receipt is generated. Production work remains for the two-second ring and encrypted incremental writer specified for longer recordings.
- Abort on failed decode, lost permission, malformed samples, overflow or incomplete EOF. Save and lookup recheck source access through the host store. Any missing, failed or ambiguous commit requires phone review. Never restart the mic to repair a missing acknowledgment.
