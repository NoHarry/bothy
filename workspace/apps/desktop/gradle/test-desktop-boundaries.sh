#!/usr/bin/env bash
# Exercise an otherwise unused configuration without changing a product build file.
set -euo pipefail
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -f "$scratch/negative.init.gradle" "$scratch/output"; rmdir "$scratch"' EXIT
cat >"$scratch/negative.init.gradle" <<'GRADLE'
gradle.projectsEvaluated {
    def tui = gradle.rootProject.project(':bothy-tui')
    def probe = tui.configurations.create('testForbiddenRuntime')
    tui.dependencies.add(probe.name, 'cc.noharry:agent-runtime:1.0.0-SNAPSHOT')
    tui.dependencies.add(probe.name, tui.project(':bothy-desktop-tools'))
}
GRADLE
if ./gradlew -I "$scratch/negative.init.gradle" checkDesktopBoundaries >"$scratch/output" 2>&1; then
    echo "Boundary check accepted a forbidden direct dependency" >&2
    exit 1
fi
grep -F 'TUI direct dependency on agent-runtime via testForbiddenRuntime' "$scratch/output"
grep -F 'TUI direct dependency on bothy-desktop-tools via testForbiddenRuntime' "$scratch/output"
