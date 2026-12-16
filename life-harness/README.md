# Life Harness · Developer preview

The first working loop takes a pasted meeting transcript to a private draft, lets the reader inspect the source behind each claim and answers questions from selected text. The watch app demonstrates the same interaction with a fixed meeting while the phone and watch transport is tested on a host.

## Try it locally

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

The synthetic meeting has hand-edited summaries. Other inputs use excerpts, English classification rules and lexical search. Drafts cover up to 40 passages and disclose omissions. The app uses memory only. Reset, exit, activity recreation or process loss discards work. Pasting or copying can involve the OS clipboard. Use non-sensitive material. No app account, model, recording, network service, background execution or export permission is required.

## Android and iOS

The optional Android target uses a separate debug package, life.harness.preview, and declares no device or internet permissions of its own. It does not load stock app startup, Firebase configuration or watch pairing. The release variant is disabled. Use SDK 37 and JDK 17 with ANDROID_HOME set. The isolated build avoids unrelated upstream services.

~~~sh
./gradlew -p life-harness/android :harness-core:jvmTest :harness-android:assembleDebug
~~~

In a fully provisioned Core Devices workspace, the equivalent opt-in command is `./gradlew -PlifeHarness=true :harness-android:assembleDebug`. Without that property the root project excludes all three modules. The KMP libraries also declare iOS targets. No iOS launcher or signing is included.

## Watch, test peer and firmware

[Watch instructions](watch/README.md) cover the foreground app, controls, offline slide preview and SDK. There is no live Bluetooth service in the phone build. The test peer speaks the protocol to a separate executable compiled from the watch sources. It checks five messages and 13 frames in both directions.

~~~sh
sh life-harness/watch/tests/test_app.sh
sh life-harness/watch/tests/test_wire.sh
sh life-harness/interop/test_exchange.sh
~~~

The C checks need a C11 compiler and Python 3. Interop also needs JDK 17 and kotlinc 2.5 on PATH. The firmware policy lives in the separate PebbleOS development tree. Neither the stock launcher nor its button mappings have been modified.

## Integration boundary

| Package | Responsibility |
| --- | --- |
| harness-core | Revision-scoped sources, claims, draft view models, local answers, bounds checking, binary frames and strict JSON |
| harness-ui | Shared Compose screens, source navigation, explicit opt-in to a second document, work cleared on replacement |
| harness-android | Isolated Android debug launcher |
| life-harness/desktop | JVM host, UI session tests and core tests |
| life-harness/watch | Stock foreground C application for flint and emery |
| life-harness/interop | Host-only peer and byte-for-byte integration test |

Before enabling real commands, implement durable job and revocation storage (A2), then register a gated companion for the app UUID with libpebble3's CompanionAppLifecycleManager. Reuse its per-app channel and AppMessageService. Never start a second inbound collector. Persist request identity and the job in one transaction before acknowledging. The current fixture-only peer must stay out of device builds. Verify reconnect, cancellation, replays, stock pairing and battery on hardware before enabling any global controls.

To roll back, omit the opt-in flag and remove the separate preview apps. The source additions require no stock database migration or firmware update. No provider grant or external account is created.
