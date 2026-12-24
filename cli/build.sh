#!/usr/bin/env bash
# Cross-platform build script for liven (Git Bash / Linux / macOS).
# Usage: cli/build.sh [--install]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
JDK_BIN=""
if [ -n "${LIVEN_JDK:-}" ]; then
  JDK_BIN="$LIVEN_JDK/bin"
elif [ -n "${JAVA_HOME:-}" ]; then
  JDK_BIN="$JAVA_HOME/bin"
fi
if [ -n "$JDK_BIN" ]; then
  if [ -f "$JDK_BIN/javac.exe" ]; then JAVAC="$JDK_BIN/javac.exe"; JARTOOL="$JDK_BIN/jar.exe";
  else JAVAC="$JDK_BIN/javac"; JARTOOL="$JDK_BIN/jar"; fi
else
  JAVAC="$(command -v javac)"
  JARTOOL="$(command -v jar)"
fi
if ! "$JAVAC" -version >/dev/null 2>&1; then
  echo "javac not found (set LIVEN_JDK or JAVA_HOME)" >&2
  exit 1
fi

BUILD="$ROOT/build"
CLASSES="$BUILD/classes"
OUT="$BUILD/liven.jar"
rm -rf "$BUILD"
mkdir -p "$CLASSES"

SOURCES=()
while IFS= read -r -d '' f; do
  SOURCES+=("$f")
done < <(find "$ROOT/src" -name '*.java' -print0)
if [ "${#SOURCES[@]}" -eq 0 ]; then
  echo "no java sources found under $ROOT/src" >&2
  exit 1
fi

"$JAVAC" --release 8 -Xlint:-options -encoding UTF-8 -d "$CLASSES" "${SOURCES[@]}"

MANIFEST="$BUILD/MANIFEST.MF"
cat > "$MANIFEST" <<'EOF'
Manifest-Version: 1.0
Main-Class: com.liven.Main
Premain-Class: com.liven.agent.LivenAgent
Agent-Class: com.liven.agent.LivenAgent
Can-Redefine-Classes: true
Can-Retransform-Classes: true
EOF

"$JARTOOL" cfm "$OUT" "$MANIFEST" -C "$CLASSES" .
echo "built: $OUT"

SKILL_BIN="$(cd "$ROOT/.." && pwd)/skills/liven/bin"
if [ -d "$SKILL_BIN" ]; then
  cp -f "$OUT" "$SKILL_BIN/liven.jar"
  echo "bundled: $SKILL_BIN/liven.jar"
fi

if [ "${1:-}" = "--install" ]; then
  BIN_DIR="$HOME/.liven/bin"
  mkdir -p "$BIN_DIR"
  cp -f "$OUT" "$BIN_DIR/liven.jar"
  cat > "$BIN_DIR/liven.sh" <<'EOF'
#!/bin/sh
exec java -jar "$(dirname "$0")/liven.jar" "$@"
EOF
  chmod +x "$BIN_DIR/liven.sh"
  echo "installed: $BIN_DIR/liven.jar"
fi
