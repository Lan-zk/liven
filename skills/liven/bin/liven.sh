#!/bin/sh
JAR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)/liven.jar"
if [ ! -f "$JAR" ]; then
  JAR="$HOME/.liven/bin/liven.jar"
fi
exec java -jar "$JAR" "$@"
