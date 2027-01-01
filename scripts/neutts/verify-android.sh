#!/usr/bin/env bash
# Run for cache hits too: both the JNI bridge and its runtime must load on 16 KiB devices.
set -euo pipefail
reader="$ANDROID_NDK_LATEST_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
for lib in "$1/libneutts.so" "$1/libneutts_bridge.so"; do
    headers=$("$reader" -h -l -d --wide "$lib")
    grep -q 'Machine:.*AArch64' <<< "$headers"
    loads=0
    while read -r kind rest; do
        case $kind in
            LOAD)
                alignment=${rest##* }
                printf '%s LOAD alignment %s\n' "$lib" "$alignment"
                ((alignment >= 16384)) || exit 1
                ((++loads))
                ;;
        esac
    done <<< "$headers"
    ((loads > 0))
    while read -r line; do
        [[ $line == *'(NEEDED)'* ]] || continue
        dep=${line##*\[}
        dep=${dep%\]}
        printf '%s NEEDED %s\n' "$lib" "$dep"
        case $dep in
            libc.so|libm.so|libdl.so|liblog.so|libandroid.so) ;;
            libneutts.so) [[ $lib == */libneutts_bridge.so ]] ;;
            *) printf 'Unexpected dependency: %s\n' "$dep" >&2; exit 1 ;;
        esac
    done <<< "$headers"
done
