#!/usr/bin/env bash
# Cross-platform smoke test for liven (Git Bash / Linux / macOS).
# Runs L2 and L3 flows against dependency-free fixtures; runs Gradle tests when gradle is available.
# Optional env:
#   LIVEN_JAR=/path/to/liven.jar   (default: cli/build/liven.jar)
#   JAVA=java
#   LIVEN_TEST_MVN_ARGS="--maven-arg=-s --maven-arg=/path/settings.xml ..."  (local Maven settings)
set -eo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="${LIVEN_JAR:-$ROOT/cli/build/liven.jar}"
JAVA_BIN="${JAVA:-java}"
if [ ! -f "$JAR" ]; then
  echo "liven.jar not found: $JAR (build with cli/build.sh or cli/build.ps1)" >&2
  exit 1
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/liven-smoke.XXXXXX")"
export LIVEN_HOME="$WORK/home"
export LIVEN_GRADLE_DAEMON=0
unset LIVEN_JBR_HOME LIVEN_HSA_JAR 2>/dev/null || true
mkdir -p "$LIVEN_HOME"

if ! command -v gradle >/dev/null 2>&1 && [ -x "$ROOT/tools/gradle-8.10.2/bin/gradle" ]; then
  export PATH="$ROOT/tools/gradle-8.10.2/bin:$PATH"
fi

MVN_ARGS=()
if [ -n "${LIVEN_TEST_MVN_ARGS:-}" ]; then
  for a in $LIVEN_TEST_MVN_ARGS; do MVN_ARGS+=("$a"); done
fi

PROJECTS=()
WATCH_PID=""
OUT=""
LAST=0

cleanup() {
  if [ -n "$WATCH_PID" ]; then
    kill "$WATCH_PID" >/dev/null 2>&1 || true
  fi
  for p in "${PROJECTS[@]}"; do
    "$JAVA_BIN" -jar "$JAR" stop --project "$p" >/dev/null 2>&1 || true
  done
  rm -rf "$WORK" >/dev/null 2>&1 || true
}
trap cleanup EXIT

fail() {
  echo "FAIL: $*" >&2
  if [ -f "$WORK/last.err" ]; then
    echo "--- stderr ---" >&2
    cat "$WORK/last.err" >&2
  fi
  echo "--- stdout ---" >&2
  printf '%s\n' "$OUT" >&2
  if [ -d "$LIVEN_HOME/projects" ]; then
    echo "--- state snapshot ---" >&2
    for f in "$LIVEN_HOME"/projects/*/session.json "$LIVEN_HOME"/projects/*/progress.json; do
      [ -f "$f" ] && { echo "# $f" >&2; cat "$f" >&2; echo >&2; }
    done
  fi
  exit 1
}
assert_ok() { [ "$LAST" -eq 0 ] || fail "$1 (exit $LAST)"; }
assert_exit() { [ "$LAST" -eq "$1" ] || fail "$2 (expected exit $1, got $LAST)"; }
assert_has() {
  case "$OUT" in
    *"$2"*) ;;
    *) fail "$1 missing [$2]" ;;
  esac
}
assert_file_has() {
  local f="$1" needle="$2" label="$3"
  grep -Fq -- "$needle" "$f" || { echo "--- $f ---" >&2; cat "$f" >&2; fail "$label missing [$needle]"; }
}
run_global() {
  set +e
  OUT=$("$JAVA_BIN" -jar "$JAR" "$@" 2>"$WORK/last.err")
  LAST=$?
  set -e
}
run_liven() {
  local proj="$1"; shift
  set +e
  OUT=$("$JAVA_BIN" -jar "$JAR" "$@" --project "$proj" "${MVN_ARGS[@]}" 2>"$WORK/last.err")
  LAST=$?
  set -e
}
copy_fixture() {
  local name="$1"
  DEST="$WORK/$2"
  cp -R "$ROOT/tests/fixtures/$name" "$DEST"
  PROJECTS+=("$DEST")
}
replace_in_file() {
  local f="$1" from="$2" to="$3"
  sed "s|$from|$to|g" "$f" > "$f.tmp"
  mv "$f.tmp" "$f"
}

