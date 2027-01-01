#!/usr/bin/env bash
# Run inside the pinned source tree after cargo build.
set -euo pipefail
here=$(dirname "$(realpath "$0")")
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(realpath "$(command -v javac)")")")}
if [[ ${RUNNER_OS:-} == Windows ]]; then
    jdk=$(cygpath -m "$jdk") # cl.exe gets its arguments unconverted
    MSYS2_ARG_CONV_EXCL='*' cl.exe /LD /O2 /MD /Iinclude "/I$jdk/include" "/I$jdk/include/win32" \
        "$(cygpath -w "$here/bridge.c")" target/release/lct_engine.lib /link /OUT:miskal.dll \
        ws2_32.lib userenv.lib ntdll.lib bcrypt.lib advapi32.lib kernel32.lib user32.lib synchronization.lib
    cp miskal.dll ../
else
    cc -shared -fPIC -Os -s -Iinclude -I"$jdk/include" -I"$jdk/include/linux" "$here/bridge.c" \
        target/release/liblct_engine.a -Wl,--exclude-libs,ALL,--gc-sections,--no-undefined -ldl -lm -lpthread -o ../libmiskal.so
fi
