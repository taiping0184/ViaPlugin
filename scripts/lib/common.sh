#!/usr/bin/env bash
# Shared helpers for ViaPlugin Bash scripts (source this file).
# Sets process-local environment only; never writes eula.txt or global machine settings.
set -euo pipefail

_via_lib_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$_via_lib_dir/../.." && pwd)"
export VIA_ROOT="$ROOT"

via_win_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1"
  else
    printf '%s' "$1"
  fi
}

via_unix_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -u "$1"
  else
    printf '%s' "$1"
  fi
}

via_java_version_ok() {
  local exe="$1"
  local out
  out="$("$exe" -version 2>&1 || true)"
  printf '%s\n' "$out" | grep -Eq 'version "25(\.|")'
}

find_jdk25() {
  local candidates=()
  local jh
  if [ -n "${JAVA_HOME:-}" ]; then
    jh="$(via_unix_path "$JAVA_HOME")"
    candidates+=("$jh")
  fi
  candidates+=("$ROOT/../tools/jdk-25.0.5+8")
  candidates+=("$ROOT/.cache/jdk25")
  shopt -s nullglob
  candidates+=("/c/Program Files/Eclipse Adoptium/jdk-25"*)
  candidates+=("/c/Program Files/Java/jdk-25"*)
  candidates+=("/c/Program Files/Microsoft/jdk-25"*)
  candidates+=("/c/Program Files/Zulu/zulu-25"*)
  shopt -u nullglob
  local c
  for c in "${candidates[@]}"; do
    [ -n "$c" ] || continue
    if [ -x "$c/bin/java.exe" ] && via_java_version_ok "$c/bin/java.exe"; then
      (cd "$c" && pwd)
      return 0
    fi
  done
  return 1
}

setup_env() {
  local jdk
  if ! jdk="$(find_jdk25)"; then
    echo "[FAIL] JDK 25 not found. Checked JAVA_HOME, ../tools/jdk-25.0.5+8, .cache/jdk25 and Program Files." >&2
    exit 1
  fi
  export JAVA_HOME="$jdk"
  export PATH="$JAVA_HOME/bin:$PATH"
  mkdir -p "$ROOT/.cache/tmp" "$ROOT/.cache/gradle-home"
  export TEMP="$(via_win_path "$ROOT/.cache/tmp")"
  export TMP="$TEMP"
  export GRADLE_USER_HOME="$(via_win_path "$ROOT/.cache/gradle-home")"
  echo "JAVA_HOME=$JAVA_HOME"
  echo "TEMP=$TEMP"
  echo "GRADLE_USER_HOME=$GRADLE_USER_HOME"
}

run_gradle() {
  ( cd "$ROOT" && ./gradlew "$@" )
}

# Read-only: an existing eula.txt in $1 declares eula=true. Never writes.
eula_accepted() {
  local dir="$1"
  local file="$dir/eula.txt"
  [ -f "$file" ] || return 1
  grep -Eiq '^[[:space:]]*eula[[:space:]]*=[[:space:]]*true[[:space:]]*$' "$file"
}

eula_file_consent() {
  eula_accepted "$ROOT/test-fixtures/servers/paper-26.1.2-b" \
    || eula_accepted "$ROOT/test-fixtures/servers/paper-26.1.2-c" \
    || eula_accepted "$ROOT/test-fixtures/servers/paper-1.21.11-a"
}

summary_status() {
  local path="$1"
  if [ ! -f "$path" ]; then
    echo "MISSING"
    return 0
  fi
  local status
  status="$(grep -m1 -o '"status"[[:space:]]*:[[:space:]]*"[^"]*"' "$path" 2>/dev/null | sed -E 's/.*"([^"]*)"$/\1/' || true)"
  if [ -z "$status" ]; then
    echo "UNREADABLE"
  else
    echo "$status"
  fi
}

status_text() {
  if [ "$1" = "SKIPPED" ]; then
    echo "SKIPPED (NOT A PASS)"
  else
    echo "$1"
  fi
}