echo "== version"
run_global version
assert_ok version
assert_has version '"name":"liven"'

echo "== config layering"
CFG="$WORK/cfg-project"
cp -R "$ROOT/tests/fixtures/plain-http" "$CFG"
printf '{"watchIntervalMs":777,"verifyCommand":["java","-version"]}\n' > "$LIVEN_HOME/config.json"
printf '{"port":18095,"mavenArgs":["root-local"]}\n' > "$CFG/.liven.local.json"
run_liven "$CFG" config --port=19999
assert_ok config
assert_has config '"port":19999'
assert_has config '"watchIntervalMs":777'
assert_has config '"verifyCommand":["java","-version"]'
assert_has config 'configFiles'
rm -f "$LIVEN_HOME/config.json"

echo "== plain-http: detached up / reuse / apply / verify"
copy_fixture plain-http plain; PLAIN="$DEST"
run_liven "$PLAIN" up --detach
assert_ok "up --detach"
assert_has "up --detach" '"status":"starting"'
run_liven "$PLAIN" status --wait --timeout 180
assert_ok "status --wait"
assert_has "status --wait" '"status":"running"'
assert_has "status --wait" '"layer":"L2"'
assert_has "status --wait" '"port":18090'
run_liven "$PLAIN" up
assert_ok "up reuse"
assert_has "up reuse" '"reused":true'

replace_in_file "$PLAIN/src/main/java/example/PlainMain.java" 'return "plain-v1";' 'return "plain-v2";'
run_liven "$PLAIN" apply --verify --verify-expect plain-v2
assert_ok "apply method body"
assert_has "apply method body" '"status":"applied"'
assert_has "apply method body" '"verified":true'

echo "== plain-http: compile error keeps publish / verify command"
replace_in_file "$PLAIN/src/main/java/example/PlainMain.java" 'return "plain-v2";' 'return "plain-v2" + ;'
run_liven "$PLAIN" apply --verify-expect plain-v2
assert_exit 3 "apply compile error"
assert_has "apply compile error" '"status":"compile_error"'
assert_has "apply compile error" '"publishUntouched":true'
replace_in_file "$PLAIN/src/main/java/example/PlainMain.java" 'return "plain-v2" + ;' 'return "plain-v2";'
run_liven "$PLAIN" verify --verify-expect plain-v2 --verify-command "java -version"
assert_ok "verify with command"
assert_has "verify with command" '"status":"verified"'
assert_has "verify with command" '"name":"command"'

echo "== plain-http: port conflict"
PLAIN2="$WORK/plain2"
cp -R "$ROOT/tests/fixtures/plain-http" "$PLAIN2"
PROJECTS+=("$PLAIN2")
run_liven "$PLAIN2" start
assert_exit 2 "port conflict"
assert_has "port conflict" '"status":"port_in_use"'
assert_has "port conflict" '"port":18090'
run_liven "$PLAIN2" status
assert_ok "status after failed start"
assert_has "status after failed start" '"status":"start_failed"'
assert_has "status after failed start" '"phase":"port_in_use"'
run_liven "$PLAIN2" stop
assert_ok "stop failed start"
run_liven "$PLAIN2" status
assert_ok "status after stop failed start"
assert_has "status after stop failed start" '"status":"not_started"'

echo "== plain-http: watch --once + debounce"
WATCH_OUT="$WORK/watch.ndjson"
set +e
"$JAVA_BIN" -jar "$JAR" watch --project "$PLAIN" --once --verify --verify-expect plain-v3 \
  "${MVN_ARGS[@]}" > "$WATCH_OUT" 2>"$WORK/watch.err" &
WATCH_PID=$!
set -e
for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31 32 33 34 35 36 37 38 39 40 41 42 43 44 45 46 47 48 49 50 51 52 53 54 55 56 57 58 59 60; do
  grep -Fq '"event":"watch_started"' "$WATCH_OUT" 2>/dev/null && break
  sleep 0.5
done
sleep 2
replace_in_file "$PLAIN/src/main/java/example/PlainMain.java" 'return "plain-v2";' 'return "plain-v3";'
for i in $(awk "BEGIN{for(i=0;i<180;i++)printf \"%d \",i}"); do
  grep -Fq '"event":"apply_result"' "$WATCH_OUT" 2>/dev/null && break
  sleep 1
