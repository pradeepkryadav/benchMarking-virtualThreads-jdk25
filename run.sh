#!/usr/bin/env bash
# Virtual Threads Benchmark Suite — build & run script
# Supports JDK 21 (--enable-preview for ScopedValue) and JDK 25+
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC="$SCRIPT_DIR/src"
OUT="$SCRIPT_DIR/out"
RESULTS_CSV="$SCRIPT_DIR/benchmark-results.csv"

# ── detect JDK version ────────────────────────────────────────────────────────
JDK_VERSION=$(java -version 2>&1 | awk -F'"' '/version/ {print $2}' | cut -d. -f1)
# Handle "1.8" style
if [ "$JDK_VERSION" = "1" ]; then
    JDK_VERSION=$(java -version 2>&1 | awk -F'"' '/version/ {print $2}' | cut -d. -f2)
fi

echo "════════════════════════════════════════════════════════"
echo "  Virtual Threads Benchmark Suite"
echo "  JDK version detected: $JDK_VERSION"
echo "════════════════════════════════════════════════════════"
echo ""

# ── build ─────────────────────────────────────────────────────────────────────
echo "→ Compiling sources…"
mkdir -p "$OUT"

if [ "$JDK_VERSION" -ge 25 ] 2>/dev/null; then
    # JDK 25: ScopedValue is stable, --enable-preview only needed for newer previews
    javac --release 25 --enable-preview \
          -sourcepath "$SRC" \
          "$SRC"/*.java \
          -d "$OUT"
elif [ "$JDK_VERSION" -ge 21 ] 2>/dev/null; then
    # JDK 21: ScopedValue is preview, needs --enable-preview
    javac --release 21 --enable-preview \
          -sourcepath "$SRC" \
          "$SRC"/*.java \
          -d "$OUT"
else
    echo "ERROR: JDK 21+ is required. Found: $JDK_VERSION"
    exit 1
fi

echo "  Compilation successful."
echo ""

# ── run ───────────────────────────────────────────────────────────────────────
MODE="${1:---all}"

JAVA_OPTS=(
    "--enable-preview"
    "-cp" "$OUT"
    # Uncomment to log VT pinning events (JDK 21-23 — JEP 491 not yet active):
    # "-Djdk.tracePinnedThreads=full"
    # Uncomment to adjust VT scheduler parallelism (default = CPU count):
    # "-Djdk.virtualThreadScheduler.parallelism=4"
    # Uncomment to increase heap for large concurrent workloads:
    # "-Xmx2g"
)

echo "→ Running benchmark: mode=$MODE"
echo "  Results CSV: $RESULTS_CSV"
echo ""

java "${JAVA_OPTS[@]}" Main "$MODE"

echo ""
echo "→ Done. Check $RESULTS_CSV for exported results."
