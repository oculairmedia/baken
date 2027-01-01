#!/usr/bin/env bash
set -euo pipefail
source scripts/speech/native.sh
platform=desktop
dest=$(dirname "$CORE")
if [[ -n ${ABI:-} ]]; then
    platform=android
    dest="$OUT/$ABI"
    export ANDROID_NDK_HOME=$ANDROID_NDK_LATEST_HOME
elif [[ $RUNNER_OS == Windows ]]; then
    speech_msvc
fi
mkdir -p "$dest"
for descriptor in scripts/*/speech-engine.sh; do
    (
        engine=$(basename "$(dirname "$descriptor")")
        export SPEECH_CACHE="$RUNNER_TEMP/speech-engines/$engine"
        source "$descriptor"
        stage_engine
        wc -c "$SPEECH_CACHE"/*
        gzip -9c "$SPEECH_CACHE"/* | wc -c
    )
done
