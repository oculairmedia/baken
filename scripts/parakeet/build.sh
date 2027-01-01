#!/usr/bin/env bash
set -euo pipefail
src=$(dirname "$(realpath "$0")")
mkdir -p "$2"
out=$(realpath "$2")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
case "$1" in
    android) variant=android; hash=f173fd0253aba5a2258816a72dc2789e34f9a7ac27d29994e347adb9bdfe7305 ;;
    Windows) variant=win-x64-shared-MD-Release-no-tts-lib; hash=ef80beb418fa56d12c5863397848de3b3dd4fac1e61b7f8dc682174f1ea30ae4 ;;
    Linux) variant=linux-x64-shared-no-tts-lib; hash=dcf27991f0c4becbc631087df6bb7459ebd9a87cbf7d92d5fbd4c77a7ba61293 ;;
    *) exit 1 ;;
esac
curl -fsSL --retry 3 "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-v2.0.4-$variant.tar.bz2" -o lib.tar.bz2
curl -fsSL --retry 3 https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v2.0.4/sherpa-onnx/c-api/c-api.h -o c-api.h
printf '%s  lib.tar.bz2\n' "$hash" | sha256sum -c -
printf '%s  c-api.h\n' 584fab7e0a2e5efc2655fcf181f5949bf2fb506fbec0994c042cdf57b3ed277b | sha256sum -c -
tar xf lib.tar.bz2
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(realpath "$(command -v javac)")")")}
if [[ $1 == Windows ]]; then
    cp */lib/{sherpa-onnx-c-api,onnxruntime}.dll "$out/"
    cp */lib/sherpa-onnx-c-api.lib .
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
    cp */lib/lib{onnxruntime,sherpa-onnx-c-api}.so "$out/"
    cc -I. -I"$jdk/include" -I"$jdk/include/linux" -shared -fPIC -Os -s "$src/bridge.c" \
        -L"$out" -lsherpa-onnx-c-api -Wl,-rpath,'$ORIGIN' -o "$out/libparakeet.so"
fi
