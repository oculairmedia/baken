#!/usr/bin/env bash
# Sourced by staging and by the cache-key step. The pinned runtime rejects cl.exe.
set -euo pipefail
if [[ $RUNNER_OS == Windows ]]; then
    msvc=$(dirname "$(command -v cl.exe)")
    export PATH="$msvc:$PATH"
    printf 'MSVC tools %s: %s, %s\n' "$VCToolsVersion" "$(command -v cl.exe)" "$(command -v link.exe)"
    vsbin="$(cygpath -u "$VSINSTALLDIR")/VC/Tools/Llvm/x64/bin"
    compiler=
    for candidate in "$vsbin/clang-cl.exe" "$(command -v clang-cl.exe || true)"; do
        [[ -x $candidate ]] || continue
        printf 'Checking %s\n' "$candidate"
        "$candidate" --version
        # Test the actual STL pairing, not just the LLVM major version.
        if printf '#include <vector>\n' | "$candidate" -TP -Zs -std:c++20 - 2>&1; then
            compiler=$(cygpath -m "$candidate")
            break
        fi
    done
    if [[ -z $compiler ]]; then
        printf '::error::No compatible x64 clang-cl for MSVC %s. Install VS C++ Clang tools (Clang 22+ for 14.52).\n' "$VCToolsVersion" >&2
        exit 1
    fi
    printf 'Using %s\n' "$compiler"
elif [[ ${platform:-} == android ]]; then
    "$ANDROID_NDK_LATEST_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" --version
    c++ --version
else
    c++ --version
fi
