#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if command -v mvn >/dev/null 2>&1; then MAVEN=mvn
elif [[ -n "${MAVEN_HOME:-}" && -x "$MAVEN_HOME/bin/mvn" ]]; then MAVEN="$MAVEN_HOME/bin/mvn"
else echo 'Maven 3.9+ is required (install it or set MAVEN_HOME to IntelliJ bundled Maven).' >&2; exit 1; fi
"$MAVEN" -version
"$MAVEN" clean install "$@"
