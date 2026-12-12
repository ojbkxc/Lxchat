#!/usr/bin/env bash
set -euo pipefail

mkdir -p ci-logs
log=$(mktemp "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/lxchat-debug.XXXXXX")
trap 'rm -f -- "$log"' EXIT
rm -f -- ci-logs/build-failure.txt
if ./gradlew assembleFdroidOnlineDebug --console=plain > "$log" 2>&1; then
    printf 'PASS %s\n' "${GITHUB_SHA:-unknown}" > ci-logs/build-status.txt
else
    code=$?
    printf 'FAIL %s\n' "${GITHUB_SHA:-unknown}" > ci-logs/build-status.txt
    {
        printf '#REPORT=FAIL\n#CI_SHA=%s\n#CI_REF=%s\n' "${GITHUB_SHA:-unknown}" "${GITHUB_REF:-unknown}"
        echo "====ERR_MARKERS===="
        grep -n -E 'FAILURE:|What went wrong|Execution failed for task|Caused by:|e: file:|error:|Error:|ERROR:|Could not|Cannot|not found|No such|Unresolved reference|None of the following' "$log" | head -120 || true
        echo "====MANIFEST_ERRORS===="
        grep -n -A 14 "AndroidManifest.xml Error:" "$log" | head -120 || true
        echo "====FAIL_BLOCK===="
        grep -n -A 40 "FAILURE: Build failed" "$log" | tail -45 || true
        echo "====ETASK===="
        grep -n -A 10 "Execution failed for task" "$log" | head -160 || true
        echo "====E_DIR===="
        grep -n "e: " "$log" | head -160 || true
        echo "====BOT===="
        tail -8 "$log"
    } > ci-logs/build-failure.txt
    echo "====FULL_BUILD_LOG_TAIL===="
    tail -300 "$log"
    exit "$code"
fi
