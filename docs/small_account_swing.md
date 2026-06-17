# Requirements: Small Cash-Account / Swing Mode

Status: **approved spec, not yet implemented**
Branch context: `support-small_account`

## 1. Goal

Make the bot safely tradeable on a **small US cash brokerage account** by:

- Never committing a **Good-Faith Violation (GFV)** or **free-riding** violation.
- Never relying on margin or day-trade-count rules (PDT does **not** apply to cash accounts).
- Automatically **holding a position overnight (swing)** when — and only when — selling
  it sooner would violate settlement rules.
- Staying **mostly intraday**; opening swing positions only for high-conviction signals.

## 2. Rules the bot must obey (the "why")

- **T+1 settlement:** proceeds from a sale are *unsettled* until the next business day.
- **GFV:** buying with *unsettled* funds and selling that security *before* those funds
  settle → violation.
- **Free-riding:** buying and selling without ever having settled cash to cover the
  purchase → 90-day account restriction.
- **Core safe invariant:**
  > A position may be sold only if the cash used to buy it was already **settled** at
  > purchase time. Otherwise it must be held until that cash settles.

## 3. Resolved design decisions

| # | Decision | Choice |
|---|---|---|
| 1 | Max swing hold duration | **No time cap.** Exit on SL / TP / CLOSE only — goal is profit or minimized loss. |
| 2 | Overnight protection | **Same stop %, placed as GTC** orders (persist past close; protect even if bot offline). |
| 3 | Live vs paper default | **Paper by default**, explicit `LIVE_TRADING` toggle for real money. |
| 4 | Use of unsettled cash | **Prefer settled cash / mostly intraday.** Open a swing (unsettled-funded) position only when the signal clears a higher conviction bar. |

## 4. Functional Requirements

### FR1 — Account mode config
- `ACCOUNT_MODE = "cash"` selects this behavior.
- `LIVE_TRADING` (default `False`) → `paper=True` when false, `paper=False` when true.
- New flags: `ENABLE_SWING`, `MIN_SETTLED_BUYING_POWER`,
  `SWING_MIN_COMPOSITE` / `SWING_MIN_CONFIDENCE` (the higher conviction bar for
  unsettled-funded entries — see FR5).

### FR2 — Settlement ledger (new state `data/cash_ledger.json`)
- Track **settled cash** plus a queue of **pending lots** `{amount, settle_date}`.
- On SELL → add proceeds as a pending lot settling **T+1**, using a real **market
  calendar** (skip weekends/holidays — Alpaca calendar API), not a naive +1 day.
- On BUY → consume **settled cash first**, then unsettled; record how much unsettled was used.
- Each morning → roll matured pending lots into settled cash.

### FR3 — Position funding classification (set at entry, persisted)
- `DAY_TRADEABLE` — funded entirely by settled cash → may be sold/force-closed same day.
- `SWING_LOCKED` — funded by *any* unsettled cash → store `sell_after_date`
  (latest settle date of funds used). Conservative: any unsettled portion locks the
  whole position.

### FR4 — Sell guard (the GFV firewall)
- **Every** exit path (`_close_position`, position monitor, Claude `CLOSE`, EOD
  force-close) must refuse to sell if `today < sell_after_date`.
- This single check is the hard guarantee against GFV / free-riding.

### FR5 — Buy gating (decision 4b)
- If sufficient **settled** buying power → normal intraday entry (`DAY_TRADEABLE`),
  normal composite/confidence threshold.
- If only **unsettled** buying power is available → enter **only** if signal strength
  exceeds `SWING_MIN_COMPOSITE` / `SWING_MIN_CONFIDENCE`; the position is `SWING_LOCKED`.
  Otherwise **skip and wait** for settlement.
- Refuse new buys below `MIN_SETTLED_BUYING_POWER` unless the swing-conviction path applies.

### FR6 — End-of-day handling (replaces blanket 3:55pm force-close)
- At 3:55pm force-close **only `DAY_TRADEABLE`** positions.
- Carry `SWING_LOCKED` positions overnight.

