#!/bin/bash
# Initiative 3a, Phase 1. old_job_kill80.sh: start old-job, SIGKILL it once its log reports 4,000,000 users (80% of the
# 5,000,000), then run it again to the end: the plan's "a run fails at 80% and has to restart from zero".
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd); root=$(cd "$here/../.." && pwd); out=$here/results; mkdir -p "$out"
JAR=${JAR:-$root/refresh-pipeline/target/refresh-pipeline-0.1.0-SNAPSHOT.jar}
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
echo "START $(date '+%Y-%m-%d %H:%M:%S %Z') $(pmset -g batt | grep -o '[0-9]*%; [a-z]*')"
t0=$(date +%s)
"$JAVA_HOME/bin/java" -jar "$JAR" old-job --spring.profiles.active=local > "$out/job_kill.log" 2>&1 &
pid=$!
until grep -q "old-job: 4000000 users" "$out/job_kill.log"; do
  kill -0 $pid 2>/dev/null || { echo "job ended before 80%"; exit 1; }
  sleep 0.2
done
kill -9 $pid; wait $pid 2>/dev/null; echo "KILLED (SIGKILL) at 80% after $(( $(date +%s) - t0 )) s, exit=137"
grep -E "old-job: " "$out/job_kill.log" | tail -1 | sed -E 's/^.*old-job: /  last progress: /'
t1=$(date +%s)
"$JAVA_HOME/bin/java" -jar "$JAR" old-job --spring.profiles.active=local > "$out/job_rerun.log" 2>&1; rc=$?
echo "RERUN exit=$rc after $(( $(date +%s) - t1 )) s"
grep -E "starting|old-job: 250000 |RESULT" "$out/job_rerun.log" | sed -E 's/^.*(old-job|RESULT)/\1/'
echo "TOTAL wall for one successful cycle: $(( $(date +%s) - t0 )) s"
