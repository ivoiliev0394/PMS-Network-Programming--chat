#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p out
mapfile -d '' sources < <(find chat-common/src/main/java chat-server/src/main/java chat-client-console/src/main/java chat-tests/src/main/java -name '*.java' -print0)
javac --release 21 -encoding UTF-8 -d out "${sources[@]}"
java -cp out labnet.demo.Demo all
