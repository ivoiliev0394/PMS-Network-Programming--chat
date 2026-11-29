#!/usr/bin/env bash
# Compatibility entry point: Step 4 requires dependencies managed by Maven.
exec bash "$(dirname "$0")/check-with-maven.sh" "$@"
