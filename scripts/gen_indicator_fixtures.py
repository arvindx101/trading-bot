"""Generate deterministic indicator-parity fixtures for the Java port.

Produces (under src/test/resources/indicator/):
  intraday_bars.json, daily_bars.json, weights.json, expected.json

The Java IndicatorEngine test loads the same inputs and must reproduce expected.json.
Run: PYTHONPATH=src .venv/bin/python3 scripts/gen_indicator_fixtures.py
"""

import dataclasses
import json
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd

from trading_bot.core import indicator_engine as ie

OUT = Path("src/test/resources/indicator")
OUT.mkdir(parents=True, exist_ok=True)

WEIGHTS = {
    "VWAP": 19.44, "RSI": 16.67, "Daily Volume Trend": 8.33, "MACD": 6.48,
    "EMA 9/21 Crossover": 12.96, "Bollinger Bands": 8.33, "VWAP StdDev Bands": 7.41,
    "ATR": 3.7, "Stochastic Oscillator": 5.56, "OBV": 3.7, "RSI Slope": 6.48,
    "Volume Ratio": 0.93,
}
# Freeze weights so the test is independent of the live (learning-mutated) file.
ie.load_weights = lambda: WEIGHTS

rng = np.random.default_rng(7)
n = 120
idx = pd.date_range("2024-01-02T14:30:00Z", periods=n, freq="5min", tz="UTC")
close = [100.0]
for _ in range(n - 1):
    close.append(close[-1] * (1 + rng.normal(0, 0.004)))
close = np.array(close)
high = close * (1 + np.abs(rng.normal(0, 0.002, n)))
low = close * (1 - np.abs(rng.normal(0, 0.002, n)))
openp = np.roll(close, 1)
openp[0] = 100.0
vol = rng.integers(500_000, 5_000_000, n).astype(float)
df = pd.DataFrame({"open": openp, "high": high, "low": low, "close": close, "volume": vol}, index=idx)

dn = 8
didx = pd.date_range("2023-12-20", periods=dn, freq="D", tz="UTC")
dclose = (100 + np.arange(dn)).astype(float)
ddf = pd.DataFrame(
    {"open": dclose, "high": dclose + 1, "low": dclose - 1, "close": dclose,
     # Integer volumes (as real Alpaca data is) so Python and Java compute on identical inputs.
     "volume": np.linspace(1_000_000, 2_000_000, dn).astype(np.int64).astype(float)},
    index=didx,
)

# as_of well after the bars → VWAP "today" filter is empty → VWAP over all bars (deterministic).
as_of = datetime(2024, 1, 10, 12, 0, tzinfo=ZoneInfo("America/New_York"))

iv = ie.compute_indicators("TEST", df, daily_df=ddf, as_of=as_of)


def bars_to_json(frame):
    return [
        {"t": ts.isoformat().replace("+00:00", "Z"),
         "o": float(r.open), "h": float(r.high), "l": float(r.low),
         "c": float(r.close), "v": int(r.volume)}
        for ts, r in zip(frame.index, frame.itertuples())
    ]


(OUT / "intraday_bars.json").write_text(json.dumps(bars_to_json(df), indent=2))
(OUT / "daily_bars.json").write_text(json.dumps(bars_to_json(ddf), indent=2))
(OUT / "weights.json").write_text(json.dumps(WEIGHTS, indent=2))
(OUT / "expected.json").write_text(json.dumps(dataclasses.asdict(iv), indent=2))

# ── Volatility-screener parity fixture ───────────────────────────────────────
from trading_bot.market import volatility_screener as vs  # noqa: E402

sn = 25
sidx = pd.date_range("2023-12-01", periods=sn, freq="D", tz="UTC")
srng = np.random.default_rng(11)
sclose = [50.0]
for _ in range(sn - 1):
    sclose.append(sclose[-1] * (1 + srng.normal(0, 0.02)))
sclose = np.array(sclose)
screen_df = pd.DataFrame({
    "open": np.roll(sclose, 1),
    "high": sclose * (1 + np.abs(srng.normal(0, 0.01, sn))),
    "low": sclose * (1 - np.abs(srng.normal(0, 0.01, sn))),
    "close": sclose,
    "volume": srng.integers(1_000_000, 9_000_000, sn).astype(np.int64).astype(float),
}, index=sidx)
screen_df.iloc[0, screen_df.columns.get_loc("open")] = 50.0


class _FakeClient:
    def get_daily_bars(self, symbol, days=30):
        return screen_df


score, price = vs._score_ticker("X", _FakeClient())
(OUT / "screen_bars.json").write_text(json.dumps(bars_to_json(screen_df), indent=2))
(OUT / "screen_expected.json").write_text(json.dumps({"score": score, "price": price}, indent=2))

print("Wrote fixtures to", OUT)
print("composite_score =", iv.composite_score, "signal =", iv.signal, "confidence =", iv.confidence)
print("rsi =", iv.rsi, "macd_hist =", iv.macd_hist, "atr =", iv.atr, "vwap =", iv.vwap)
print("screener score =", score, "price =", price)
