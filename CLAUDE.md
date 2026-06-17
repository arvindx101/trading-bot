# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Stack

Java 21 + Maven + Spring Boot 3.3 (non-web). Ported from the original Python bot
(see `docs/java_migration_plan.md`); the Python sources were removed at cutover
once parity was proven (indicator engine bit-for-bit, backtest identical, live boot).
External APIs are called via the JDK `HttpClient` (Alpaca + Anthropic REST) rather
than SDKs. Secrets load from the repo-root `.env` via spring-dotenv.

## Project Layout

Standard Maven layout. Source under `src/main/java/com/stock/tradingbot/`, config in
`src/main/resources/`, tests in `src/test/java/`, runtime state in `data/`, ops
scripts in `scripts/`, deploy files in `deploy/`, docs in `docs/`.

```
src/main/java/com/stock/tradingbot/
  TradingBotApplication.java   # Spring Boot entry point (non-web)
  config/                      # AppProperties (← config.py constants), JacksonConfig
  core/                        # AlpacaClient (REST), IndicatorEngine + IndicatorValues, models
  llm/                         # ClaudeClient (Messages API REST), JsonExtract
  market/                      # VixRegime, VolatilityScreener, TradingParamsStore
  agents/                      # TradingAgent, ResearchAgent, WatchListAgent, LearningAgent,
                               #   WeightsStore, PositionRepository, TradeJournal
  persistence/                 # BotPaths, StateStore (Jackson JSON state)
  scheduler/                   # JobScheduler (@Scheduled cron), SchedulingConfig, StartupRunner
  ops/                         # SingleInstanceLock, Watchdog
  backtest/                    # BacktestRunner (profile: backtest)
src/main/resources/  application.yml, application-backtest.properties
src/test/java/...    JUnit 5 tests (+ src/test/resources/indicator parity fixtures)
scripts/   start.sh stop.sh server_setup.sh
deploy/    trading-bot.service
data/      all runtime state (JSON/txt/md) — see State / Persistence below
```

## Running the Bot

```bash
./scripts/start.sh        # Build jar if needed, start in background, logs to trading_bot.log
./scripts/stop.sh         # Stop gracefully (SIGTERM → SIGKILL after 2s)
tail -f trading_bot.log   # Monitor live output
# or directly:  mvn -q -DskipTests package && java -jar target/trading-bot-0.1.0.jar
```

The bot runs weekdays only, 9:30 AM – 3:55 PM ET. Start and stop it manually — there is no auto-start on login.

## Testing & Backtesting

```bash
mvn -B test                                   # Unit tests (live @Tag tests excluded by default)
mvn -B test -Plive                            # Live tests (need Alpaca + Anthropic keys in .env)
java -jar target/trading-bot-0.1.0.jar --spring.profiles.active=backtest   # Backtest → backtest_trades.csv + backtest_equity.json
```

No separate linter is configured; rely on `mvn test` and compiler warnings.

## Architecture Overview

The bot is a multi-agent, adaptive intraday day trader using Alpaca paper trading and Claude for decisions.

### Scheduler Flow (`JobScheduler`)

Spring `@Scheduled` cron jobs drive everything on the ET timezone, weekdays only:

| Time | Job |
|---|---|
| 8:45 AM | `VolatilityScreener.run()` — filter top 50 most volatile tickers into `daily_tradeable.txt` |
| 8:55 AM | `VixRegime.fetch()` — classify market as NORMAL / HIGH_VOL / CRISIS based on VIX vs 90d avg and SPY move |
| 9:00 AM | `WatchListAgent.run()` — Claude selects 10–15 stocks (resets same-day-closed) |
| 9:15 AM | `ResearchAgent.run()` — sentiment from RSS, Reddit, StockTwits |
| Every 10 min (9:30–3:55 PM) | `TradingAgent.runTradingCycle()` — compute technicals + Claude decision for new entry candidates only |
| Every 60 sec (9:30–3:55 PM) | `TradingAgent.runPositionMonitor()` — enforce SL/TP via two-layer protection |
| 3:55 PM | `TradingAgent.forceCloseAll()` — cancel orders, close all open positions |
| 4:15 PM | `LearningAgent.run()` — Claude reviews closed trades, updates `indicator_weights.json` and `trading_params.json` |
| Every 30 min | Heartbeat — logs open position count, feeds the watchdog |

### Core Components

