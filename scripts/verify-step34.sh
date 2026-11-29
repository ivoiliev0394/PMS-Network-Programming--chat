#!/usr/bin/env bash
set -euo pipefail
: "${PMS_TEST_DB_URL:?Missing PMS_TEST_DB_URL}" "${PMS_TEST_DB_USER:?Missing PMS_TEST_DB_USER}" "${PMS_TEST_DB_PASSWORD:?Missing PMS_TEST_DB_PASSWORD}"
[[ "${PMS_TEST_DB_RESET:-}" == YES ]] || { echo 'Set PMS_TEST_DB_RESET=YES only for disposable pms_chat_test.' >&2; exit 1; }
exec bash "$(dirname "$0")/check-with-maven.sh"
