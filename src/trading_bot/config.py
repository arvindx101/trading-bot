import os
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

from dotenv import load_dotenv

# Project root = three levels up from src/trading_bot/config.py.
# BASE_DIR holds operational files (pid/lock/log) and backtest outputs.
BASE_DIR = Path(__file__).resolve().parents[2]
# DATA_DIR holds persistent runtime state (positions, journal, learned params…).
DATA_DIR = BASE_DIR / "data"
DATA_DIR.mkdir(parents=True, exist_ok=True)

# DAILY_DIR = data/<YYYY-MM-DD> holds artifacts regenerated each trading day
# (watch list, screener output, regime, sentiment, same-day-closed list). The
# date is fixed at process start (the bot launches each morning), so all jobs in
# a single run share one dated folder. Persistent/learned state stays in DATA_DIR.
RUN_DATE = datetime.now(ZoneInfo("America/New_York")).strftime("%Y-%m-%d")
DAILY_DIR = DATA_DIR / RUN_DATE
DAILY_DIR.mkdir(parents=True, exist_ok=True)

load_dotenv(BASE_DIR / ".env")

# ── Persistent state (carries across trading days) ──
TICKERS_FILE = DATA_DIR / "tickers.txt"
TRADE_JOURNAL_FILE = DATA_DIR / "trade_journal.json"
INDICATOR_WEIGHTS_FILE = DATA_DIR / "indicator_weights.json"
STRATEGY_MEMORY_FILE = DATA_DIR / "strategy_memory.md"
INDICATOR_PERFORMANCE_LOG = DATA_DIR / "indicator_performance_log.md"
OPEN_POSITIONS_FILE = DATA_DIR / "open_positions.json"

# ── Daily artifacts (regenerated each day → data/<run date>/) ──
DAILY_TRADEABLE_FILE = DAILY_DIR / "daily_tradeable.txt"
WATCH_LIST_FILE = DAILY_DIR / "watch_list.txt"
RESEARCH_REPORT_FILE = DAILY_DIR / "research_report.json"
DAILY_CLOSED_FILE   = DAILY_DIR / "daily_closed.json"

# Alpaca — PAPER TRADING ONLY
ALPACA_API_KEY = os.getenv("ALPACA_API_KEY", "")
ALPACA_SECRET_KEY = os.getenv("ALPACA_SECRET_KEY", "")
ALPACA_PAPER_URL = "https://paper-api.alpaca.markets"

# Anthropic
ANTHROPIC_API_KEY = os.getenv("ANTHROPIC_API_KEY", "")
CLAUDE_MODEL = "claude-sonnet-4-6"

# Social media (optional — bot degrades gracefully if not set)
REDDIT_CLIENT_ID     = os.getenv("REDDIT_CLIENT_ID", "")
REDDIT_CLIENT_SECRET = os.getenv("REDDIT_CLIENT_SECRET", "")
REDDIT_USER_AGENT    = os.getenv("REDDIT_USER_AGENT", "TradingBot/1.0")
X_BEARER_TOKEN       = os.getenv("X_BEARER_TOKEN", "")   # requires X Basic API ($100/mo)

# Ticker limits
MAX_TICKERS_DIRECT = 50
WATCH_LIST_MIN = 10
WATCH_LIST_MAX = 15
MAX_STOCK_PRICE = 200.0  # Skip tickers priced above this (0 = disabled). Keeps
                         # positions tradeable on small accounts (e.g. $10k paper).

# Claude API cost controls
CLAUDE_BATCH_SIZE = 5            # Stocks per batched Claude call in trading cycle
COMPOSITE_SCORE_THRESHOLD = 15   # Skip Claude if no open position and score <= this
STRATEGY_MEMORY_MAX_CHARS = 4000 # Truncate strategy_memory before sending to Claude

# Risk parameters
MAX_POSITION_PCT = 0.05        # Max 5% of portfolio per position
RISK_PER_TRADE_PCT = 0.005     # Risk 0.5% of portfolio per trade (ATR-sized)
STOP_LOSS_PCT = 4.0            # Default 4% stop loss
TAKE_PROFIT_PCT = 5.0          # Default 5% take profit
MAX_DAILY_LOSS_PCT = 0.03      # Halt new entries if down 3% on the day
MIN_BUYING_POWER = 500.0       # Minimum buying power to enter new positions

# Entry time window (ET)
ENTRY_START_HOUR = 10          # No entries before 10:00 AM (avoid open noise)
ENTRY_END_HOUR = 15            # No entries at or after 3:00 PM

# VIX regime thresholds
RSI_BUY_MAX = 75               # Block extreme overbought only; momentum stocks live at RSI 50-75
RSI_BUY_MAX_HIGH_VOL = 65      # Tighter gate in high-volatility regimes
VWAP_SLOPE_MIN = -0.3          # % VWAP drift over 10 bars; below this = downtrend, skip BUY
HIGH_VOL_POSITION_MULT = 0.5   # Halve position size in HIGH_VOL / CRISIS regimes

# Paths
VIX_REGIME_FILE    = DAILY_DIR / "vix_regime.json"     # daily artifact
TRADING_PARAMS_FILE = DATA_DIR / "trading_params.json"  # learned, persistent

# Indicator engine
BAR_TIMEFRAME_MINUTES = 5
BARS_LOOKBACK = 100
DAILY_BARS_LOOKBACK = 30
