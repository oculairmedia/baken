#!/usr/bin/env bash
# Linux; nightly-2026-04-22 and the NDK in ANDROID_NDK_HOME (27 or newer). Pass android or host and an output directory.
set -euo pipefail
here=$(dirname "$(realpath "$0")")
mkdir -p "$2"
cd "$2"
rev=8bd09632c250f84f52153f9a3393c2b67b28cbce
curl --proto '=https' --proto-redir '=https' -fsSL "https://codeload.github.com/freyavoiceai/miskal/tar.gz/$rev" -o source.tar.gz
printf '%s  source.tar.gz\n' 8e4fca91a77c6d2f34f28b1a9dbea92be970f1919d137751c0ddbd57a9f85bce | sha256sum -c -
tar xf source.tar.gz
cd "miskal-$rev"
export CARGO_SLOT_LOCAL=1
if [[ $1 == android ]]; then
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
    # Enable the intrinsic API only. ISA selection stays runtime guarded in kernels.rs.
    export RUSTFLAGS='-Zcrate-attr=feature(stdarch_neon_dotprod) -C link-arg=-Wl,-z,max-page-size=16384 -C strip=symbols'
    if [[ -n ${CI:-} ]]; then
        cargo build --target aarch64-linux-android --locked --lib --release
    else
        cargo-slot build --target aarch64-linux-android --locked --lib --release
    fi
    so=libmiskal.so
    "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER" -shared -fPIC -Os -s -Iinclude "$here/bridge.c" \
        target/aarch64-linux-android/release/liblct_engine.a -Wl,--exclude-libs,ALL,--gc-sections,-z,max-page-size=16384 \
        -Wl,--no-undefined -ldl -lm -llog -o "$so"
    readelf -lW "$so" | awk '$1=="LOAD" {n++; if ($NF!="0x4000") exit 1} END {if(!n) exit 1}'
    wc -c "$so"
    mkdir -p ../arm64-v8a
    cp "$so" ../arm64-v8a/
else
    # Override upstream x86-64-v3; kernels.rs dispatches accelerated kernels at runtime.
    export RUSTFLAGS='-C target-cpu=x86-64'
    if [[ ${RUNNER_OS:-} == Windows ]]; then
        # Git Bash finds coreutils' /usr/bin/link before MSVC's link.exe. MSVC first, as for baken_core.
        PATH="$(dirname "$(command -v cl.exe)"):$PATH"
        export PATH
    fi
    if [[ -n ${CI:-} ]]; then cargo build --release --locked --lib; else cargo-slot build --release --locked --lib; fi
    if [[ $1 == desktop ]]; then
        bash "$here/link.sh"
        exit
    fi
    url=https://huggingface.co/freyavoice/miskal-en/resolve/498b3147c4750e775a09d7de59778cbc600a9b82
    for file in miskal-en.fry spm-en-1024-v1.model; do curl --proto '=https' --proto-redir '=https' -fsSLO "$url/$file"; done
    sha256sum -c "$here/weights.sha256"
    cc -Iinclude "$here/smoke.c" -Ltarget/release -llct_engine -o smoke
    LD_LIBRARY_PATH=target/release ./smoke "${PCM:?Set PCM to the research pcm directory}"/{0,1,2}
    jdk=${JAVA_HOME:-$(dirname "$(dirname "$(realpath "$(command -v javac)")")")}
    cc -shared -fPIC -Iinclude -I"$jdk/include" -I"$jdk/include/linux" "$here/bridge.c" \
        -Ltarget/release -llct_engine -o libmiskal.so
    javac -d . "$here/MiskalJni.java"
    LD_LIBRARY_PATH=target/release java -Xcheck:jni -Djava.library.path=. ca.oculair.baken.data.voice.plugin.MiskalJni "$PCM"/{0,1,2}
fi
