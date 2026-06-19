yes # AI Intraday Trading Bot

A multi-agent, adaptive **intraday day-trading bot** for US equities. It trades **Alpaca
paper** (or live) and uses **Claude** for stock selection, sentiment, trade decisions, and
post-market learning. Java 21 / Spring Boot.

> ⚠️ **Educational / paper-trading project.** Trading is risky; this is not financial advice.
> Live trading is off by default. See **Risk & account rules** below (PDT, settlement).

---

## How it works

Each weekday the bot runs a pipeline of cooperating agents on US-Eastern time:

```
8:45  Volatility screener  → rank the ticker universe, write the day's tradeable list
8:55  VIX regime           → classify NORMAL / HIGH_VOL / CRISIS (Yahoo VIX + SPY)
9:00  Watch-list agent     → Claude picks 10–15 stocks to focus on
9:15  Research agent       → news (RSS) + Reddit + StockTwits → Claude sentiment per ticker
9:30–15:55  Trading cycle (every 10 min, at :00s) + Position monitor (every 60 s, at :30s)
15:55 Force-close          → flatten all (day-tradeable) positions before the close
16:15 Learning agent       → Claude reviews the day, tunes indicator weights & params
every 30 min  Heartbeat    → portfolio snapshot (equity, day P&L, per-position unrealized P&L);
                             a watchdog restarts a frozen process
```

### A trading cycle (every 10 minutes)

1. Fetch ~100 bars of 5-minute data per watch-list symbol from Alpaca.
2. **Compute indicators** — VWAP + bands, RSI, MACD, Bollinger, EMA 9/21, ATR, volume ratio,
   stochastic, OBV — and a **composite score** in `[-100, +100]` weighted by learned
   per-indicator weights.
3. Only stocks with **no open position and composite > 15** are sent to Claude (batched, to
   save tokens). Open positions are left to their bracket orders + the monitor.
4. **Claude returns** `{ action: BUY/HOLD/CLOSE, confidence, stop_loss_pct, take_profit_pct,
   reasoning }`. Sentiment can override technicals.
5. On **BUY** (subject to filters): size the position, place a **bracket order** (entry +
   server-side stop-loss + take-profit), and record it.
6. The **position monitor** (every 60 s, offset to :30s so it never races order placement) is a
   safety net with two layers. *Layer 1 — bracket reconciliation:* when a tracked symbol is
   absent from Alpaca's positions, the monitor does **not** assume a leg filled — it confirms
   against the actual order (`getOrder`, nested legs) and only closes when the entry leg *and* a
   child leg are `filled`, recording that leg's real fill price. A freshness guard
   (`bot.bracket-reconcile-grace-seconds`, default 90 s) skips just-placed entries that haven't
   yet appeared in `/v2/positions`. *Layer 2 — price net:* force-closes anything that breaches
   its stop/target between cycles. (This replaced an earlier heuristic that inferred fills from a
   live quote and fabricated phantom same-minute exits — see the 2026-06-17 incident note in
   `data/indicator_performance_log.md`.)
7. At **3:55 PM** everything is flattened — the bot never holds overnight (except cash-mode
   swing positions, below).

### Entry filters

A BUY only fires when **all** hold: inside the entry window (10:00 AM–3:00 PM ET),
`RSI ≤ rsi-buy-max` (tightened in high-vol regimes), `VWAP slope ≥ vwap-slope-min`
(no downtrends), not already closed today, and enough buying power. A **3% daily-loss
circuit breaker** halts new entries; **CRISIS** regime halts them entirely and **HIGH_VOL**
halves position size.

### Position sizing

Risk-based: `shares = portfolio × 0.5% / ATR_per_share`, capped at `portfolio × 5% / price`,
×0.5 in HIGH_VOL/CRISIS. Whole shares only (bracket orders require it).

### Learning loop

After the close the bot tunes **indicator weights** and **trading params** (persisted to `data/`),
designed to learn from signal rather than daily noise. Every step is config-gated under `bot.learning-*`
(set `learning-enabled: false` to freeze the policy):

- **Accumulate, don't day-chase.** It pools clean closed trades and only updates once
  `learning-min-trades` (25) have accumulated since the last update; otherwise it logs
  *"accumulating N/25"* and holds. A `data/learning_state.json` marker tracks the last-learned date.
