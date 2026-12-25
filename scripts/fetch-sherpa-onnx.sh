#!/usr/bin/env bash
set -euo pipefail

VER="1.12.40"
GROUP_PATH="com/k2fsa/sherpa/onnx/sherpa-onnx/${VER}"
REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)/third_party/m2/${GROUP_PATH}"
AAR_NAME="sherpa-onnx-${VER}.aar"
POM_NAME="sherpa-onnx-${VER}.pom"
AAR_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${VER}/${AAR_NAME}"
AAR_PATH="${REPO_DIR}/${AAR_NAME}"
TMP_PATH="${AAR_PATH}.tmp"

mkdir -p "${REPO_DIR}"

verify_aar() {
  python3 - "$1" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    names = set(z.namelist())
assert "classes.jar" in names, "missing classes.jar"
assert "jni/arm64-v8a/libsherpa-onnx-jni.so" in names, "missing arm64-v8a libsherpa-onnx-jni.so"
PY
}

if [ -s "${AAR_PATH}" ] && verify_aar "${AAR_PATH}" 2>/dev/null; then
  echo "Found verified cached ${AAR_NAME}."
else
  rm -f "${TMP_PATH}"
  echo "Downloading ${AAR_NAME} via curl..."
  if ! curl -fSL --http1.1 --connect-timeout 15 --retry 5 --retry-delay 3 --retry-all-errors -o "${TMP_PATH}" "${AAR_URL}"; then
    echo "curl failed; falling back to python3 urllib..."
    rm -f "${TMP_PATH}"
    python3 - "${AAR_URL}" "${TMP_PATH}" <<'PY'
import shutil, sys, urllib.request
req = urllib.request.Request(sys.argv[1], headers={"User-Agent": "visor-build"})
with urllib.request.urlopen(req, timeout=180) as r, open(sys.argv[2], "wb") as f:
    shutil.copyfileobj(r, f)
PY
  fi
  verify_aar "${TMP_PATH}"
  mv "${TMP_PATH}" "${AAR_PATH}"
fi

cat > "${REPO_DIR}/${POM_NAME}" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.k2fsa.sherpa.onnx</groupId>
  <artifactId>sherpa-onnx</artifactId>
  <version>${VER}</version>
  <packaging>aar</packaging>
</project>
POM

ls -lh "${AAR_PATH}" "${REPO_DIR}/${POM_NAME}"