done
set +e
wait "$WATCH_PID"
WATCH_EXIT=$?
set -e
WATCH_PID=""
assert_file_has "$WATCH_OUT" '"event":"watch_started"' "watch"
assert_file_has "$WATCH_OUT" '"event":"apply_result"' "watch"
assert_file_has "$WATCH_OUT" '"status":"applied"' "watch"
assert_file_has "$WATCH_OUT" '"verification":{"ok":true' "watch"
[ "$WATCH_EXIT" -eq 0 ] || fail "watch --once exit $WATCH_EXIT"

run_liven "$PLAIN" stop
assert_ok "stop plain"

echo "== plain-http: L3 restart flow"
run_liven "$PLAIN" up --layer L3
assert_ok "up L3"
assert_has "up L3" '"layer":"L3"'
replace_in_file "$PLAIN/src/main/java/example/PlainMain.java" 'return "plain-v3";' 'return "plain-l3";'
run_liven "$PLAIN" apply --verify-expect plain-l3
assert_exit 4 "apply L3 restart_required"
assert_has "apply L3 restart_required" '"status":"restart_required"'
run_liven "$PLAIN" restart
assert_ok "restart L3"
assert_has "restart L3" '"layer":"L3"'
run_liven "$PLAIN" verify --verify-expect plain-l3
assert_ok "verify L3"
assert_has "verify L3" '"status":"verified"'
run_liven "$PLAIN" stop
assert_ok "stop L3"

echo "== maven-nested: nested reactor module reload"
copy_fixture maven-nested nested; NESTED="$DEST"
run_liven "$NESTED" up
assert_ok "up nested"
assert_has "up nested" '"layer":"L2"'
replace_in_file "$NESTED/platform/core/src/main/java/example/Core.java" 'return "v1";' 'return "v2";'
run_liven "$NESTED" apply --verify --verify-expect nested-v2
assert_ok "apply nested core"
assert_has "apply nested core" '"status":"applied"'
assert_has "apply nested core" '"changedClasses":["example.Core"]'
assert_has "apply nested core" '"verified":true'
run_liven "$NESTED" stop
assert_ok "stop nested"

if command -v gradle >/dev/null 2>&1 || [ -x "$ROOT/tools/gradle-8.10.2/bin/gradle" ]; then
  echo "== gradle-plain: build + apply"
  copy_fixture gradle-plain gradle-plain; GPLAIN="$DEST"
  run_liven "$GPLAIN" up
  assert_ok "up gradle-plain"
  assert_has "up gradle-plain" '"layer":"L2"'
  replace_in_file "$GPLAIN/src/main/java/example/PlainMain.java" 'return "gradle-v1";' 'return "gradle-v2";'
  run_liven "$GPLAIN" apply --verify --verify-expect gradle-v2
  assert_ok "apply gradle-plain"
  assert_has "apply gradle-plain" '"status":"applied"'
  assert_has "apply gradle-plain" '"verified":true'
  run_liven "$GPLAIN" stop
  assert_ok "stop gradle-plain"

  echo "== gradle-multi: multi-project core module reload"
  copy_fixture gradle-multi gradle-multi; GMULTI="$DEST"
  run_liven "$GMULTI" up
  assert_ok "up gradle-multi"
  assert_has "up gradle-multi" '"layer":"L2"'
  replace_in_file "$GMULTI/core/src/main/java/example/Core.java" 'return "v1";' 'return "v2";'
  run_liven "$GMULTI" apply --verify --verify-expect gradle-multi-v2
  assert_ok "apply gradle-multi core"
  assert_has "apply gradle-multi core" '"status":"applied"'
  assert_has "apply gradle-multi core" '"changedClasses":["example.Core"]'
  assert_has "apply gradle-multi core" '"verified":true'
  run_liven "$GMULTI" stop
  assert_ok "stop gradle-multi"
else
  echo "SKIP gradle tests (gradle not found)"
fi

echo "ALL SMOKE TESTS PASSED"
