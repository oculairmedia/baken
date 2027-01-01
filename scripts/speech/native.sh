#!/usr/bin/env bash
# Shared by standalone builds and by CI, including cache hits.
speech_msvc() {
    export PATH="$(dirname "$(command -v cl.exe)"):$PATH"
}

speech_strip() {
    if [[ $1 == android ]]; then
        "${ANDROID_NDK_HOME:-$ANDROID_NDK_LATEST_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" "${@:2}"
    elif [[ $1 == Linux ]]; then
        strip "${@:2}"
    fi
}

speech_elf() {
    local lib=$1 allowed=${2:-none} headers loads kind rest alignment dep
    local bin=${ANDROID_NDK_HOME:-$ANDROID_NDK_LATEST_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin
    headers=$("$bin/llvm-readelf" -hlWd "$lib")
    grep -q 'Machine:.*AArch64' <<< "$headers"
    loads=0
    while read -r kind rest; do
        if [[ $kind == LOAD ]]; then
            alignment=${rest##* }
            ((alignment >= 16384))
            ((++loads))
        elif [[ $rest == *'(NEEDED)'* ]]; then
            dep=${rest##*\[}
            case ${dep%\]} in
                libc.so|libm.so|libdl.so|liblog.so|libandroid.so|"$allowed") ;;
                *) printf 'Unexpected dependency: %s\n' "$rest" >&2; exit 1 ;;
            esac
        fi
    done <<< "$headers"
    ((loads > 0))
}
