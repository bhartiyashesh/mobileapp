# Life Harness for Pebble

Life Harness 0.3.0 is a foreground app for Pebble Time 2 (`emery`) and Pebble 2 Duo (`flint`). Opening it from the app launcher shows the fuzzy clock. Installing the PBW preserves the selected watch face and system shortcuts.

## On the watch

The clock rounds local time to five minutes. At 8:55 it reads “getting / on for / **nine**”. It subscribes to minute ticks. Only the live recording and confirmation countdowns use second ticks. There is no background worker, always-on listening or vibration.

| At the clock | Tap | Hold for 450 ms with a voice peer |
| --- | --- | --- |
| Back | Exact time for five seconds. Tap again to exit. | Song ID information, service unavailable |
| Up | Up next, showing a sample meeting | Record a voice note |
| Middle | Menu | No dedicated action |
| Down | Doing, including the latest capture result | Record a spoken Ask |

### From the system watch face

With the matching Life Harness firmware and PBW installed, choose **Settings → Life Harness → Voice keys → Confirm**. Hold **Up** to open Voice Note or **Down** to open Ask. On compatible stock firmware, assign Life Harness as the long-press shortcut for each desired button instead. The app accepts only a Quick Launch reported as a hold of Up or Down.

An offline launch opens the clock. A connected shortcut shows **Connecting** while waiting for a fresh voice handshake, permission from the companion and microphone startup. Press **Back** to cancel. All three steps must finish within four seconds of app startup. Losing focus, disconnecting or timing out cancels the shortcut. Reconnecting cannot resume it. An unresolved save takes priority over starting another capture.

### Capture and review

1. Use the Life Harness companion with the watch paired, the matching PBW authorized and microphone permission granted. Enable the companion before launching the watch app. The voice path uses [Pebble's raw microphone API](https://developer.repebble.com/guides/events-and-services/microphone/) and a native phone receiver in [harness-ble](../../harness-ble). Generic phone installations without this receiver show the offline experience.
2. Hold **Up** for a note or **Down** for Ask, then release. Wait for **RECORDING** before speaking. **Connecting** means the phone or microphone has yet to confirm readiness.
3. Press **Middle** to stop and save. Press **Back** to discard before requesting a save. The watch stops the mic automatically after 19.5 seconds for a note or 11.5 seconds for Ask. This leaves 500 ms of headroom under the phone's 20 s and 12 s limits. At **MIC OFF**, press Middle within 10 seconds to save. An unanswered prompt discards the clip.
4. **Saved locally** confirms the phone stored the clip and queued a task. Review transcription and task progress on the phone. No transcript, generated answer or full task history appears on the watch. A transport acknowledgment alone cannot show success.

Before save, focus loss discards the capture and returns to the clock. Connection loss, app exit and microphone interruption also stop the stream. The watch stores no audio. While saving, returning to the clock leaves the save request in progress. Tap Down to check the result. **No receipt** means the save outcome is uncertain. Check the phone before recording again. If the companion restarts, close and reopen the watch app for a fresh handshake.

### Offline and demo

With no negotiated voice peer, holding Up shows connection help. With neither peer, holding Down opens a local demo. Press Middle on **Preview locally**, then Up or Down to read six pages from the synthetic *Product review* meeting. Back returns to the clock. Middle → Sample slides works with or without a phone. The title and five cited claims are a fixed synopsis of m01 revision 1.

## Build and test

Use Pebble SDK 4.44 with its ARM toolchain and firmware supporting microphone streaming. The PBW uses manifest version 2 with `WatchMicrophone`. Run from this directory.

~~~sh
pebble build
sh tests/test_wire.sh
sh tests/test_app.sh
sh ../interop/test_exchange.sh
~~~

The C tests require a compiler, shell and Python 3. Set `SANITIZE=1` for AddressSanitizer and UndefinedBehaviorSanitizer. Where LeakSanitizer cannot attach, set `ASAN_OPTIONS=detect_leaks=0`. The interop script also needs the Kotlin/JVM toolchain described in the [project guide](../README.md).

Host tests use callback doubles for the microphone, transport, timers and storage. They exercise launch reasons, buttons, gestures, the shortcut deadline, stale callbacks, startup errors, timer failure, discard during startup, an early arm, early receipts, explicit finish, interruption, write failure, full-width IDs and single-attempt recovery. The interop test drives the C watch logic against Kotlin through serialized AppMessage values. These checks do not measure physical microphone timing, Bluetooth reliability or battery impact.

The PBW includes both platform binaries. A new build can change the package digest. Pair it with a companion configured for the SHA-256 of the exact trusted PBW. For Life Harness firmware shortcuts, also verify the firmware's pinned SHA-256 against each platform's `pebble-app.bin` inside that bundle. Verify permission refusal, button conflicts, screen clipping under the mic banner, disconnection before and after save, transcription and idle battery use on both physical targets before release.

## Wire and persistence

The app UUID is `49b98d22-b8cf-47e9-89e4-069b72cbc715`. AppMessage dictionary key 1 carries a single byte array. The phone opens a nonzero session with HELLO sequence 1. Both peers use 32-byte HELLO frames, `limit=96`, `lastSeen=0` and exactly one supported profile. After echo acknowledgment each direction increments its own sequence. The wire layer reassembles up to 2,048 bytes with a 15-second inactivity expiry. CRC32 detects corruption. Authorization belongs to the companion.

### Voice profile

- `voice-v1` carries control messages only. Audio travels separately through `mic_stream_to_phone_start`. The app calls `mic_stream_to_phone_stop` synchronously on local stop.
- The watch persists a monotonic counter before REQUEST `note` or `ask`. The ID is `v-<session>-<counter>`, with both values unsigned decimal. A matching STATUS `armed` and the final outbound acknowledgment are both required to start. The SDK's started callback enables the live indicator. Startup and response timers are bounded to 10 seconds per stage.
- Discard sends CANCEL when possible. No clip can be committed without a matching REQUEST `finish` and a completed audio stream on the phone. The watch writes a pending marker before sending finish. A matching RECEIPT requires a valid job handle, event 1 and state `queued`.
- Watch persistence key 102 holds a single 16-byte marker containing the counter, pending session, lookup-attempt flag and Ask flag. If a receipt is lost, the next negotiated session issues one `lookup` for the old ID. The watch never replays a recording or a finish. An unresolved lookup leaves **No receipt** for phone review. A new deliberate recording replaces the old marker.

### Legacy fixture profile

The test-only `demo-m01` peer supports one confirmed `slides` operation on the synthetic handle `e7` per session. A local preview opened before negotiation stays local. A queued receipt for event 1 clears the pending attempt. Only the matching job's event 2 can show **Demo ready**. A gap sends the user to the phone. After 20 seconds without a receipt, a new handshake permits one user-confirmed retry with the same ID. A second unresolved attempt blocks further demo sends. Only the counter and unconfirmed attempts survive restart under key 101.
