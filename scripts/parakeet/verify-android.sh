#!/usr/bin/env bash
# Verify actual ELF dependencies and exported methods, even on cache hits.
set -euo pipefail
bin=${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin
source "$(dirname "$0")/../speech/native.sh"
speech_elf "$1/libparakeet.so" libsherpa-onnx-c-api.so
speech_elf "$1/libsherpa-onnx-c-api.so" libonnxruntime.so
exports=$("$bin/llvm-nm" -D --defined-only "$1/libparakeet.so")
for method in load decode release; do
    grep -q " T Java_ca_oculair_baken_data_voice_plugin_ParakeetJni_${method}$" <<< "$exports"
done
# AArch64 passes the API number to GetApi in w0. Fail closed on a new calling sequence.
"$bin/llvm-objdump" -d "$1/libsherpa-onnx-c-api.so" | awk '
    /bl[[:space:]].*<OrtGetApiBase@plt>/ { calls++; pending=1; next }
    pending && /ldr[[:space:]]+x0, \[x0, #0x8\]/ { calls--; pending=0 } # GetVersionString
    pending && /mov[[:space:]]+w0, #0x16[[:space:]]/ { matched++; pending=0 }
    pending && /blr[[:space:]]/ { exit 1 }
    END { if (!calls || matched != calls) exit 1 }
'
