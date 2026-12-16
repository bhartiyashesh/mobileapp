#!/bin/sh
# Host-only. Requires Java 17, kotlinc 2.5, curl and FFmpeg with lavfi/flite.
set -eu
model=${1:?Pass the official vosk-model-small-en-us-0.15.zip as the only argument}
test -r "$model"
here=$(CDPATH='' cd "$(dirname "$0")" && pwd)
repo=$here/../..
src=$here/../src/main/kotlin/life/harness/voice
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fetch() {
    target=$tmp/${1##*/}
    curl -fsSL "https://repo.maven.apache.org/maven2/$1" -o "$target"
    if command -v sha256sum >/dev/null; then
        printf '%s  %s\n' "$2" "$target" | sha256sum -c -
    else
        printf '%s  %s\n' "$2" "$target" | shasum -a 256 -c -
    fi
}
fetch com/alphacephei/vosk/0.3.45/vosk-0.3.45.jar 9e38e96e4448a41d889bb254b2f8424945554945c6e77e1cd97a3d8633fac2ba
fetch net/java/dev/jna/jna/5.18.1/jna-5.18.1.jar 260c4b1e22b1db9e110ee441c4f13ce115f841fa48c41d78750986214b395557
fetch org/json/json/20250517/json-20250517.jar 3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796
fetch org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.11.0/kotlinx-coroutines-core-jvm-1.11.0.jar d1d75aa01dffbb4d1c520e67e4c4e7f5f6174718e7cb4632412503f2f0e604fa
cp="$tmp/kotlinx-coroutines-core-jvm-1.11.0.jar:$tmp/vosk-0.3.45.jar:$tmp/jna-5.18.1.jar:$tmp/json-20250517.jar"
ffmpeg -loglevel error -f lavfi -i "flite=text='Call me tomorrow morning':voice=slt" \
    -ac 1 -ar 16000 -f s16le "$tmp/full.pcm"
ffmpeg -loglevel error -f s16le -ar 16000 -i "$tmp/full.pcm" -ac 1 -ar 8000 -f s16le "$tmp/narrow.pcm"
# Exercise the lossy codec independently of Bluetooth and the Android audio endpoint.
for file in full narrow; do
    hz=16000
    if [ "$file" = narrow ]; then hz=8000; fi
    ffmpeg -loglevel error -f s16le -ar "$hz" -ac 1 -i "$tmp/$file.pcm" -c:a libspeex -quality 5 "$tmp/$file.spx"
    ffmpeg -loglevel error -i "$tmp/$file.spx" -ar "$hz" -ac 1 -f s16le "$tmp/$file.decoded.pcm"
done
kotlinc "$src/VoiceFailure.kt" "$src/EnglishModel.kt" "$src/LocalDecoder.kt" \
    "$repo/harness-core/src/commonMain/kotlin" "$repo/harness-data/src/jvmCommonMain/kotlin" \
    "$repo/harness-runtime/src/main/kotlin/life/harness/runtime/TaskEngine.kt" \
    "$repo/harness-runtime/host/SpeechQueue.kt" "$here/DecodeCheck.kt" -cp "$cp" -include-runtime -d "$tmp/check.jar"
java -cp "$tmp/check.jar:$cp" life.harness.voice.DecodeCheckKt \
    "$model" "$tmp/test" "$tmp/full.decoded.pcm" "$tmp/narrow.decoded.pcm"
