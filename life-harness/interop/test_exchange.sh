#!/bin/sh
# Host-only test. Requires a C11 compiler, JDK 17 and kotlinc 2.5.
# From the repository root run sh life-harness/interop/test_exchange.sh
# Set CC, JAVA or KOTLINC to override the executables on PATH.
set -eu
cd "$(dirname "$0")"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
watch=../watch
core=../../harness-core/src
wire=kotlin/life/harness/wire
"${CC:-cc}" -std=c11 -Wall -Wextra -Werror -pedantic \
    -I"$watch/src/c" -I"$watch/tests" -I"$watch/tests/host" \
    WatchPeer.c "$watch/src/c/life_ui.c" "$watch/src/c/demo_bridge.c" \
    "$watch/src/c/harness_json.c" "$watch/src/c/harness_wire.c" \
    -o "$scratch/watch-peer"
"${KOTLINC:-kotlinc}" Exchange.kt VoiceExchange.kt \
    ../../harness-data/src/jvmCommonMain/kotlin/life/harness/data/*.kt \
    "$core/commonMain/kotlin/life/harness/live/"*.kt "$core/commonMain/$wire/HarnessWire.kt" \
    "$core/commonMain/$wire/WireJson.kt" "$core/commonTest/$wire/WireFixtures.kt" \
    -include-runtime -d "$scratch/phone.jar"
"${JAVA:-java}" -jar "$scratch/phone.jar" "$scratch/watch-peer"
