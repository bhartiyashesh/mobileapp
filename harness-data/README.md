# Durable local work queue

This milestone supports short PCM16 notes and commands, plus local outline, slide and question jobs derived from a completed transcript. It has no network permission, hosted provider, recording trigger or export operation. The same store implementation runs on Android and the JVM. Android supplies the platform key and directory synchronization.

## Contract

- Open one store per authenticated profile and workspace with `AndroidVoiceStore.open(context, profile)`. Use an opaque, stable local ID. The default local profile is for the single-profile preview. A caller on a different account must open a distinct store.
- Run all calls on an IO dispatcher. The phone owns the source grant. A paired input must never choose its own principal. Pairing again after revocation requires a fresh local grant.
- Acknowledge capture only after `enqueue` returns. Use `find(source, requestId)` to recover a missed receipt. An identical submission returns its original job. The same key with new bytes, intent, sample rate, parent or question fails. A revoked, deleted or expired request cannot be replayed.
- Use `claim` to obtain an exclusive lease for one queued task. Wrap the lease in `use` so raw PCM is cleared on success, failure or cancellation. Renew every 20 seconds. The 60-second lease and random attempt fence reject stale results. A third abandoned attempt transitions to failed. Only a deliberate retry can restart a failed task.
- `enqueueAction` accepts one immutable, ready original source. Workers read its transcript using the parent ID. Completion verifies the same transcript and a nonempty local result. Actions never receive raw audio. Deleting the source removes its actions and invalidates all affected leases. Revocation blocks the whole grant.
- Use `list` or `read` for recovery after a restart. Each state transition increments the job's sequence and appends an event in the same atomic metadata update. The latest 32 content-free events are retained per task.

## Persistence

The pilot uses a bounded, versioned encrypted snapshot with immutable encrypted audio files. Its format is private to this module. The public Room graph for larger libraries, source revisions, grants across remote services and external outbox transactions remains separate future work. Do not open this directory with the fixture SQLite schema.

Android stores the files beneath `noBackupFilesDir` and protects each profile with a distinct AES-256 Keystore key. Both the index and every recording use fresh AES-GCM content keys. An authenticated envelope protects the index key. Recording keys reside only in the encrypted index. The job ID is authenticated with the recording. Filenames are opaque. The app does not log any transcript, question or PCM. A missing key, wrong key, corrupt index, or unknown format fails closed. Never reset these automatically.

An in-process mutex and file lock serialize each transaction. The writer syncs an encrypted temporary file, renames it atomically within one private directory, then syncs the directory. A recording is durable before the index referencing it becomes visible. An interrupted write can leave unreferenced encrypted files. Each successful open sweeps them. A crash after the index rename can leave a durable job without a delivered receipt. Retrying the same request recovers that job.

Successful transcription, deletion and expiry remove the relevant audio keys from the new index. Obsolete ciphertext is swept immediately after commit. Pending raw audio expires after 24 hours. Use `purgeExpired` from a scheduler, and every store transaction enforces this deadline. If the OS defers background work, physical cleanup waits for the next run. A wall-clock rollback before capture time conservatively expires that recording. This provides application-level deletion, with no claim of physical erasure on flash storage.

The queue caps live tasks at 64, pending PCM at 24 MiB, and an individual capture at 20 seconds for notes or 12 for commands. Transcripts are capped at 16,384 UTF-16 units, local results at 32,768 and questions at 1,024. Replay markers are never silently evicted. At 16,384 live plus deleted requests or 1,024 active plus revoked grants, new admissions fail. Existing jobs can still be removed. Long meeting audio, very large libraries and remote side effects require different storage and scheduling.

## Verification

From the mobileapp root, run `./gradlew -p life-harness/android :harness-data:jvmTest :harness-data:assemble` with an Android SDK and JDK 17. Tests exercise JVM process exit with an active claim, duplicate submission, races, simulated sync failure, expiry, deletion and revocation, action history, authentication failure, unknown format and queue capacity. Use instrumented Android hardware to verify Keystore behavior, filesystem durability, process death and scheduled cleanup on target phones.
