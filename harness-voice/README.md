# Offline voice notes on Android

The phone recorder and the watch receiver feed the same decoder. A voice note is a short utterance of up to 20 seconds. The module runs entirely on the phone after the user supplies the English model. It never starts its own download, starts the microphone for a watch upload, or switches to hosted speech recognition.

## Install the speech model

1. Download the [official small US English Vosk model](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip). Leave the ZIP intact. The [model catalog](https://alphacephei.com/vosk/models) lists its license and language.
2. In Life Harness, select the model ZIP with the Android document picker. Allow about 115 MB free for the first import. The verified unpacked model occupies about 71 MB.
3. The importer checks the 41,205,931-byte ZIP against SHA-256 `30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498` before parsing. It extracts only fixed paths under the app's no-backup directory. A per-file hash check runs before each native load. A missing or invalid model requires explicit re-import.

The model is separate from the source and APK. Model import uses a user-selected stream. No storage permission is needed.

## Integrate

- Use one `PhoneRecorder` per active foreground controller. Declare and obtain `RECORD_AUDIO` before starting from an explicit user action. The callback and all controller calls run on the main thread. Draw a recording indicator immediately. Stop finalizes an utterance and discard drops it. Call `discard()` on navigation away, focus loss, pause and disposal.
- Phone capture requests transient exclusive audio focus. It stops on focus loss, call mode, permission loss, mute, Android client silencing where supported, invalid input or stalled reads. An error or discard never saves an unfinished recording. The recorder never restarts automatically.
- The callback delivers signed mono 16 kHz PCM16, little-endian. Save on an IO thread through the encrypted job store and clear the byte array in a finally block. A callback alone is not a durable receipt. The 20-second capture buffer occupies up to 640,000 bytes in memory, plus a temporary copy during delivery. This design excludes long meetings.
- From an IO worker, pass the real sample rate and PCM to `OfflineVoice.transcribe`. The decoder accepts 8 or 16 kHz for 0.1 to 20 seconds. It linearly interpolates 8 kHz watch samples to the model's 16 kHz rate in 100 ms blocks. All utterance endpoints are collected. An empty result returns `VoiceFailure.NO_SPEECH`. Display text for review before any user action. Speaker attribution and word timing are unavailable in this version.
- Only `VoiceException.reason.name` is a supported diagnostic. Do not log speech, notes, audio, input URIs or native errors. Never treat a transcript as permission to send a message.

## Verify

From the mobileapp root with JDK 17 and Android API 37 installed, run the Android library checks.

~~~sh
./gradlew -p life-harness/android :harness-voice:testDebugUnitTest :harness-voice:assembleDebug
~~~

For an independent Linux x86-64 decoder smoke test, install JDK 17, kotlinc 2.5, curl and FFmpeg with flite and libspeex. Pass the official ZIP downloaded above.

~~~sh
sh harness-voice/host/check.sh /path/to/vosk-model-small-en-us-0.15.zip
~~~

This script fetches checksum-pinned JVM test dependencies from Maven Central. It generates a synthetic sentence with flite, passes it through a Speex round trip at 16 and 8 kHz, then sends the decoded samples through the real session, encrypted queue and production Kotlin decoder. It checks for two command words after reopening the queue, creates a slide draft, verifies a sourced answer and deletes the note. It also exercises silence, invalid re-import and model tampering. It uses the desktop Vosk 0.3.45 native runtime. Android packages Vosk 0.3.75 and JNA 5.18.1.

On a physical Android device, repeat in airplane mode. Verify permission denial and withdrawal, sound interruptions, Home and Back while recording, the timer cutoff, silent speech, insufficient storage and reopening a queued note after process death. Verify actual watch audio separately on both target watches. A host decode cannot establish mobile microphone quality, lifecycle delivery, power draw or Android native loading.
