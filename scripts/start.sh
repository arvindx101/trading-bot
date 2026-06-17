#!/usr/bin/env bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JAR="$PROJECT_ROOT/target/trading-bot-0.1.0.jar"
PID_FILE="$PROJECT_ROOT/trading_bot.pid"
LOG_FILE="$PROJECT_ROOT/trading_bot.log"

cd "$PROJECT_ROOT"

# Build the fat jar if it's missing.
if [ ! -f "$JAR" ]; then
    echo "[start.sh] Building jar…"
    mvn -q -DskipTests package
fi

# ── Called by systemd (Type=simple): run in foreground, service owns the process ──
if [ "${1:-}" = "--foreground" ]; then
    exec java -jar "$JAR"
fi

# ── Called manually from terminal: background with nohup ──
if pgrep -f "trading-bot-0.1.0\.jar" >/dev/null 2>&1; then
    echo "[start.sh] Bot already running."
    exit 0
fi

echo "[start.sh] Starting trading bot in background…"
# Logback writes trading_bot.log (INFO) and trading_bot_debug.log (full DEBUG) directly,
# so the console is discarded to avoid duplicating the normal log.
nohup java -jar "$JAR" > /dev/null 2>&1 &
echo $! > "$PID_FILE"
echo "[start.sh] Bot started (PID $!). Logs: $LOG_FILE (+ trading_bot_debug.log)"