- **Clean inputs.** No-signal exits (`bracket_filled_unknown_leg`) and bad-tick outliers
  (`|pnl_pct| > learning-max-abs-pnl-pct`, default 25%) are dropped before learning — e.g. a PARR
  −50% bad print no longer poisons the policy.
- **Grounded credit.** Each indicator's weight delta comes from its *actual entry reading vs. the
  realized P&L* (`sign(score)·sign(pnl)` over the batch), not an LLM grading its own labels.
  Toggle with `learning-grounded-credit`.
- **Clamped + regularized.** Weight deltas are hard-capped at `±learning-max-weight-step`, only
  `learning-rate` (0.5) of each is applied, and weights decay `learning-weight-decay` (10%) toward
  equal-weight each update before renormalizing to 100. Param suggestions are clamped to hard
  bounds **and** a max per-update step in code — the LLM can't move a param out of range.
- **Self-correcting.** Each change checkpoints the prior policy and the avg-P&L/trade it must beat;
  the next batch is its forward window. If forward avg P&L regresses by more than
  `learning-revert-margin`, the change is **auto-reverted** (`learning-auto-revert`) and logged.
  The performance log records the effect line (forward vs. baseline) every update.
- **Persistent.** The learned files (`indicator_weights.json`, `trading_params.json`,
  `learning_state.json`) are **untracked by git** so a deploy/checkout can't reset the tuned policy.
  `WeightsStore`/`TradingParamsStore` seed vetted defaults when they're absent on a fresh install;
  committed `data/*.json.example` files document that baseline (copy them to drop the `.example`
  suffix if you want an explicit starting point).

A freeform `strategy_memory.md` is also rewritten by Claude and fed back to the agents as context.

---

## PDT guard — automatic swing mode under $25k

Alpaca has **no cash accounts** — every account is margin, so FINRA's Pattern Day Trader rule
applies: a sub-$25k account may make at most **3 day trades per rolling 5 business days**. This
intraday strategy would blow past that on day one.

The bot handles this automatically. **Each cycle it checks account equity** (`pdt-equity-threshold`,
default $25k):

- **Equity ≥ $25k** → day-trades normally (server-side brackets, flattened at 15:55).
- **Equity < $25k** → opens new positions as **overnight swings** instead. A position held into
  the next session is **not a day trade**, so PDT never triggers. Swing entries use a plain market
  buy (a same-day protective stop would itself be a day trade) and are **held overnight**.
- **Next-session protection:** once a swing is sellable (the next session, when exiting is no
  longer a day trade), the monitor attaches a **server-side OCO** (stop-loss + take-profit) so the
  position is covered between ticks. If price has already breached a level by then, it exits
  immediately instead. While that OCO is active the in-process net stands down (so it can't orphan
  the OCO legs).

Toggle with `pdt-swing-enabled` (default `true`). The same `SWING_LOCKED` machinery also backs
cash-mode settlement (below).

> ⚠️ The only unprotected window is **the session a swing is opened** — it has no same-day stop
> (any same-day exit would be a day trade), so it carries intraday + overnight gap risk until it
> matures the next session and the protective OCO is attached. That residual exposure is inherent
> to trading actively under the PDT threshold.

## Small cash-account / swing mode (settlement)

`account-mode: cash` enables the **good-faith-violation firewall** for a true cash account (never
selling stock bought with unsettled proceeds before they settle T+1). *Note: Alpaca doesn't
currently offer cash accounts — this is for brokers that do, or future Alpaca cash accounts.*

- A **settlement ledger** (`data/cash_ledger.json`) tracks settled cash + pending T+1 lots.
- A buy funded entirely by **settled** cash is *day-tradeable* (normal bracket, flattened EOD).
- A buy that taps **unsettled** proceeds is *swing-locked*: it's only opened on a
  high-conviction signal, held overnight, and **cannot be sold until its funds settle**
  (a sell-guard enforces this on every exit path).
- Swing positions use a plain market entry (a protective stop that could fill the same day
  would itself be a violation) and are managed in-process once sellable.

> `standard` mode (the default) is the classic intraday day-trader, with the PDT swing guard
> above applied automatically when equity is under $25k.

---

## Configuration

All secrets come from a repo-root **`.env`** (loaded automatically). Copy the template:

```bash
cp .env.example .env   # then fill in your keys
```

| `.env` key | Purpose |
|---|---|
| `ALPACA_API_KEY` / `ALPACA_SECRET_KEY` | **Required** — Alpaca trading + market data |
| `ANTHROPIC_API_KEY` | **Required** — Claude (all four agents) |
| `X_BEARER_TOKEN` | Optional — X/Twitter sentiment (needs paid X API) |

