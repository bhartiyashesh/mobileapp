# Life Harness 0.3 · Developer preview

Record a short note, leave the app and return to its transcript. Open the note to make a private outline or slide draft, or to retrieve a matching passage with a source. The **Voice notes and tasks** inbox is available from Today, Doing, Library and Watch on Android. The older meeting demo remains separate and in memory.

## Choose the right build

| Target | What works in this build |
| --- | --- |
| Android phone preview (`life.harness.preview`) | Microphone, offline English transcription, encrypted Doing queue, local draft and answer jobs. No Pebble connection, Firebase, account or internet permission. |
| Opt-in debug build of the Pebble Android companion (`coredevices.coreapp`) | The same inbox in a second launcher activity. Adds a receiver on the stock app's existing paired connection. Requires physical testing. |
| [Pebble foreground app](watch/README.md) | Fuzzy time and sample slides offline. With the paired build and a negotiated session, hold Up to record a note and Down to record a question. |
| Desktop | Meeting demo, import and draft review. No microphone, watch connection or persistent voice queue. |

### Run on Android

Use JDK 17, Android SDK 37, build tools and the Gradle wrapper from the repository root. The phone preview targets Android 8.0 or newer. The isolated build avoids the unrelated services in the full companion.

~~~sh
./gradlew -p life-harness/android :harness-android:assembleDebug
~~~

1. The phone-only APK is under `harness-android/build/outputs/apk/debug/`. Open **Voice notes and tasks**. Use **Get English model** in a browser, then **Import model ZIP**. Leave the [official Vosk US English ZIP](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip) intact. Allow 160 MB free before download. The [speech module](../harness-voice/README.md) checks the archive and each extracted model file.
2. Tap **Record a note** and grant microphone permission. Tap again to begin. Stay on the recording screen. Tap **Stop and save** or let the 20-second limit save it. Back, loss of focus and interruption discard unfinished audio. No background listening.
3. Return to the voice inbox to review status and retry a failed task. Open a ready note and choose **Create an outline**, **Draft slides** or **Find a passage**. Select text to copy it. Copying puts content on the system clipboard. Local results use excerpts and word matching. They neither invoke a hosted agent nor create or send a presentation file.
4. Delete a note to remove its transcript and derived jobs. Deleting a draft leaves the original and allows a new draft to be generated. The voice inbox and the meeting demo have separate lifetimes.

### Enable the paired build

A standalone preview installation cannot pair with the watch. Use a dedicated test phone with the [full upstream Android toolchain](../README.md), including NDK, CMake, a matching Google services configuration and a reachable numeric Git tag. A checkout of a fork with no tags can fetch upstream tags with `git fetch https://github.com/coredevices/mobileapp.git --tags` after cloning with history. For local development the upstream dummy configuration can be copied into `androidApp/src/google-services.json` if that file is absent. Keep local credentials out of version control.

~~~sh
./gradlew -PlifeHarness=true :androidApp:assembleDebug
~~~

This build uses the stock package name. A store-signed app cannot be updated with the debug key. Keep a primary watch and existing app data separate from testing. Do not uninstall a working installation to bypass a signature conflict.

