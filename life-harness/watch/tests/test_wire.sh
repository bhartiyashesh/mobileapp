#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
cc=${CC:-cc}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 tests/wire_vectors.py > "$tmp/wire_vectors.h"
set -- -std=c99 -Wall -Wextra -Werror -Wpedantic -Wshadow -Wstrict-prototypes \
    -Wconversion -Wsign-conversion -Wmissing-prototypes -Isrc/c "-I$tmp" \
    src/c/harness_wire.c src/c/harness_json.c tests/wire_test.c
"$cc" "$@" -Os -o "$tmp/wire_test"
"$tmp/wire_test"
if [ "${SANITIZE:-0}" = 1 ]; then
    if [ "$(uname -s)" = Linux ]; then set -- "$@" -no-pie; fi
    "$cc" "$@" -O1 -g -fno-omit-frame-pointer -fsanitize=address,undefined \
        -fno-sanitize-recover=all -o "$tmp/wire_sanitized"
    "$tmp/wire_sanitized"
fi
