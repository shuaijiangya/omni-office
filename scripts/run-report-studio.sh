#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 or newer before running Report Studio}"
export PATH="$JAVA_HOME/bin:$PATH"
maven="${MVN_BIN:-mvn}"
args=()
if [[ -n "${MAVEN_REPO_LOCAL:-}" ]]; then
  args+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL")
fi
"$maven" "${args[@]}" -version
"$maven" "${args[@]}" -q -pl report-studio -am -DskipTests package
exec "$JAVA_HOME/bin/java" -Djava.awt.headless=true -Djava.net.useSystemProxies=true \
  -jar report-studio/target/report-studio.jar "$@"
