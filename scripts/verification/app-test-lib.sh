#!/usr/bin/env bash
# Shared runner for the TripRush application gates (unit, integration, critical).
# Pinned inputs: JDK 21 toolchain, Gradle 8.14.5 wrapper checksum, dependency locks, SHA-256 verification metadata.
# Usage: run_app_tests <gate> <needs-docker:yes|no> <gradle -P tag selector>
# The harness reads the copied JUnit XML and rejects zero tests, failures and skips.
set -euo pipefail

run_app_tests() {
    local gate="$1" needs_docker="$2" selector="$3"
    if [[ -z "${TRIPRUSH_JUNIT_DIR:-}" || ! -d "${TRIPRUSH_JUNIT_DIR}" ]]; then
        echo "$gate: TRIPRUSH_JUNIT_DIR must name an existing directory" >&2
        exit 2
    fi
    local java21="${TRIPRUSH_JAVA21_HOME:-}"
    if [[ -z "$java21" && -x /usr/libexec/java_home ]]; then
        java21="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    fi
    if [[ -z "$java21" || ! -x "$java21/bin/java" ]]; then
        echo "$gate: JDK 21 not found (set TRIPRUSH_JAVA21_HOME)" >&2
        exit 3
    fi
    if [[ "$needs_docker" == yes ]] && ! docker info >/dev/null 2>&1; then
        echo "$gate: Docker is not available" >&2
        exit 4
    fi
    cd "$(dirname "${BASH_SOURCE[0]}")/../.."
    export JAVA_HOME="$java21"
    # cleanTest keeps the XML limited to this selection; an up-to-date test task would copy stale results.
    ./gradlew --console=plain --no-daemon cleanTest test "$selector"
    cp build/test-results/test/TEST-*.xml "$TRIPRUSH_JUNIT_DIR"/
}
