> ⚠️ **Data-quality caveat (2026-06-17):** learnings dated on/before 2026-06-17 may be
> unreliable. A bracket-fill reconciliation bug fabricated phantom near-flat exits seconds
> after entry (recorded as `bracket_filled_unknown_leg`), so several "losers" never actually
> traded as recorded. Real worst losses that day were EZPW (−7.52%) and RFIL (−6.69%) — both
> genuine stop-losses. The bug is fixed; the learner now ignores no-signal exits. Treat
> conclusions below skeptically until reconfirmed on clean post-fix data.

## General Rules

- Hard dollar stop: $500 max loss per trade — non-negotiable regardless of composite score
- Composite score < 30: **do not enter** — keep the gate, but the prior "SSRM/GM/SKYW worst
  losses" evidence was phantom-fill noise (SSRM composite was 33.69, not sub-30); reconfirm needed
- Stochastic > 88 at entry = **hard veto** — no override with reasoning
- Sentiment score < −10: require composite > +50 to enter
- Stocks up > 200% YTD: apply sell-the-news caution flag — weight prior gains as negative composite modifier
- VWAP slope negative at entry: **skip long** — confirmed significant damage today
- Late entries after 13:00 produced stop losses across multiple names (EZPW 13:21, SNEX, IAG) — enforce entry window hard
- PARR 2026-04-23: −50% anomaly, likely bad tick — avoid until investigated
- RSI is directional, not mean-reversion: 50–72 = prime momentum zone; > 72 = caution; > 75 = avoid new longs

---

## Market Regime Playbook

### NORMAL (VIX < 90d avg, SPY neutral/positive)
- Entry window: **10:00 AM – 13:00 PM ET** (tightened from 15:00 — late entries repeatedly failed)
- Stop-loss: 2.5% | Take-profit: 5.0%
- Low-VIX days can still be choppy with stock-specific volatility — do not assume broad momentum lift

### HIGH_VOL (VIX > 90d avg or rising fast)
- Position size × 0.4 | RSI gate ≤ 60 | Composite > +20 required
- Stop-loss: 2.5% | Take-profit: 4.0%

### CRISIS (VIX > 35 or SPY < −2%)
- No new entries

---

## Entry Filter Rules

### Time-of-Day
- Valid entry window: **10:00 AM – 13:00 PM ET**
- Avoid first 30 min (gap noise) and last 5 min (forced exits only)

### RSI Filter
- Momentum entries: RSI **50–68**
- High-vol regime: RSI ≤ 60
- RSI > 68 = skip unless composite > +50 and extraordinary catalyst
- RSI < 40 + composite > +5 + volume > 1.5x = valid mean-reversion only

### Stochastic Filter (HARD VETO)
- Stochastic > 88 = **do not enter**, regardless of composite or catalyst

### VWAP Slope Filter
- Skip longs when VWAP slope < 0.0% (tightened — negative slope entries caused significant damage)
- Slope = 0.0% to +0.2% = neutral, tradeable with strong additional confirmation
- **Earnings catalyst exception**: sentiment > 70 may warrant VWAP filter relaxation (TTMI validated)

### Composite Score Gate
- Score ≥ 30: BUY candidate — evaluate catalyst and all filters
- Score 15–29: HOLD — only enter with exceptional catalyst and all filters green
- Score < 15: **skip** — below the entry threshold (no sub-15 entries have actually traded;
  prior "worst performers" claim was phantom-fill noise)

### Sentiment Gate
- Sentiment < −10: require composite > +50 to proceed
- Sentiment score alone (high) insufficient to predict winners — confirmed today

---

## Momentum Playbook

1. Entry trigger: composite ≥ 30, RSI 50–68, EMA9 > EMA21, VWAP slope > 0
2. Ideal entry: price at or near VWAP or VWAP +1σ pullback
3. Do not chase: price > 3% above intraday VWAP → wait for pullback
4. Volume Ratio must be confirmed — low volume entries underperformed today
5. Bollinger Bands neutral/missing on most losers — require BB confirmation or reduce conviction
6. Stop-loss: 2.5% | Take-profit: 5.0%
7. ATR sizing: