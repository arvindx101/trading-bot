#!/usr/bin/env bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JAR="$PROJECT_ROOT/target/trading-bot-0.1.0.jar"
PID_FILE="$PROJECT_ROOT/trading_bot.pid"
LOG_FILE="$PROJECT_ROOT/trading_bot.log"
DEBUG_LOG="$PROJECT_ROOT/trading_bot_debug.log"

usage() {
    cat <<USAGE
Usage: ./scripts/start.sh [option]
  (none)         Start the bot in the background. On macOS it runs under caffeinate
                 so the Mac stays awake while the bot is running.
  -l, --logs     Start, then follow trading_bot.log (Ctrl-C stops following, not the bot).
  --debug-logs   Start, then follow trading_bot_debug.log (full request/response).
  --foreground   Run in the foreground (used by systemd / launchd; no caffeinate).
  -h, --help     Show this help.
USAGE
}

cd "$PROJECT_ROOT"

case "${1:-}" in
    -h|--help) usage; exit 0 ;;
esac

# Build the fat jar if it's missing.
if [ ! -f "$JAR" ]; then
    echo "[start.sh] Building jar…"
    mvn -q -DskipTests package
fi

# ── Supervised foreground (systemd / launchd own the process) ──
if [ "${1:-}" = "--foreground" ]; then
    exec java -jar "$JAR"
fi

# ── Manual background launch ──
if pgrep -f "trading-bot-0.1.0\.jar" >/dev/null 2>&1; then
    echo "[start.sh] Bot already running (PID $(cat "$PID_FILE" 2>/dev/null))."
else
    # Logback writes trading_bot.log (INFO) + trading_bot_debug.log (DEBUG) directly, so the
    # console is discarded. caffeinate keeps the machine awake for the bot's lifetime so the
    # scheduler isn't paused by display/idle/system sleep (macOS); it's skipped if unavailable.
    if command -v caffeinate >/dev/null 2>&1; then
        echo "[start.sh] Starting trading bot in background (caffeinate: Mac stays awake)…"
        nohup caffeinate -dimsu java -jar "$JAR" > /dev/null 2>&1 &
    else
        echo "[start.sh] Starting trading bot in background…"
        nohup java -jar "$JAR" > /dev/null 2>&1 &
    fi
    echo $! > "$PID_FILE"
    echo "[start.sh] Bot started (PID $!). Logs: $LOG_FILE (+ trading_bot_debug.log)"
fi

# ── Optionally follow the logs (bot keeps running after Ctrl-C) ──
case "${1:-}" in
    -l|--logs)
        echo "[start.sh] Following $LOG_FILE — Ctrl-C stops following, not the bot."
        exec tail -f "$LOG_FILE"
        ;;
    --debug-logs)
        echo "[start.sh] Following $DEBUG_LOG — Ctrl-C stops following, not the bot."
        exec tail -f "$DEBUG_LOG"
        ;;
esac
