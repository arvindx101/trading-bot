# CLAUDE.md

Guidance for Claude Code working in this repository. **Full project documentation —
architecture, how trading works, configuration, deployment — lives in [`README.md`](README.md).**

## Stack

Java 21 + Maven + Spring Boot 3.3 (non-web). External APIs (Alpaca, Anthropic) are called via
the JDK `HttpClient` over REST, not SDKs. Secrets load from the repo-root `.env` via
spring-dotenv. Code is under `src/main/java/com/stock/tradingbot/`; see the README "Project
layout" section.

## Commands

```bash
mvn -B test                                   # unit tests (live @Tag tests excluded)
mvn -B test -Plive                            # live tests (need real keys in .env)
mvn -q -DskipTests package                    # build the jar
./scripts/start.sh   /   ./scripts/stop.sh    # run / stop in background
java -jar target/trading-bot-0.1.0.jar --spring.profiles.active=backtest   # backtest
```

## Conventions

- All times are America/New_York; the bot trades weekdays 9:30 AM–3:55 PM ET.
- Config constants live in `application.yml` → `AppProperties` (prefix `bot`), not in code.
- JSON state files in `data/` use snake_case keys; keep them backward-compatible.
- Tests must not hit the network unless tagged `@Tag("live")`; scheduling and startup tasks
  are disabled under the test profile.
- No linter is configured — rely on `mvn test` and compiler warnings.
