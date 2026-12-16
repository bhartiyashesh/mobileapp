#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
set -- -std=c11 -Wall -Wextra -Werror -pedantic -Isrc/c -Itests/host
if [ "${SANITIZE:-0}" = 1 ]; then
    set -- "$@" -fsanitize=address,undefined -fno-omit-frame-pointer -no-pie
fi
"${CC:-cc}" "$@" tests/app_test.c src/c/life_ui.c src/c/demo_bridge.c \
    src/c/harness_json.c src/c/harness_wire.c -o "$scratch/watch-test"
"$scratch/watch-test"
