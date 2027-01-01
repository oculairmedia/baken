#!/usr/bin/env bash
set -euo pipefail
src=$(dirname "$(realpath "$0")")
model=${MODEL:-/opt/baken/research/stt-20270101/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8}
pcm=${PCM:-/opt/baken/research/ondevice-speech-20270101/pcm}
if [[ ! -d $model || ! -f $pcm/0 ]]; then
    printf 'Skipping Parakeet: provide MODEL and PCM directories.\n'
    exit 0
fi
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$model"/{*.onnx,tokens.txt} "$work/"
for extra in "$model"/*.weights "$model"/ort.config; do
    if [[ -f $extra ]]; then cp "$extra" "$work/"; fi
done
if [[ -n ${LIBS:-} ]]; then
    cp "$LIBS"/*.so "$work/"
else
    bash "$src/build.sh" Linux "$work"
fi
javac -d "$work" "$src/ParakeetJni.java"
cd "$work"
java -Xcheck:jni -Djava.library.path=. ca.oculair.baken.data.voice.plugin.ParakeetJni "$pcm"/{0..39}
