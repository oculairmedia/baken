#!/usr/bin/env bash
# Run in a temporary directory containing the candidate desktop library.
set -euo pipefail
here=$(dirname "$(realpath "$0")")
url=https://huggingface.co/freyavoice/miskal-en/resolve/498b3147c4750e775a09d7de59778cbc600a9b82
for file in miskal-en.fry spm-en-1024-v1.model; do curl --proto '=https' --proto-redir '=https' -fsSLO "$url/$file"; done
sha256sum -c "$here/weights.sha256"
javac -d . "$here/MiskalJni.java"
java -Xcheck:jni -Djava.library.path=. ca.oculair.baken.data.voice.plugin.MiskalJni "$@"
