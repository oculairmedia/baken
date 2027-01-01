#!/usr/bin/env bash
set -euo pipefail
platform=$1
source scripts/neutts/compiler.sh
dest=$2
root=$RUNNER_TEMP/neutts-$platform
src=$root/src
bin=$root/build
mkdir -p "$dest" "$src"
flags=()
name=libneutts
suffix=so
if [[ $RUNNER_OS == Windows ]]; then
    src=$(cygpath -m "$src")
    bin=$(cygpath -m "$bin")
    dest=$(cygpath -m "$dest")
    flags=(-DCMAKE_C_COMPILER="$compiler" -DCMAKE_CXX_COMPILER="$compiler")
    name=neutts
    suffix=dll
fi
cache="$RUNNER_TEMP/neutts-lib"
libs=("$name.$suffix" "${name}_bridge.$suffix")
if [[ $platform == desktop ]]; then libs+=("${name}_cpu.$suffix"); fi
build_native() {
    git -C "$src" init -q
    git -C "$src" fetch --depth=1 https://github.com/neuphonic/neutts.git dfd1c3c88297c190f69ca6b7f7b3431373a211fa
    git -C "$src" checkout --detach FETCH_HEAD
    git -C "$src" submodule update --init --recursive
    if [[ $platform == android ]]; then
        export ANDROID_NDK="$ANDROID_NDK_LATEST_HOME" ANDROID_API=26
        export ICU_WORK_DIR="$root/icu"
        # ICU's CMake path executes a target tool; upstream's cross build uses host tools instead.
        if [[ ! -f $ICU_WORK_DIR/android-arm64-trimmed/BUILD.txt ]]; then
            bash "$src/runtime/src/runtime/text/icu/build_icu.sh" --target android-arm64 --jobs 4
        fi
        if ! command -v cmake >/dev/null; then
            export PATH="${ANDROID_NDK%/ndk/*}/cmake/3.22.1/bin:$PATH"
        fi
        flags=(-DNORMALISER_ICU_PREFIX="$ICU_WORK_DIR/android-arm64-trimmed" -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=26 -DANDROID_STL=c++_static)
    fi
    cmake -S scripts/neutts -B "$bin" -GNinja -DSOURCE="$src" -DCMAKE_BUILD_TYPE=Release "${flags[@]}"
    cmake --build "$bin" --target neutts_bridge --parallel 4
    mkdir -p "$cache"
    cp "$bin/runtime/${libs[0]}" "$bin/${libs[1]}" "$cache/"
    if [[ $platform == desktop ]]; then cp "$bin/${libs[2]}" "$cache/"; fi
    # Debug data is ten times the size of the code. The exported symbols stay.
    if [[ $platform == android ]]; then
        "$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded "$cache"/*.so
    elif [[ $RUNNER_OS == Linux ]]; then
        strip --strip-unneeded "$cache"/*.so
    fi
}
for lib in "${libs[@]}"; do
    if [[ ! -s $cache/$lib ]]; then build_native; break; fi
done
for lib in "${libs[@]}"; do
    cp "$cache/$lib" "$dest/"
    wc -c "$dest/$lib"
done
if [[ $platform == android ]]; then
    bash scripts/neutts/verify-android.sh "$dest"
else
    if [[ $RUNNER_OS == Windows ]]; then
        for lib in "${libs[@]}"; do dumpbin.exe -dependents "$dest/$lib"; done
    fi
    mkdir -p "$bin"
    javac -d "$bin" scripts/neutts/NeuNative.java
    java -Djava.library.path="$dest" -cp "$bin" ca.oculair.baken.data.voice.plugin.NeuNative
fi
