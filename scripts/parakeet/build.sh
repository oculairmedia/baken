#!/usr/bin/env bash
set -euo pipefail
src=$(dirname "$(realpath "$0")")
source "$src/../speech/native.sh"
mkdir -p "$2"
out=$(realpath "$2")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
options=(-DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=OFF)
if [[ $1 == Windows ]]; then
    # Git Bash also ships a link.exe. Select MSVC for Ninja and the JNI link.
    speech_msvc
    options+=(-DCMAKE_C_COMPILER=cl.exe -DCMAKE_CXX_COMPILER=cl.exe
        -DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreadedDLL
        # Upstream picks the runtime by this name, which only Visual Studio generators set, not Ninja.
        -DCMAKE_VS_PLATFORM_NAME=x64)
elif [[ $1 == android ]]; then
    # Link against the app's existing runtime. Upstream Android binaries require API 26.
    curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.22.0/onnxruntime-android-1.22.0.aar -o ort.aar
    printf '%s  ort.aar\n' 04a4617a9c797cf49225595e45b5546081cb34c86ac817581141577d3b7dbfe2 | sha256sum -c -
    unzip -q ort.aar 'headers/*' jni/arm64-v8a/libonnxruntime.so
    export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$work/headers" SHERPA_ONNXRUNTIME_LIB_DIR="$work/jni/arm64-v8a"
    options=(-DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=ON
        -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME:?}/build/cmake/android.toolchain.cmake"
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON)
fi
curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 https://codeload.github.com/k2-fsa/sherpa-onnx/tar.gz/refs/tags/v2.0.4 -o src.tar.gz
printf '%s  src.tar.gz\n' f3688e5c97c6f2bf8cfd2bcfb4740005373a281054663162c52b026eebca2de1 | sha256sum -c -
# Only what is compiled: the example apps hold symlinks that tar cannot create on Windows.
tar xf src.tar.gz sherpa-onnx-2.0.4/{CMakeLists.txt,cmake,sherpa-onnx}
cp sherpa-onnx-2.0.4/sherpa-onnx/c-api/c-api.h .
cmake -S sherpa-onnx-2.0.4 -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
    "${options[@]}" -DSHERPA_ONNX_USE_STATIC_CRT=OFF \
    -DSHERPA_ONNX_BUILD_C_API_EXAMPLES=OFF -DSHERPA_ONNX_ENABLE_{PORTAUDIO,WEBSOCKET,BINARY,TTS,SPEAKER_DIARIZATION,GPU}=OFF
cmake --build build --target sherpa-onnx-c-api --parallel 3
printf '%s  c-api.h\n' 584fab7e0a2e5efc2655fcf181f5949bf2fb506fbec0994c042cdf57b3ed277b | sha256sum -c -
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(realpath "$(command -v javac)")")")}
if [[ $1 == Windows ]]; then
    cp build/_deps/onnxruntime-src/lib/onnxruntime.dll "$out/"
    cp "$(find build -name sherpa-onnx-c-api.dll -print -quit)" "$out/"
    cp "$(find build -name sherpa-onnx-c-api.lib -print -quit)" .
    jdk=$(cygpath -m "$jdk")
    MSYS2_ARG_CONV_EXCL='*' cl.exe /LD /O2 /MD /I. "/I$jdk/include" "/I$jdk/include/win32" \
        "$(cygpath -w "$src/bridge.c")" sherpa-onnx-c-api.lib /link /OUT:parakeet.dll
    cp parakeet.dll "$out/"
    for dll in "$out"/*.dll; do
        MSYS2_ARG_CONV_EXCL='*' dumpbin.exe /dependents "$(cygpath -w "$dll")"
    done
elif [[ $1 == android ]]; then
    speech_strip android \
        -o "$out/libsherpa-onnx-c-api.so" build/lib/libsherpa-onnx-c-api.so
    "${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang" \
        -I. -shared -fPIC -Os -s "$src/bridge.c" -L"$out" -lsherpa-onnx-c-api -Wl,-z,max-page-size=16384 -o "$out/libparakeet.so"
    bash "$src/verify-android.sh" "$out"
else
    cp build/_deps/onnxruntime-src/lib/libonnxruntime.so "$out/"
    speech_strip Linux -o "$out/libsherpa-onnx-c-api.so" build/lib/libsherpa-onnx-c-api.so
    cc -I. -I"$jdk/include" -I"$jdk/include/linux" -shared -fPIC -Os -s "$src/bridge.c" \
        -L"$out" -lsherpa-onnx-c-api -Wl,-rpath,'$ORIGIN' -o "$out/libparakeet.so"
fi
