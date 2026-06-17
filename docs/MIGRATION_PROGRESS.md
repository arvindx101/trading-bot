# Java Migration — Progress Checklist

Restartable log of the Python→Java/Spring migration on branch `java-migration`.
Each phase: build + tests green, then committed. If a phase breaks, restart from the
last ✅ commit listed here.

Plan: `docs/java_migration_plan.md` · Swing spec: `docs/small_account_swing.md`

## Conventions / decisions made during the build
- **Direct REST over JDK `HttpClient`** for Alpaca and Anthropic instead of the third-party
  SDKs. Rationale: stable, well-documented HTTP endpoints; full control to match the Python
  behavior exactly; no servlet container pulled in; verifiable live with the real keys.
  (Deviation from the plan's "alpaca-java / anthropic-java" — functionality is identical.)
- Non-web Spring Boot app; `@Scheduled` replaces APScheduler.
- Secrets load from the existing repo-root `.env` via spring-dotenv.
- Tests tagged `live` are excluded by default; run with `mvn test -Plive`.

## Phases

- [x] **Phase 0 — Skeleton** · commit `ec92b77`
  - pom.xml (Spring Boot 3.3.5, Java 21), Jackson, spring-dotenv
  - `TradingBotApplication` (non-web, `@EnableScheduling`)
  - `AppProperties` record ← all `config.py` constants, bound from `application.yml`
  - `Heartbeat` placeholder `@Scheduled`
  - Smoke test: context loads + config binds
- [x] **Phase 1 — Persistence** · commit `07d87ac`
  - `BotPaths` (data/ + data/<run-date>/ layout, all file paths)
  - `StateStore` (Jackson JSON r/w pretty indent=2, text/line helpers)
  - `JacksonConfig` (explicit ObjectMapper bean + JavaTimeModule)
  - 6 unit tests
- [x] **Phase 2 — Alpaca client** · commit `1791561`
  - `AlpacaClient` (JDK HttpClient): account, positions, latest price, intraday/daily
    bars (paginated, IEX), market + bracket orders, close/cancel
  - Models: `Account`, `Position`, `Bar`, `BracketOrderResult`, `AlpacaException`
  - `bot.alpaca-data-url` config; surefire `live` tag exclusion + `-Plive` profile
  - 3 unit tests + live smoke (verified live: $10k paper acct — note: **margin** acct, 4× BP)
- [x] **Phase 3 — Indicator engine** · commit `cf21c93`
  - `IndicatorEngine` + `IndicatorValues` (snake_case JSON). Hand-ported pandas math
    (ewm adjust true/false + NaN/min_periods, rolling mean/std ddof=1/min/max, VWAP+bands,
    RSI, MACD, Bollinger, EMA, ATR, stochastic, OBV, daily-vol stats, composite).
  - **Chose hand-port over ta4j** (ta4j formulas differ from pandas → would break parity).
  - `scripts/gen_indicator_fixtures.py` dumps Python reference; `IndicatorEngineParityTest`
    asserts all 30 fields match bit-for-bit (composite -28.12/SELL confirmed).
- [x] **Phase 4 — Claude client** · commit `caab5b3`
  - `ClaudeClient.create(...)` → Anthropic `/v1/messages` REST, cached system blocks,
    returns text + stop_reason; `ClaudeApiException` carries HTTP status
  - `bot.anthropic-base-url` config; 3 unit + live smoke (replied "PONG")
- [x] **Phase 5 — Market agents** · commit `d1fa48c`
  - `VixRegime` (Yahoo fetch + classify → vix_regime.json), `VixRegimeData`
  - `VolatilityScreener` (composite score + max-price filter; parity-tested vs Python)
  - `TradingParamsStore` (config defaults + learned trading_params.json)
  - screener parity unit test + live VIX (NORMAL, VIX 16.41)
- [x] **Phase 6 — Watch list + research agents** · commit `61d4ad7`
  - `JsonExtract` (LLM JSON object/array extraction)
  - `WatchListAgent` (score → Claude pick 10-15 → fallback → watch_list.txt)
  - `ResearchAgent` (RSS via Rome, Reddit JSON, StockTwits, optional X → Claude sentiment
    → research_report.json, incremental, graceful degradation); rome 2.1.0 dep
  - JsonExtract unit + live smoke (AAPL scored; research NEUTRAL/45 real summary)
- [x] **Phase 7 — Trading + learning agents** · commit `a3533b6`
  - Stores: `WeightsStore`, `PositionRepository` (close lock + daily-closed), `TradeJournal`
  - `TradingAgent`: sizing, stock-block, batched Claude decisions (truncation-safe + circuit
    breaker), two-layer position monitor, bracket entries, EOD force-close
  - `LearningAgent`: Claude analysis → weight/param updates + perf log + memory rewrite
  - 5 unit tests (sizing, batch valid/truncated/budget, close record)
- [x] **Phase 8 — Scheduler & ops** · commit `39bfab1`
  - `JobScheduler` (Spring @Scheduled ET cron, full schedule + window guard)
  - `SchedulingConfig` (@EnableScheduling, gated off in tests)
  - `StartupRunner` (lock, key check, watchdog, reconcile 3-case, catch-up)
  - `SingleInstanceLock` + `Watchdog`; tests disable scheduling/startup
  - **Verified live: full jar boot — reconcile 0 positions in sync, bot live**
- [x] **Phase 9 — Backtest runner** · commit `d05e70b`
  - `BacktestRunner` (`--spring.profiles.active=backtest`): event-driven replay, T+1 entry,
    SL/TP, slippage, daily-loss breaker, EOD close, ATR watch-list ranking, per-day VIX
  - **Verified: identical to Python backtest** — $99,919.21, -$80.79, 1 trade (PARR), DD 0.11%
- [x] **Phase 10 — Test parity & CI** · commit `fb510fa`
  - `.github/workflows/ci.yml` (mvn test, JDK 21, live tests excluded)
  - 26 unit tests + parity fixtures (indicator/screener/backtest) + ported batch tests
- [x] **Phase 11 — Cutover**
  - Removed all Python (src/trading_bot, tests/test_agents.py, requirements*, pytest.ini,
    pyproject.toml, scripts/*.py incl. backtest + fixture generator — fixtures stay committed)
  - start.sh/stop.sh → `java -jar`; server_setup.sh → JDK 21 + Maven; service → java + log capture
  - CLAUDE.md rewritten for the Java/Maven/Spring stack
  - `mvn -B test` green (26) after removal
- [x] **Phase B1–B8 — Swing / cash-account feature** (gated by `account-mode: cash`)
  - B1 `SettlementLedger` (cash_ledger.json: settled + pending T+1 lots) + `MarketCalendar`
  - B2/B3 funding classification (`funding_type`, `sell_after_date`) + **sell-guard GFV firewall**
    on every exit path
  - B4 conviction-gated swing entries (settled-first; unsettled only above swing-min thresholds)
  - B5 selective EOD (hold swing overnight) + plain-market swing entry (no pre-settlement bracket)
  - B6 morning `rollMatured`; B7 `live-trading` toggle + account-type safety check
  - B8 tests: ledger math, T+1 calendar, sell-guard. 7 new tests (33 total)
  - **Verified live: cash-mode boot warns margin account (multiplier=4), reconciles, live**
  - Note: GTC stop on a swing position would risk a same-day GFV fill, so swing positions are
    monitored in-process and only sold once settled (deviation from spec FR7, documented).