### FR7 — Swing position protection (decision 2a)
- Current brackets use `TimeInForce.DAY` → they expire at the close.
- `SWING_LOCKED` positions must use **GTC** stop-loss/take-profit at the **same %** as the
  intraday default, so protection persists overnight regardless of bot uptime.
- `DAY_TRADEABLE` positions keep `DAY` brackets (force-closed at EOD anyway).

### FR8 — Next-day reconciliation
- On startup / each morning: update the settlement ledger, recompute which swing positions
  are now sellable, verify GTC protection still live, and let normal logic manage/exit them
  once `sell_after_date` has passed.
- Extend `_reconcile_positions` so an intentional overnight hold is **not** treated as a
  discrepancy.

### FR9 — Swing exit policy (decision 1)
- No time-based forced exit. Swing positions exit only on **GTC stop-loss**, **GTC
  take-profit**, or a Claude `CLOSE` once legally sellable.
- Accept overnight **gap risk** explicitly (documented); the GTC stop bounds, but cannot
  guarantee, the downside across a gap.

### FR10 — Account-type safety check (startup)
- Verify via the Alpaca account object that it is genuinely a **cash** account.
- If it is margin under $25k, refuse the trading path (warn + halt) so PDT is never tripped
  by accident.

### FR11 — Paper-mode settlement simulation
- Alpaca **paper accounts do not enforce T+1 / GFV**, so the bot's **own ledger (FR2)** is
  the source of truth in paper mode and must mirror live behavior — otherwise paper testing
  is meaningless for this feature.

### FR12 — Small-capital sizing
- Whole-share sizing only (bracket orders cannot attach to fractional shares).
- Reuse the existing `MAX_STOCK_PRICE` filter so the universe stays affordable.
- Cap concurrent positions to available capital; skip signals it cannot fund.

## 5. Data-model changes

- `open_positions.json` per position: add `funding_type`
  (`DAY_TRADEABLE` | `SWING_LOCKED`), `sell_after_date`, `unsettled_funded` (bool),
  `protection_tif` (`DAY` | `GTC`).
- New `data/cash_ledger.json`: settled balance + pending settlement lots.
- `trade_journal.json`: add `holding_days`, `was_swing`, entry/exit dates — closes may now
  span multiple days, so the **learning agent must handle multi-day trades**.

## 6. Config additions (summary)
`ACCOUNT_MODE`, `LIVE_TRADING`, `ENABLE_SWING`, `MIN_SETTLED_BUYING_POWER`,
`SWING_MIN_COMPOSITE`, `SWING_MIN_CONFIDENCE`.
(`MAX_SWING_DAYS` intentionally **not** added — decision 1.)

## 7. Edge cases / failure modes
- Partial settled+unsettled funding → lock conservatively (`SWING_LOCKED`).
- Holiday/weekend settlement math via real market calendar.
- **Bot offline overnight:** swing positions are unmanaged unless GTC orders exist ⇒ GTC
  protection (FR7) **and** an always-on host are mandatory, not optional. (Directly
  addresses the watchdog/sleep exit that killed the run on 2026-06-16.)
- Daily-loss circuit breaker and `daily_closed` same-day re-entry rules still apply.

## 8. Testing requirements
- **Unit (no network):**
  - ledger settled/unsettled math;
  - T+1 business-day calendar (Fri→Mon, holidays);
  - funding classification (settled→DAY, unsettled→SWING);
  - **sell guard rejects a sale before `sell_after_date`** (key GFV test);
  - selective EOD close (keeps swing, closes day-trade);
  - swing entry requires the higher conviction bar (FR5);
  - multi-day journal entry shape.
- **Live (one online check):** Alpaca reports account type; GTC bracket placement succeeds;
  a simulated buy→sell→buy→hold cycle behaves per the ledger.

## 9. Out of scope (for now)
Shorting, options, margin day-trading, real-time (SIP) data upgrade — still IEX.