1. Pair through the regular Pebble interface. Use a Pebble 2 Duo (flint) or Pebble Time 2 (emery) with compatible microphone firmware at least 4.44.3. The microphone runs in the foreground PBW. The [Life Harness firmware](https://github.com/bhartiyashesh/PebbleOS/tree/life-harness/life-harness) is a separate build for native home controls.
2. Install the matching PBW through the paired companion so the cached package can be checked. The approved 0.3.0 SHA-256 is `0bb438fe743cb1b338496abf5a3adb9a234b97ee319a22da6d06c4fa357ffad6`. For a locally reviewed rebuild, run `shasum -a 256 life-harness/watch/build/life-harness.pbw` and replace the fingerprint in [PebbleStartup.kt](../harness-ble/src/main/kotlin/life/harness/ble/PebbleStartup.kt) before building the phone app. Repackaging can change the hash. For native shortcuts, update both executable pins using the [firmware build instructions](https://github.com/bhartiyashesh/PebbleOS/tree/life-harness/life-harness). The cache check cannot attest to the binary executing on the watch.
3. Open the Life Harness launcher in the paired build. Install the model in this app's sandbox. Confirm **Enable watch capture** under Pebble. A new PBW fingerprint requires fresh consent even if capture was enabled for an older build. The grant applies to compatible paired watches on this local profile. Reopen the watch app. Allow its WatchMicrophone permission through the normal Pebble flow. If the prompt times out, start a fresh recording after granting it.
4. From the open watch app, hold Up, release, wait for **Recording**, speak and press Middle to save. Back discards before save. Hold Down for a short spoken question. Review it on the phone and select a ready watch note as its source. The question is copied into that note's answer task. Removing the original question alone leaves the copy. **Saved locally** means the phone committed the audio and task. Check the phone for transcription and results.
5. With Life Harness firmware, enable **Settings → Life Harness → Voice keys** and leave Up and Down holds unassigned. An existing assignment takes priority. Compatible stock firmware can use explicit Quick Launch assignments instead. From the watchface hold Up for a voice note or Down for a spoken question. Only a matching hold can request the microphone on launch. The app allows four seconds to establish an authorized session. Wait for **Recording** before speaking. If the connection times out, start a new hold in the open watch app.
6. To roll back, disable Voice keys and remove any explicit Life Harness Quick Launch assignments. Save any notes you need before turning off watch capture in the paired build. Confirming removes notes and tasks for that grant. Remove the watch app and omit the build flag. No stock database migration, watchface replacement or global button remapping is required.

## Runtime and limits

- **B5 transport.** The optional [bridge](../harness-ble/) reuses libpebble3's per-app collector and Bluetooth bond. It checks firmware, running UUID, cached package, platform and declared permission. VoiceSessionManager enforces the current microphone grant. [Voice-v1](interop/README.md) sends control over AppMessage key 1. The standard Pebble audio endpoint carries Speex. An AppMessage ACK acknowledges only transport. A durable receipt requires both normal audio end and explicit finish. A lost receipt can be queried without recording again.
- **B6 capture.** Foreground notes only. Watch cutoffs are 19.5 seconds for notes and 11.5 seconds for questions. At automatic cutoff Middle confirms within ten seconds. The phone buffers up to 640,000 PCM bytes per 16 kHz note plus temporary copies. An interrupted, unconfirmed clip is lost. Long meetings and streaming encrypted chunks remain future work.
- **A2 storage.** A single local profile uses [an encrypted file queue](../harness-data/README.md) and Android Keystore. This bounded pilot has 64 job slots and 24 MiB of raw audio capacity. It precedes the multi-account Room schema. Each device has a separate request namespace within the watch grant. Avoid shared phones or account changes while testing. Revoke access and remove test data before switching users.
- **Doing.** [WorkManager](../harness-runtime/src/main/kotlin/life/harness/runtime/VoiceRuntime.kt) drains local jobs with exclusive leases. Reopening the launcher reconciles committed tasks after an interrupted scheduler handoff. Failed recognition is visible and manually retryable. Successful transcription removes audio. Pending clips expire after 24 hours, enforced on access and by scheduled cleanup subject to Android scheduling. No transcript or raw audio is included in scheduler input, watch receipts or cloud calls. Notes and drafts remain until deletion.
- **Scope.** No iOS recorder, ChatGPT or Google sign-in, long-form recording, unattended side effects, slide export or interception of buttons inside other apps. Upstream services and their permissions remain part of the full companion build.

## Verification

Run these independently from the repository root. C checks require C11 and Python 3. Interop needs JDK 17 and kotlinc 2.5. The speech check also uses curl, FFmpeg with flite and libspeex, and the original model ZIP. The isolated Pebble check compiles the Android receiver with the real libpebble3 sources. It does not install or pair a device.

~~~sh
./gradlew -p life-harness/android :harness-core:jvmTest :harness-data:jvmTest :harness-voice:testDebugUnitTest :harness-runtime:testDebugUnitTest :harness-android:assembleDebug
./gradlew -p life-harness/android -PwithPebble=true :harness-ble:assembleDebug :harness-ble:testDebugUnitTest
sh life-harness/watch/tests/test_app.sh
sh life-harness/watch/tests/test_wire.sh
sh life-harness/interop/test_exchange.sh
sh harness-voice/host/check.sh /path/to/vosk-model-small-en-us-0.15.zip
~~~

Physical acceptance remains open. Verify both watches on a test phone, including denial before capture, permission withdrawal, incoming calls, air gap after model setup, reconnect on both sides of a save, a process restart with a pending note, low storage and Keystore availability. Verify a single receipt per note and no receipt for discard. Check neighboring apps and ordinary pairing, audio quality, setup latency and idle battery draw. Emulators and host tests cannot measure these.

## Meeting preview on desktop

Use JDK 17 and the Gradle wrapper from the mobileapp root. The standalone desktop build compiles the same Kotlin and Compose files as the phone. It runs on a desktop with a graphical session and needs no Android SDK or provider credentials.

~~~sh
./gradlew -p life-harness/desktop test
./gradlew -p life-harness/desktop run
~~~

1. In **Today**, open Product review and choose **Make a presentation**. Confirm **Create private draft**. Step to slide 3 and follow the source to Dev at 06:21. Back restores that slide. **Doing** keeps it available for this session.
2. Ask “Who owns the battery test?” and inspect Maya's source at 21:21. Include the sample test plan to answer “What should the test include?” Remove the plan to invalidate that answer.
3. Use **Paste a transcript** for plain text, WebVTT or SRT. Try the following fictional example. Confirm replacement. Open an outline, check the original passages, then select the Markdown text to copy it.

~~~text
[02:14] Nia: We agreed to ship the offline clock first.
[06:21] Ivo: I will measure battery drain on both models.
[10:08] Nia: Should we include a second timezone?
~~~

The synthetic meeting has hand-edited summaries. Other inputs use excerpts, English classification rules and lexical search. Drafts cover up to 40 passages and disclose omissions. This separate meeting preview uses memory only. Reset, exit, activity recreation or process loss discards work. Pasting or copying can involve the OS clipboard. Use non-sensitive material. No app account, model, recording, network service, background execution or export permission is required.
