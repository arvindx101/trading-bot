# Implementation Plan: Java/Spring Migration + Swing Mode

Status: **proposed — awaiting stack confirmation before Phase 0**
Branch: `support-small_account`

This plan does two things, in order:
1. **Migrate** the existing Python bot to Java / Maven / Spring Boot (feature parity).
2. **Build** the small cash-account / swing feature (per `small_account_swing.md`) on the
   new Java codebase — so we don't waste effort implementing it twice.

## Target stack

| Concern | Python today | Java target |
|---|---|---|
| Language / build | Python 3.12 | **Java 21 (Corretto)** + **Maven 3.9** |
| App framework | plain scripts + APScheduler | **Spring Boot 3.3.x** |
| Scheduling | APScheduler cron (ET) | Spring `@Scheduled(cron, zone="America/New_York")` |
| Broker SDK | alpaca-py | **alpaca-java** (`net.jacobpeterson:alpaca-java`) |
| LLM SDK | anthropic | **Anthropic Java SDK** (`com.anthropic:anthropic-java`); fallback = raw HTTP via Spring `RestClient` if a needed feature is missing |
| Indicators | pandas + numpy | **ta4j** (`org.ta4j:ta4j-core`) + custom composite score |
| RSS | feedparser | **Rome** (`com.rometools:rome`) |
| HTTP (Reddit/StockTwits/Yahoo VIX) | requests | Spring `RestClient` + Jackson |
| JSON state | json module | **Jackson** `ObjectMapper` |
| Config / secrets | python-dotenv | `application.yml` + env vars (optionally spring-dotenv) |
| Logging | logging | SLF4J + Logback (Spring default) |
| Tests | pytest + Mockito-style fakes | **JUnit 5 + Mockito + AssertJ** |
| Deploy | systemd runs `python -m` | systemd runs `java -jar` (fat jar) |

### Proposed project layout
```
pom.xml
src/main/java/com/tradingbot/
  TradingBotApplication.java          # @SpringBootApplication, @EnableScheduling
  config/AppProperties.java           # @ConfigurationProperties("bot")
  core/AlpacaClient.java
  core/IndicatorEngine.java
  core/IndicatorValues.java           # record/POJO
  llm/ClaudeClient.java
  market/VixRegime.java
  market/VolatilityScreener.java
  agents/WatchListAgent.java
  agents/ResearchAgent.java
  agents/TradingAgent.java
  agents/LearningAgent.java
  scheduler/JobScheduler.java         # @Scheduled methods → delegate to agents
  persistence/StateStore.java         # Jackson read/write of data/*.json + dated dirs
src/main/resources/application.yml
src/test/java/com/tradingbot/...
data/   (unchanged JSON/txt state — Java reads/writes the same files)
```

## Part A — Migration phases (parity with current Python)

Each phase ends with `mvn compile` + `mvn test` green and is independently reviewable.
Python is kept until Part A completes (reference + parity checks), then removed.

- **Phase 0 — Skeleton.** `pom.xml` (Java 21, Spring Boot 3.3, deps above), Spring Boot app
  boots, `application.yml`, logging, `AppProperties` mapping the existing `config.py`
  constants and `.env` keys. *Done = app starts and logs scheduled-job placeholders.*
- **Phase 1 — Persistence.** `StateStore` replicating `data/` semantics: persistent files
  + `data/<YYYY-MM-DD>/` daily artifacts (run date fixed at startup). Unit tests.
- **Phase 2 — Alpaca client.** account, intraday/daily bars, latest quote, market order,
  **bracket order**, positions, cancel/close. Live smoke test against paper.
- **Phase 3 — Indicator engine.** Port all indicators via ta4j (VWAP+bands, RSI, MACD,
  Bollinger, EMA9/21, ATR, volume ratio, stochastic, OBV) + weighted composite score +
  `daily_atr_pct`. Unit tests pin values against the Python output on a fixed bar set.
- **Phase 4 — Claude client.** Anthropic Java SDK; system blocks + prompt caching; the
  robust JSON extraction & fallback we just hardened (incl. compact-JSON + token budget).
- **Phase 5 — Market agents.** `VixRegime` (Yahoo HTTP) + `VolatilityScreener`
  (ranking + `MAX_STOCK_PRICE` filter).
- **Phase 6 — Watch list + research.** `WatchListAgent` (Claude selection) and
  `ResearchAgent` (Rome RSS + Reddit/StockTwits via RestClient → Claude sentiment).
- **Phase 7 — Trading + learning.** `TradingAgent` cycle (batch decisions, sizing,
  bracket entry, two-layer position monitor, EOD force-close, `build_close_record`
  equivalent, daily loss breaker, daily-closed re-entry) and `LearningAgent`
  (weight/param tuning).
- **Phase 8 — Scheduler & ops.** `@Scheduled` cron jobs on ET zone matching the current
  table; single-instance lock; startup reconcile + catch-up; watchdog/health.
- **Phase 9 — Backtest.** Port `scripts/backtest.py` to a CLI runner (Spring profile or
  `CommandLineRunner`).
- **Phase 10 — Test parity & CI.** JUnit/Mockito mirror of `test_agents.py` (unit + live
  markers via tags); GitHub-action or `mvn verify`.
- **Phase 11 — Cutover.** Remove `src/trading_bot/`, `requirements*.txt`, `pytest.ini`,
  Python scripts; update `CLAUDE.md`, `README`, `deploy/` (systemd → `java -jar`),
  `start.sh`/`stop.sh` to drive the jar.

## Part B — Swing / cash-account feature (on the Java codebase)

Implements `docs/small_account_swing.md` after Part A:

- **B1 — Settlement ledger** (`data/cash_ledger.json`) + market-calendar T+1
  (Alpaca calendar API).
- **B2 — Funding classification** (`DAY_TRADEABLE` / `SWING_LOCKED`, `sell_after_date`)
  + position-state fields.
- **B3 — Sell guard** on every exit path (the GFV firewall) + unit tests.
- **B4 — Conviction-gated buys** (settled-first; unsettled only above
  `SWING_MIN_COMPOSITE/CONFIDENCE`).
- **B5 — Selective EOD close** (day-trade only) + **GTC** swing protection orders.
- **B6 — Next-day reconciliation** of settlement & swing positions.
- **B7 — Account-type safety check** + `LIVE_TRADING` toggle (paper default).
- **B8 — Tests:** ledger math, T+1 calendar, sell-guard rejection, selective EOD,
  conviction gate, multi-day journal/learning.

## Execution rules
- One phase per change-set; `mvn test` green before moving on; commit per phase.
- Keep `data/` JSON formats compatible so paper state carries over.
- Live Alpaca/Anthropic calls can't be fully validated without running — each integration
  phase includes one tagged live smoke test to run manually.

## Open items to confirm before Phase 0
1. Maven coordinates: `groupId` = `com.tradingbot`, `artifactId` = `trading-bot`? (default)
2. Keep Python in-tree until Part A parity, then delete in Phase 11? (recommended)
3. Confirm library set (alpaca-java, official anthropic-java, ta4j, rome) — or preferences.
4. Same branch `support-small_account`, or a dedicated `java-migration` branch? (a big
   rewrite in a feature branch is unusual; a dedicated branch is cleaner — your call.)
