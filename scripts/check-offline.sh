#!/usr/bin/env bash
# ViaPlugin offline readiness check. Read-only. Exits nonzero if a required item is missing.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/common.sh
source "$SCRIPT_DIR/lib/common.sh"

fail=0
report_ok() { echo "[ OK ] $1: $2"; }
report_fail() { echo "[FAIL] $1: $2"; fail=1; }

echo "=== ViaPlugin offline readiness check ==="
echo "Project root: $ROOT"
echo ""

# --- JDK 25 ---
jdk="$(find_jdk25 || true)"
if [ -n "$jdk" ]; then
  ver="$("$jdk/bin/java.exe" -version 2>&1 | grep -m1 'version "' || true)"
  report_ok "JDK 25" "$jdk ($ver)"
else
  report_fail "JDK 25" "not found (JAVA_HOME, ../tools/jdk-25.0.5+8, .cache/jdk25, Program Files)"
fi

# --- Gradle wrapper ---
missing_wrapper=()
for f in "$ROOT/gradlew.bat" "$ROOT/gradlew" "$ROOT/gradle/wrapper/gradle-wrapper.jar" "$ROOT/gradle/wrapper/gradle-wrapper.properties"; do
  [ -f "$f" ] || missing_wrapper+=("$(basename "$f")")
done
if [ "${#missing_wrapper[@]}" -eq 0 ]; then
  report_ok "Gradle wrapper" "gradlew.bat, gradlew, gradle-wrapper.jar, gradle-wrapper.properties present"
else
  report_fail "Gradle wrapper" "missing: ${missing_wrapper[*]}"
fi

# --- Gradle distribution cache ---
gradle_home="$ROOT/.cache/gradle-home"
dist_dir="$(find "$gradle_home/wrapper/dists" -maxdepth 4 -type d -name 'gradle-*' ! -name '*-bin' ! -name 'gradle-dist' 2>/dev/null | head -n 1 || true)"
if [ -n "$dist_dir" ] && [ -d "$dist_dir" ]; then
  report_ok "Gradle distribution cache" "$dist_dir"
else
  report_fail "Gradle distribution cache" "no extracted distribution under $gradle_home/wrapper/dists; run setup-online while online"
fi
extracted_dir="$(find "$ROOT/.cache/gradle-dist" -maxdepth 2 -type d -name 'gradle-*' ! -name 'gradle-dist' 2>/dev/null | head -n 1 || true)"
if [ -n "$extracted_dir" ]; then
  echo "[INFO] Extracted Gradle directory present: $extracted_dir (informational; gradlew uses wrapper/dists)"
fi

# --- Dependency caches ---
modules="$gradle_home/caches/modules-2/files-2.1"
# Entries are "group/artifact/kind" where kind=jar requires a cached *.jar and kind=metadata
# accepts POM/module metadata (the junit-jupiter aggregate artifact is POM-only, no jar).
required_modules=(
  "org.ow2.asm/asm/jar"
  "org.ow2.asm/asm-analysis/jar"
  "org.ow2.asm/asm-commons/jar"
  "org.ow2.asm/asm-tree/jar"
  "org.ow2.asm/asm-util/jar"
  "com.google.code.gson/gson/jar"
  "org.yaml/snakeyaml/jar"
  "org.junit.jupiter/junit-jupiter/metadata"
  "org.junit.jupiter/junit-jupiter-engine/jar"
  "org.junit.platform/junit-platform-launcher/jar"
  "com.gradleup.shadow/shadow-gradle-plugin/jar"
)
missing_modules=()
for mod in "${required_modules[@]}"; do
  IFS='/' read -r group artifact kind <<< "$mod"
  found_file=""
  if [ "$kind" = "jar" ]; then
    found_file="$(find "$modules/$group/$artifact" -type f -name '*.jar' 2>/dev/null | head -n 1 || true)"
  else
    found_file="$(find "$modules/$group/$artifact" -type f 2>/dev/null | head -n 1 || true)"
  fi
  if [ -z "$found_file" ]; then
    missing_modules+=("${group}:${artifact}")
  fi
done
if [ "${#missing_modules[@]}" -eq 0 ]; then
  report_ok "Dependency caches" "${#required_modules[@]} required Maven modules cached in modules-2"
else
  report_fail "Dependency caches" "missing: ${missing_modules[*]} (run setup-online while online)"
fi

# --- Optional: server jars and bootstraps ---
for rel in "paper-bootstrap-26.1.2/paper.jar" "paper-bootstrap-1.21.11/paper.jar" "paper-bootstrap-1.21.8/paper.jar"; do
  p="$ROOT/.cache/$rel"
  if [ -f "$p" ]; then
    echo "[INFO] Server bootstrap present: .cache/$rel ($(wc -c < "$p" | tr -d ' ') bytes)"
  else
    echo "[INFO] Server bootstrap absent (optional; integration groups using it will be SKIPPED): .cache/$rel"
  fi
done
if [ -f "$ROOT/.cache/server/paper-26.1.2-74.jar" ]; then
  echo "[INFO] Original Paper 26.1.2 paperclip jar present: .cache/server/paper-26.1.2-74.jar"
fi

# --- Optional: fixture / third-party plugin jars / build artifact ---
built_count=0
if [ -d "$ROOT/test-fixtures/plugins-built" ]; then
  built_count="$(find "$ROOT/test-fixtures/plugins-built" -maxdepth 1 -type f -name '*.jar' 2>/dev/null | wc -l | tr -d ' ')"
fi
echo "[INFO] Test plugin jars in test-fixtures/plugins-built: $built_count (optional; required for real integration runs)"

third_party_count=0
if [ -d "$ROOT/test-fixtures/plugins-thirdparty" ]; then
  third_party_count="$(find "$ROOT/test-fixtures/plugins-thirdparty" -maxdepth 1 -type f -name '*.jar' 2>/dev/null | wc -l | tr -d ' ')"
fi
echo "[INFO] Third-party plugin jars in test-fixtures/plugins-thirdparty: $third_party_count (optional; compatibilityTest reports SKIPPED when empty)"

if [ -f "$ROOT/build/libs/ViaPlugin.jar" ]; then
  echo "[INFO] Build artifact present: build/libs/ViaPlugin.jar ($(wc -c < "$ROOT/build/libs/ViaPlugin.jar" | tr -d ' ') bytes)"
else
  echo "[INFO] Build artifact absent: build/libs/ViaPlugin.jar (run build-offline)"
fi

echo ""
if [ "$fail" -eq 0 ]; then
  echo "[ OK ] Offline environment is ready for build/test (required items present)."
  exit 0
fi
echo "[FAIL] Offline environment is NOT ready; missing required items (see [FAIL] lines above)."
exit 1
