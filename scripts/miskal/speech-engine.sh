stage_engine() {
    local build="$RUNNER_TEMP/speech-build" lib=libmiskal.so
    if [[ $RUNNER_OS == Windows ]]; then lib=miskal.dll; fi
    if [[ ! -s $SPEECH_CACHE/$lib ]]; then
        if [[ $platform == android ]]; then
            rustup toolchain install nightly-2026-04-22 --profile minimal --target aarch64-linux-android
            export RUSTUP_TOOLCHAIN=nightly-2026-04-22
        fi
        bash scripts/miskal/build.sh "$platform" "$build"
        mkdir -p "$SPEECH_CACHE"
        if [[ $platform == android ]]; then build="$build/arm64-v8a"; fi
        cp "$build/$lib" "$SPEECH_CACHE/"
    fi
    cp "$SPEECH_CACHE/$lib" "$dest/"
    if [[ $platform == android ]]; then
        speech_elf "$dest/$lib"
    else
        local verify="$PWD/scripts/miskal/verify.sh"
        mkdir -p "$RUNNER_TEMP/speech-check"
        cp "$SPEECH_CACHE/$lib" "$RUNNER_TEMP/speech-check/"
        (cd "$RUNNER_TEMP/speech-check" && bash "$verify")
    fi
}
