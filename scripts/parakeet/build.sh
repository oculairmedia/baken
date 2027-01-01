#!/usr/bin/env bash
set -euo pipefail
src=$(dirname "$(realpath "$0")")
mkdir -p "$2"
out=$(realpath "$2")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
if [[ $1 == android ]]; then
    curl -fsSL --retry 3 https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-v2.0.4-android.tar.bz2 -o lib.tar.bz2
    printf '%s  lib.tar.bz2\n' f173fd0253aba5a2258816a72dc2789e34f9a7ac27d29994e347adb9bdfe7305 | sha256sum -c -
    tar xf lib.tar.bz2
    curl -fsSL --retry 3 https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v2.0.4/sherpa-onnx/c-api/c-api.h -o c-api.h
else
    curl -fsSL --retry 3 https://codeload.github.com/k2-fsa/sherpa-onnx/tar.gz/refs/tags/v2.0.4 -o src.tar.gz
    printf '%s  src.tar.gz\n' f3688e5c97c6f2bf8cfd2bcfb4740005373a281054663162c52b026eebca2de1 | sha256sum -c -
    tar xf src.tar.gz
    cp sherpa-onnx-2.0.4/sherpa-onnx/c-api/c-api.h .
    cmake -S sherpa-onnx-2.0.4 -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
        -DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=OFF -DSHERPA_ONNX_USE_STATIC_CRT=OFF \
        -DSHERPA_ONNX_BUILD_C_API_EXAMPLES=OFF -DSHERPA_ONNX_ENABLE_{PORTAUDIO,WEBSOCKET,BINARY,TTS,SPEAKER_DIARIZATION,GPU}=OFF
    cmake --build build --target sherpa-onnx-c-api --parallel 3
fi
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
elif [[ $1 == android ]]; then
    lib=$(find . -path '*/arm64-v8a/libsherpa-onnx-c-api.so' -print -quit)
    cp "$lib" "$out/"
    "${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang" \
        -I. -shared -fPIC -Os -s "$src/bridge.c" -L"$out" -lsherpa-onnx-c-api -Wl,-z,max-page-size=16384 -o "$out/libparakeet.so"
else
    cp build/_deps/onnxruntime-src/lib/libonnxruntime.so "$out/"
    strip -o "$out/libsherpa-onnx-c-api.so" build/lib/libsherpa-onnx-c-api.so
    cc -I. -I"$jdk/include" -I"$jdk/include/linux" -shared -fPIC -Os -s "$src/bridge.c" \
        -L"$out" -lsherpa-onnx-c-api -Wl,-rpath,'$ORIGIN' -o "$out/libparakeet.so"
fi
