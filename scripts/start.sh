#!/usr/bin/env bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JAR="$PROJECT_ROOT/target/trading-bot-0.1.0.jar"
PID_FILE="$PROJECT_ROOT/trading_bot.pid"
LOG_DIR="$PROJECT_ROOT/logs"
LOG_FILE="$LOG_DIR/trading_bot.log"
DEBUG_LOG="$LOG_DIR/trading_bot_debug.log"

usage() {
    cat <<USAGE
Usage: ./scripts/start.sh [options]
  (none)         Start the bot in the background. On macOS it runs under caffeinate
                 so the Mac stays awake while the bot is running.
  -b, --rebuild  Rebuild the jar from source first (use after changing code).
  -l, --logs     Then follow logs/trading_bot.log (Ctrl-C stops following, not the bot).
  --debug-logs   Then follow logs/trading_bot_debug.log (full request/response).
  --foreground   Run in the foreground (used by systemd / launchd; no caffeinate).
  -h, --help     Show this help.

Note: by default the jar is built only if missing — an existing jar is reused as-is,
so run with --rebuild after editing source, or it will keep running the old build.
USAGE
}

cd "$PROJECT_ROOT"
mkdir -p "$LOG_DIR"   # logback writes its files here; ensure it exists (also for launchd stderr)

REBUILD=false
FOREGROUND=false
FOLLOW=""
for arg in "$@"; do
    case "$arg" in
        -h|--help)     usage; exit 0 ;;
        -b|--rebuild)  REBUILD=true ;;
        --foreground)  FOREGROUND=true ;;
        -l|--logs)     FOLLOW="$LOG_FILE" ;;
        --debug-logs)  FOLLOW="$DEBUG_LOG" ;;
        *)             echo "[start.sh] Unknown option: $arg"; usage; exit 1 ;;
    esac
done

# Build the fat jar if it's missing, or when --rebuild is requested.
if [ ! -f "$JAR" ] || [ "$REBUILD" = true ]; then
    echo "[start.sh] Building jar…"
    mvn -q -DskipTests package
fi

# ── Supervised foreground (systemd / launchd own the process) ──
if [ "$FOREGROUND" = true ]; then
    exec java -jar "$JAR"
fi

# ── Manual background launch ──
if pgrep -f "trading-bot-0.1.0\.jar" >/dev/null 2>&1; then
    echo "[start.sh] Bot already running (PID $(cat "$PID_FILE" 2>/dev/null)). Use ./scripts/stop.sh to restart."
else
    # Logback writes logs/trading_bot.log (INFO) + logs/trading_bot_debug.log (DEBUG) directly, so the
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
    echo "[start.sh] Bot started (PID $!). Logs: $LOG_FILE (+ $DEBUG_LOG)"
fi

# ── Optionally follow the logs (bot keeps running after Ctrl-C) ──
if [ -n "$FOLLOW" ]; then
    echo "[start.sh] Following $FOLLOW — Ctrl-C stops following, not the bot."
    exec tail -f "$FOLLOW"
fi
