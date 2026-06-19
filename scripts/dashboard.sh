#!/usr/bin/env bash
# Serve the read-only trading dashboard locally. It reads the bot's data/ files and the
# INFO heartbeat log — it does NOT touch the running bot. Bound to 127.0.0.1 only, and it
# serves just web/ (with data + log symlinks) so .env / src / target are never exposed.
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
WEB="$ROOT/web"
PORT="${1:-8080}"

# Expose only the data dir and the INFO log to the dashboard (symlinks under web/).
ln -sfn "$ROOT/data" "$WEB/data"
ln -sfn "$ROOT/logs/trading_bot.log" "$WEB/trading_bot.log"

echo "[dashboard] Serving $WEB at http://127.0.0.1:$PORT/  (Ctrl-C to stop)"
echo "[dashboard] Read-only — does not affect the running bot."
cd "$WEB"
exec python3 -m http.server "$PORT" --bind 127.0.0.1