Reddit sentiment needs **no credentials** — the research agent reads Reddit's public
`search.json`. All sentiment sources degrade gracefully if unavailable.

Tunable behavior lives in **`src/main/resources/application.yml`** (prefix `bot`):

| Setting | Default | Meaning |
|---|---|---|
| `live-trading` | `false` | `true` → real-money endpoint (paper otherwise) |
| `account-mode` | `standard` | `cash` enables swing/settlement logic |
| `claude-model` | `claude-sonnet-4-6` | Model for all agents |
| `max-position-pct` | `0.05` | Max 5% of portfolio per position |
| `risk-per-trade-pct` | `0.005` | 0.5% ATR-based risk sizing |
| `stop-loss-pct` / `take-profit-pct` | `4.0` / `5.0` | Defaults (Claude may override) |
| `max-daily-loss-pct` | `0.03` | Daily-loss circuit breaker |
| `bracket-reconcile-grace-seconds` | `90` | Skip bracket-fill reconciliation for entries this fresh (entry may lag `/v2/positions`) |
| `entry-start-hour` / `entry-end-hour` | `10` / `15` | New-entry window (ET) |
| `rsi-buy-max` / `rsi-buy-max-high-vol` | `75` / `65` | Overbought gate (regime-aware) |
| `vwap-slope-min` | `-0.3` | Skip BUY if VWAP trending down |
| `high-vol-position-mult` | `0.5` | Size multiplier in HIGH_VOL/CRISIS |
| `composite-score-threshold` | `15` | Min composite to consult Claude |
| `claude-batch-size` | `5` | Stocks per batched Claude call |
| `max-stock-price` | `200` | Skip pricier tickers (small-account friendly) |
| `swing-min-composite` / `swing-min-confidence` | `40` / `70` | Conviction bar for cash-mode swing entries |

The ticker universe to screen is `data/tickers.txt`.

---

## Running

**Prerequisites:** Java 21 and Maven 3.9 (`java -version`, `mvn -version`).

```bash
./scripts/start.sh              # run in background; on macOS wraps the bot in caffeinate so the
                                #   Mac stays awake. Builds the jar only if it's MISSING (see note).
./scripts/start.sh --rebuild    # rebuild the jar from source first (use after changing code)
./scripts/start.sh --logs       # then follow logs/trading_bot.log (Ctrl-C stops following, not the bot)
./scripts/start.sh --debug-logs # then follow logs/trading_bot_debug.log (full request/response)
./scripts/stop.sh               # stop gracefully (SIGTERM → SIGKILL after 2s)
tail -f logs/trading_bot.log    # watch live output

# or run the jar directly:
mvn -q -DskipTests package
java -jar target/trading-bot-0.1.0.jar
```

> **Note:** `start.sh` does **not** recompile on every start — it reuses an existing
> `target/trading-bot-0.1.0.jar`. After editing source, run `./scripts/start.sh --rebuild`
> (or `mvn -q -DskipTests package`) or it will keep running the old build.

The bot runs weekdays only, 9:30 AM–3:55 PM ET; start/stop it yourself (no auto-start).
At startup it acquires a single-instance lock, validates keys, **reconciles** local state
against Alpaca, and runs any **missed pre-market agents**.

### Logs

Two files are written (config in `logback-spring.xml`):

| File | Level | Contents |
|---|---|---|
| `logs/trading_bot.log` | INFO | The normal operational/trade log — decisions, fills, P&L |
| `logs/trading_bot_debug.log` | DEBUG | Everything, incl. full **Claude request/response**, Alpaca request/response, and other HTTP — for post-run analysis |

The debug file is **on by default** (verbose). Once you no longer need it, set `BOT_LOG_LEVEL=INFO`
in `.env` and the debug file will only carry INFO-level lines.

Both files **roll automatically** (size + daily), compress archives to `.gz`, and are capped so
disk never grows unbounded: `trading_bot.log` keeps 30 days / 200 MB, the verbose
`trading_bot_debug.log` keeps 7 days / 500 MB. The active file keeps its name (so `tail -f` and
`start.sh` are unaffected); rolled files get a `.<date>.<n>.log.gz` suffix.

### Dashboard (read-only web view)