**`IndicatorEngine`** — Computes 10+ technical indicators on 5-min bars (VWAP + bands, RSI, MACD, Bollinger Bands, EMA 9/21, ATR, Volume Ratio, Stochastic, OBV) with pandas-exact math. Produces a `composite_score` in [-100, +100] weighted by `indicator_weights.json`. Score > 15 → BUY signal; < -15 → SELL/CLOSE.

**`TradingAgent`** — Core per-cycle logic:
1. Fetch 100 bars of 5-min data via Alpaca
2. Compute indicators
3. Ask Claude for BUY / HOLD / CLOSE decision, confidence, and custom SL/TP levels (batched, truncation-safe JSON parsing + circuit breaker)
4. BUY → place bracket order, write to `open_positions.json`
5. CLOSE → close manually, write to `trade_journal.json`
6. Position monitor layer 1: detect Alpaca bracket order fills; layer 2: manual close if price breaches SL/TP

**`VixRegime`** — Fetches VIX + SPY from Yahoo Finance. CRISIS mode skips all new entries. HIGH_VOL halves position size and tightens RSI threshold.

**`ResearchAgent`** — Sentiment from 5 RSS feeds (MarketWatch, CNBC, Benzinga, Yahoo, Bloomberg) via Rome, 6 Reddit subreddits, and StockTwits. Claude scores each ticker → `research_report.json`.

**`LearningAgent`** — Post-market: Claude analyzes `trade_journal.json`, adjusts indicator weights (max ±5/indicator/day, sum = 100, min = 0) and trading params (entry hours, RSI thresholds, VWAP slope min, vol multipliers). Persisted to JSON files.

**`AlpacaClient`** — JDK `HttpClient` wrapper over the Alpaca REST API. All trading uses the paper endpoint only.

### Position Sizing

Risk-based: `shares = portfolio × 0.5% / ATR_per_share`, capped at `portfolio × 5% / price`. Scaled down ×0.5 in HIGH_VOL regime; no new entries in CRISIS.

### State / Persistence

State is split by lifetime. **Persistent** state lives at `data/` and carries
across trading days. **Daily artifacts** are regenerated each day and written to
`data/<YYYY-MM-DD>/` (the run date is fixed at process start; `BotPaths.dailyDir()`).

Persistent — `data/`:

| File | Purpose |
|---|---|
| `open_positions.json` | Active positions with entry price, SL, TP |
| `trade_journal.json` | Full transaction history (BUY + CLOSE) |
| `indicator_weights.json` | Learned per-indicator weights (updated daily by learning agent) |
| `trading_params.json` | Learned entry hours, RSI/VWAP thresholds |
| `strategy_memory.md` | Freeform notes fed to Claude as context |
| `indicator_performance_log.md` | Cumulative indicator performance log |
| `tickers.txt` | Input universe to screen |

Daily artifacts — `data/<run date>/`:

| File | Purpose |
|---|---|
| `daily_tradeable.txt` | Top-50 volatility-screened tickers for the day |
| `watch_list.txt` | Today's 20–30 selected tickers |
| `vix_regime.json` | Today's regime classification |
| `research_report.json` | Cached sentiment scores and catalysts per ticker |
| `daily_closed.json` | Symbols closed today (prevents same-day re-entry) |

### Claude Integration

Model: `claude-sonnet-4-6` (set in `application.yml` → `AppProperties`). All four agents
(watch list, trading, research, learning) call the Anthropic Messages API via `ClaudeClient`
with prompt caching (`cache_control: ephemeral`). Trading agent expects structured JSON output:
`{ action, confidence, stop_loss_pct, take_profit_pct, reasoning }`, parsed defensively with a
HOLD-for-all fallback on truncation/parse failure.

### Key Config (`application.yml` → `AppProperties`, prefix `bot`)

- `max-position-pct: 0.05` (5% per position)
- `risk-per-trade-pct: 0.005` (0.5% ATR-based sizing)
- `stop-loss-pct: 4.0`, `take-profit-pct: 5.0` (defaults, overridable by Claude)
- `max-daily-loss-pct: 0.03` (3% circuit breaker)
- `entry-start-hour: 10`, `entry-end-hour: 15` (ET)
- `bar-timeframe-minutes: 5`, `bars-lookback: 100`

All API keys load from `.env` (Alpaca, Anthropic, Reddit, X/Twitter) via spring-dotenv.
