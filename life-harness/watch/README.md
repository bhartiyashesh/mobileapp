# Life Harness for Pebble

A stock foreground watch app for Pebble Time 2 (emery) and Pebble 2 Duo (flint). Start it from the app launcher. Your existing face, launcher and firmware stay in place. Every launch starts at the fuzzy clock. No launch argument, focus change or reconnection submits a task.

## On the watch

The clock rounds to the nearest five minutes. At 8:55 it reads “getting / on for / **nine**”. It uses the watch's local time and a minute subscription. It has no seconds animation, background worker, vibration or microphone permission.

| At the clock | Tap | Hold for 450 ms |
| --- | --- | --- |
| Back | Exact time for five seconds. Tap again to exit. | Song ID information, disabled |
| Up | Up next, showing the sample meeting | Voice note information, disabled |
| Middle | Menu | No dedicated action |
| Down | Doing | Ask for a private slide draft |

For an offline walkthrough, hold Down and press Middle on **Preview locally**. Use Up and Down to page through the title and five claims from the synthetic 24-minute *Product review*. Each claim shows its speaker and recording position. Back returns to the clock. Middle → Sample slides also works without a peer. These pages are a fixed synopsis of m01 revision 1. No meeting audio or provider account is used.

## Build and test

Use the Pebble SDK 4.44 with its ARM toolchain. Run these commands from the directory containing package.json.

~~~sh
pebble build
sh tests/test_wire.sh
sh tests/test_app.sh
~~~

The host tests require a C compiler, shell and Python 3. Set SANITIZE=1 for AddressSanitizer and UndefinedBehaviorSanitizer. In a ptrace sandbox, set ASAN_OPTIONS=detect_leaks=0 if LeakSanitizer cannot attach. The application tests use callback doubles for transport, timeouts and storage. They cover every minute of the day, buttons, link timing, rejection, gaps, stale replies, recovery and write failures. They do not simulate a display or radio.

The stock build produces one PBW with two platform binaries. Before a device trial, check both screen sizes for clipping, long-press conflicts and exact-time expiry. Verify focus loss returns to the clock. Battery impact is unmeasured.

## Demo bridge

The phone peer currently lives in Kotlin tests only. Normal installs remain in offline mode. App UUID is 49b98d22-b8cf-47e9-89e4-069b72cbc715. The watch consumes AppMessage dictionary key 1 with a single byte array.

1. A test phone starts a nonzero session with HELLO sequence 1. Both directions use 32-byte values for HELLO. The demo requires the demo-m01 capability, limit 96 and lastSeen 0. A completed echo enables the demo for one request. A local preview opened before that point stays local.
2. Open Ask and deliberately press **Send demo**. The watch persists a counter and attempt before sending sequence 2. The only operation is slides on handle e7, bound exclusively to the fixture. A transport ACK leaves Doing in the waiting state.
3. A matching queued receipt for event 1 clears the pending marker. Only the matching job's event 2 can show **Demo ready**. An event gap directs the user to the phone. Terminal states close the session. Peer labels never appear on screen.
4. Without a receipt for 20 seconds, a new handshake allows one confirmed retry with the same request ID. A second unresolved attempt blocks further sends for review. The fixture has no reconciliation endpoint. Only the counter and unconfirmed attempts survive restart. There is no durable watch history.

The wire layer reassembles up to 2,048 bytes with a 15-second inactivity expiry. CRC32 detects corruption. Production still needs peer authentication, authorized source selection, durable phone receipts, status recovery and a real phone transport. No external edits, sharing, generated tools or microphone streams are enabled.
