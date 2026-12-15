#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd "$(dirname "$0")/.." && pwd)"
if [[ "${1:-}" == "--serve" ]]; then
  # Keep the original command usable, but serve only the Spring Boot Studio.
  shift
  export OMNI_STUDIO_PORT="${OMNI_STUDIO_PORT:-${OMNI_OFFICE_PORT:-18149}}"
  exec "$project_dir/scripts/run-report-studio.sh" "$@"
fi
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 or newer before running AgentScope}"
export PATH="$JAVA_HOME/bin:$PATH"
maven="${MVN_BIN:-mvn}"
maven_args=(-f "$project_dir/pom.xml")
if [[ -n "${MAVEN_REPO_LOCAL:-}" ]]; then
  maven_args+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL")
fi

# Use a module-relative classpath file so each reactor project writes its own dependencies.
"$maven" "${maven_args[@]}" -version >&2
"$maven" "${maven_args[@]}" -q -pl agentscope-report -am -DskipTests \
  package dependency:build-classpath -Dmdep.outputFile=target/agentscope-classpath.txt >&2

module="$project_dir/agentscope-report/target"
exec "$JAVA_HOME/bin/java" -cp "$module/classes:$(<"$module/agentscope-classpath.txt"):$project_dir/lib/*" cn.bugstack.agentscope.ReportAgent "$@"
