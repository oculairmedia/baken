stage_engine() {
    local target=$RUNNER_OS
    if [[ $platform == android ]]; then target=android; fi
    if [[ ! -d $SPEECH_CACHE ]]; then bash scripts/parakeet/build.sh "$target" "$SPEECH_CACHE"; fi
    if [[ $platform == android ]]; then bash scripts/parakeet/verify-android.sh "$SPEECH_CACHE"; fi
    cp "$SPEECH_CACHE"/* "$dest/"
}
