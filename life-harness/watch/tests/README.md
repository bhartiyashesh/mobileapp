# Native voice shortcut test

Use the matching PebbleOS development environment with Python 3.11+, `pbl`, `pblconsole` and `libpebble2`. Put `qemu-pebble` on PATH or supply its executable with `--qemu`. Start with a clean Life Harness QEMU firmware build and the exact PBW pinned by the build. Run from this directory.

~~~sh
python3 quick_launch_qemu.py \
    --os-root "$PEBBLE_OS" --firmware "$QEMU_BUILD" \
    --pbw "$TRUSTED_PBW" --out "$NEW_OUTPUT_DIRECTORY"
~~~

Repeat for each target using its own build and a new output directory. The test runs headless on loopback, copies the SPI flash image and disables host audio. It expects the native fuzzy face at boot and Life Harness as the seventh Settings row.

The simulated phone installs the PBW and checks that a normal launch stays idle. It enables Voice keys through Settings, checks Back cancellation, then receives Ask and Note audio frames and issues synthetic receipts. A delayed handshake must leave the microphone idle. Inspect `report.json` for input SHA-256 values and results, the PNGs for screen layout, and `qemu.log` for failures. A simulated receipt tests the watch response only. Physical microphone quality, Bluetooth, Android storage, transcription and task execution require separate tests.
