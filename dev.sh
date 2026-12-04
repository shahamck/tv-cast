#!/usr/bin/env bash
# Runs the TV's server on this Mac for testing the web sender without the TV.
# Receiver ("TV screen") and sender URLs are printed on start.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export PATH="$JAVA_HOME/bin:$PATH"
rm -rf dev/.build && mkdir -p dev/.build dev/.data
javac -nowarn -encoding UTF-8 -d dev/.build $(find core/src -name '*.java') dev/DevMain.java
exec java -cp dev/.build DevMain web dev/.data "${PORT:-8080}" "${HTTPS_PORT:-8443}"
