#!/usr/bin/env bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
VENV_DIR="$PROJECT_ROOT/.venv"
PID_FILE="$PROJECT_ROOT/trading_bot.pid"
LOG_FILE="$PROJECT_ROOT/trading_bot.log"

# Make the src/ layout importable as `trading_bot` without an editable install.
export PYTHONPATH="$PROJECT_ROOT/src${PYTHONPATH:+:$PYTHONPATH}"

# Create venv and install deps if missing
if [ ! -d "$VENV_DIR" ]; then
    echo "[start.sh] Creating virtual environment…"
    python3 -m venv "$VENV_DIR"
    "$VENV_DIR/bin/pip" install --upgrade pip -q
    "$VENV_DIR/bin/pip" install -r "$PROJECT_ROOT/requirements.txt" -q
    echo "[start.sh] Dependencies installed."
fi

cd "$PROJECT_ROOT"

# ── Called by launchd/systemd (KeepAlive=true): run in foreground, service owns the process ──
if [ "${1}" = "--foreground" ]; then
    exec "$VENV_DIR/bin/python3" -m trading_bot.main
fi

# ── Called manually from terminal: background with nohup ──
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "[start.sh] Bot already running (PID $(cat "$PID_FILE"))."
    exit 0
fi

echo "[start.sh] Starting trading bot in background…"
# Stdout/stderr intentionally discarded — _file_handler in main.py writes directly
# to trading_bot.log. Redirecting stdout here too would double every log line.
nohup "$VENV_DIR/bin/python3" -m trading_bot.main > /dev/null 2>&1 &
echo $! > "$PID_FILE"
echo "[start.sh] Bot started (PID $!). Logs: $LOG_FILE"
