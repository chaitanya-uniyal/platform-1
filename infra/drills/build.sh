#!/usr/bin/env bash
# Initiative 2, Phase 8: builds the COMMITTED code for the failure drills, outside the editor's reach (VS Code's Java
# extension compiles into the repository's target/ and has written broken classes there): a detached git worktree of
# HEAD, `mvn package` without tests, and the discount-service image tagged with the commit. Prints the exports the
# drills read, so:
#   eval "$(infra/drills/build.sh <worktree-dir> [commit])"     (default HEAD; an earlier commit for a before/after pair)
# Logs: <worktree-dir>.build.log. An existing worktree in <worktree-dir> is moved to the commit (it must be clean).
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
WT="${1:?usage: build.sh <worktree-dir> [commit]}"
SHA=$(git -C "$REPO" rev-parse --short "${2:-HEAD}")
LOG="$WT.build.log"
export JAVA_HOME=$(/usr/libexec/java_home -v 21)

if [[ -d "$WT/.git" || -f "$WT/.git" ]]; then
  git -C "$WT" checkout -q --detach "$SHA" >&2
else
  git -C "$REPO" worktree add -q --detach "$WT" "$SHA" >&2
fi
(cd "$WT" && mvn -B package -DskipTests -Djacoco.skip=true > "$LOG" 2>&1) || { echo "build failed, see $LOG" >&2; exit 1; }
grep -q "BUILD SUCCESS" "$LOG" || { echo "build did not succeed, see $LOG" >&2; exit 1; }
IMAGE="platform1/discount-service:$SHA"
docker build -q --build-arg GIT_SHA="$SHA" -t "$IMAGE" "$WT/discount-service" > /dev/null
echo "export APP_IMAGE=$IMAGE"
echo "export APP_JAR=$WT/discount-service/target/discount-service-0.1.0-SNAPSHOT.jar"
echo "export TOOLKIT_JAR=$WT/migration-toolkit/target/migration-toolkit-0.1.0-SNAPSHOT.jar"
echo "export BUILD_SHA=$SHA"