A self-contained dashboard reads the bot's `data/` files + the heartbeat log and renders the
day's P&L, open positions, lessons learned (strategy memory + learning log), and a **tuning
guide** for every parameter, indicator weight, system setting, and the ticker universe — each
with a plain-English "what it does / how to tune it" explanation.

```bash
./scripts/dashboard.sh            # serves http://127.0.0.1:8080/  (Ctrl-C to stop)
./scripts/dashboard.sh 9000       # custom port
```

It's **read-only and does not touch the running bot** — it only reads files. It binds to
`127.0.0.1` and serves only `web/` (with `data/` + the INFO log symlinked in), so `.env`, `src/`,
and `target/` are never exposed. The page is plain static HTML/JS (no build step); refresh to
re-read the latest files.

### Testing & backtesting

```bash
mvn -B test                                                      # unit tests
mvn -B test -Plive                                               # live tests (need real keys)
java -jar target/trading-bot-0.1.0.jar --spring.profiles.active=backtest   # 7-day backtest
```

The backtest replays 5-minute bars with the same indicator/composite logic (no Claude),
writing `backtest_trades.csv` and `backtest_equity.json`.

---

## Deployment (always-on)

A laptop that sleeps will pause the scheduler. For real use, run on an always-on host:

```bash
bash scripts/server_setup.sh <git-repo-url>   # Ubuntu: installs JDK 21 + Maven, builds, installs systemd unit
sudo systemctl start trading-bot
```

`deploy/trading-bot.service` runs the jar with auto-restart; Logback writes to `logs/`.

### macOS

`./scripts/start.sh` runs the bot detached (survives closing the terminal); `./scripts/stop.sh`
stops it. For **auto-restart** (e.g. after the laptop sleeps), use the LaunchAgent
`deploy/com.stock.trading-bot.plist` with `KeepAlive`:

```bash
cp deploy/com.stock.trading-bot.plist ~/Library/LaunchAgents/
launchctl load -w ~/Library/LaunchAgents/com.stock.trading-bot.plist
```

⚠️ **macOS privacy (TCC):** a LaunchAgent **cannot** access a checkout under `~/Documents`,
`~/Desktop`, or `~/Downloads` (you'll see `Operation not permitted`). Either keep the project
outside those folders (e.g. `~/apps/trading-bot`) so the agent works, or grant Full Disk Access
to `/bin/bash` in System Settings → Privacy & Security. Otherwise use `start.sh` and keep the
Mac awake during market hours (`caffeinate -dimsu` or Settings → Battery → prevent sleep).

---

## State / persistence (`data/`)

**Persistent** (carries across days): `open_positions.json`, `trade_journal.json`,
`indicator_weights.json`, `trading_params.json`, `strategy_memory.md`,
`indicator_performance_log.md`, `tickers.txt`, and (cash mode) `cash_ledger.json`.
**Daily artifacts** regenerated under `data/<YYYY-MM-DD>/`: `daily_tradeable.txt`,
`watch_list.txt`, `vix_regime.json`, `research_report.json`, `daily_closed.json`.

---

## Project layout

```
src/main/java/com/stock/tradingbot/
  config/   AppProperties (config), JacksonConfig
  core/     AlpacaClient (REST), IndicatorEngine + IndicatorValues, models
  llm/      ClaudeClient (Messages API), JsonExtract
  market/   VixRegime, VolatilityScreener, TradingParamsStore, SettlementLedger, MarketCalendar
  agents/   TradingAgent, ResearchAgent, WatchListAgent, LearningAgent, stores
  persistence/ BotPaths, StateStore
  scheduler/   JobScheduler (@Scheduled), StartupRunner, SchedulingConfig
  ops/      SingleInstanceLock, Watchdog
  backtest/ BacktestRunner
scripts/  start.sh, stop.sh, server_setup.sh
deploy/   trading-bot.service
data/     runtime state
```

---

## Risk & account rules

- **Pattern Day Trader (PDT):** Alpaca has **no cash accounts** — every account is margin, so a
  US account under **$25,000** is limited to 3 day trades per rolling 5 business days, and 1x /
  no-margin does **not** exempt it. The bot enforces this automatically: **under $25k it opens
  overnight swings instead of day trades** (a swing isn't a day trade → PDT never fires); at/above
  $25k it day-trades normally. See "PDT guard — automatic swing mode under $25k" above.
- **Live trading is off by default.** Flip `live-trading: true` only when you understand the
  above and have verified everything on paper.
