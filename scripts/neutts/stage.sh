#!/usr/bin/env bash
set -euo pipefail
platform=$1
dest=$2
root=$RUNNER_TEMP/neutts-$platform
src=$root/src
bin=$root/build
mkdir -p "$dest" "$src"
git -C "$src" init -q
git -C "$src" fetch --depth=1 https://github.com/neuphonic/neutts.git dfd1c3c88297c190f69ca6b7f7b3431373a211fa
git -C "$src" checkout --detach FETCH_HEAD
git -C "$src" submodule update --init --recursive
flags=()
name=libneutts
suffix=so
if [[ $platform == android ]]; then
    export ANDROID_NDK="$ANDROID_NDK_LATEST_HOME" ANDROID_API=26
    export ICU_WORK_DIR="$root/icu"
    # ICU's CMake path executes a target tool; upstream's cross build uses host tools instead.
    bash "$src/runtime/src/runtime/text/icu/build_icu.sh" --target android-arm64 --jobs 4
    if ! command -v cmake >/dev/null; then
        export PATH="${ANDROID_NDK%/ndk/*}/cmake/3.22.1/bin:$PATH"
    fi
    flags=(-DNORMALISER_ICU_PREFIX="$ICU_WORK_DIR/android-arm64-trimmed" -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=26 -DANDROID_STL=c++_static)
elif [[ $RUNNER_OS == Windows ]]; then
    export PATH="$(dirname "$(command -v cl.exe)"):$PATH"
    src=$(cygpath -m "$src")
    flags=(-DCMAKE_C_COMPILER=clang-cl -DCMAKE_CXX_COMPILER=clang-cl)
    name=neutts
    suffix=dll
fi
cmake -S scripts/neutts -B "$bin" -GNinja -DSOURCE="$src" -DCMAKE_BUILD_TYPE=Release "${flags[@]}"
cmake --build "$bin" --target neutts_bridge --parallel 4
cp "$bin/runtime/$name.$suffix" "$bin/${name}_bridge.$suffix" "$dest/"
wc -c "$dest/$name.$suffix" "$dest/${name}_bridge.$suffix"
if [[ $platform == desktop ]]; then
    cp "$bin/${name}_cpu.$suffix" "$dest/"
    javac -d "$bin" scripts/neutts/NeuNative.java
    java -Djava.library.path="$dest" -cp "$bin" ca.oculair.baken.data.voice.plugin.NeuNative
fi
