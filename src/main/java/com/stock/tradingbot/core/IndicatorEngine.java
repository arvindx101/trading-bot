package com.stock.tradingbot.core;

import com.stock.tradingbot.core.model.Bar;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Computes technical indicators + composite score from price bars — a faithful Java port of
 * the Python {@code indicator_engine.py}. The pandas {@code ewm}/{@code rolling} semantics
 * (adjust true/false, NaN handling, ddof=1, min_periods) are reproduced exactly so values
 * match the original engine bit-for-bit (verified by IndicatorEngineParityTest).
 */
@Component
public class IndicatorEngine {

    private static final Logger log = LoggerFactory.getLogger(IndicatorEngine.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ssxxx");
    private static final double NaN = Double.NaN;

    private static final String[] SIGNAL_KEYS = {
            "VWAP", "RSI", "Daily Volume Trend", "MACD", "EMA 9/21 Crossover",
            "Bollinger Bands", "VWAP StdDev Bands", "ATR", "Stochastic Oscillator",
            "OBV", "RSI Slope"
    };

    /** ATR(period) of daily bars as a percent of the latest close (screener/watch-list). */
    public static double dailyAtrPct(List<Bar> daily, int period) {
        double[] high = field(daily, Bar::high);
        double[] low = field(daily, Bar::low);
        double[] close = field(daily, Bar::close);
        double[] atr = atr(high, low, close, period);
        return atr[atr.length - 1] / close[close.length - 1] * 100.0;
    }

    public IndicatorValues compute(String symbol, List<Bar> bars, List<Bar> dailyBars,
                                   OffsetDateTime asOf, Map<String, Double> weights) {
        if (bars == null || bars.size() < 30) {
            log.warn("Insufficient bars for {}: {}", symbol, bars == null ? 0 : bars.size());
            return null;
        }

        int n = bars.size();
        double[] high = field(bars, Bar::high);
        double[] low = field(bars, Bar::low);
        double[] close = field(bars, Bar::close);
        double[] volume = field(bars, b -> (double) b.volume());

        // ── VWAP resets at market open; here computed over today's bars (or all). ──
        OffsetDateTime ref = (asOf != null) ? asOf : OffsetDateTime.now(ET);
        LocalDate refDate = ref.atZoneSameInstant(ET).toLocalDate();
        long openEpoch = refDate.atTime(9, 30).atZone(ET).toInstant().toEpochMilli();
        int firstTodayIdx = n;
        for (int i = 0; i < n; i++) {
            if (bars.get(i).timestamp().toEpochMilli() >= openEpoch) {
                firstTodayIdx = i;
                break;
            }
        }
        int todayCount = n - firstTodayIdx;
        int vStart = (todayCount >= 2) ? firstTodayIdx : 0;     // df_vwap = today or full
        double[] vwap = vwap(high, low, close, volume, vStart);
        double[][] bands = vwapBands(high, low, close, volume, vwap, vStart);

        double[] rsi = rsi(close, 14);
        double[][] macd = macd(close, 12, 26, 9);
        double[][] bb = bollinger(close, 20, 2.0);
        double[] ema9 = emaAdjustFalse(close, 2.0 / (9 + 1));
        double[] ema21 = emaAdjustFalse(close, 2.0 / (21 + 1));
        double[] atr = atr(high, low, close, 14);
        double[] volRatio = volumeRatio(volume, 20);
        double[][] stoch = stochastic(high, low, close, 14, 3);
        double[] obv = obv(close, volume);

        double obvTrend = 0.0;
        if (n >= 6) {
            double obvChange = obv[n - 1] - obv[n - 6];
            double volScale = mean(volume, n - 5, n) * 5 + 1e-9;
            obvTrend = clip(obvChange / volScale, -1.0, 1.0);
        }

        // VWAP slope: % change over last 10 bars of the (non-NaN) vwap series.
        double vwapSlope = 0.0;
        int vlen = n - vStart;                    // vwap is non-NaN from vStart..n-1
        if (vlen >= 11) {
            double v0 = vwap[n - 11];
            double v1 = vwap[n - 1];
            vwapSlope = (v0 > 0) ? (v1 - v0) / v0 * 100.0 : 0.0;
        }

        // RSI slope: point change over last 6 non-NaN RSI values.
        double rsiSlope = 0.0;
        int rsiFirst = firstValid(rsi);
        int rsiValid = (rsiFirst < 0) ? 0 : n - rsiFirst;
        if (rsiValid >= 6) {
            rsiSlope = rsi[n - 1] - rsi[n - 6];
        }

        double[] dailyStats = dailyVolumeStats(dailyBars);

        double price = close[n - 1];
        String ts = OffsetDateTime.ofInstant(bars.get(n - 1).timestamp(), ZoneOffset.UTC).format(TS_FMT);

        // Rounded fields (the composite reads these rounded values, matching Python).
        double vwapSlopeR = round(vwapSlope, 4);
        double rsiSlopeR = round(rsiSlope, 2);
        double dailyRatio = dailyStats[0];   // already rounded in stats
        double dailyTrend = dailyStats[1];
        double dailyMean = dailyStats[2];

        Map<String, Double> vals = new LinkedHashMap<>();
        vals.put("current_price", price);
        vals.put("vwap", safe(vwap, price));
        vals.put("atr", safe(atr, 0.0));
        vals.put("rsi", safe(rsi, 50.0));
        vals.put("macd_hist", safe(macd[2], 0.0));
        vals.put("bb_upper", safe(bb[0], price));
        vals.put("bb_lower", safe(bb[2], price));
        vals.put("ema9", safe(ema9, price));
        vals.put("ema21", safe(ema21, price));
        vals.put("stoch_k", safe(stoch[0], 50.0));
        vals.put("stoch_d", safe(stoch[1], 50.0));
        vals.put("obv_trend", obvTrend);
        vals.put("vwap_slope", vwapSlopeR);
        vals.put("rsi_slope", rsiSlopeR);
        vals.put("daily_volume_ratio", dailyRatio);
        vals.put("daily_volume_trend", dailyTrend);

        double[] comp = composite(vals, weights);   // {compositeScore, confidence}, signal below
        double raw = comp[0];
        double confidence = comp[1];
        String signal = raw > 15 ? "BUY" : (raw < -15 ? "SELL" : "HOLD");

        return new IndicatorValues(
                symbol, ts, price,
                safe(vwap, price), safe(bands[0], price), safe(bands[1], price),
                safe(bands[2], price), safe(bands[3], price),
                safe(rsi, 50.0), safe(macd[0], 0.0), safe(macd[1], 0.0), safe(macd[2], 0.0),
                safe(bb[0], price), safe(bb[1], price), safe(bb[2], price),
                safe(ema9, price), safe(ema21, price), safe(atr, 0.0),
                safe(volRatio, 1.0), safe(stoch[0], 50.0), safe(stoch[1], 50.0),
                obv[n - 1], vwapSlopeR, rsiSlopeR,
                dailyRatio, dailyTrend, dailyMean,
                round(raw, 2), signal, round(confidence, 1));
    }

    // ── Composite score (returns {rawScore, confidence}) ──────────────────────

    /**
     * Per-indicator directional sub-scores in [-1, 1], keyed by indicator-weight name. The
     * composite is the weighted average of these. Exposed (and null-safe via defaults) so the
     * learning agent can ground each indicator's credit on the actual entry reading vs. realized
     * P&L, rather than on an LLM's after-the-fact labels. (OBV uses the internal {@code obv_trend}
     * key, which isn't persisted on a trade record, so it reads 0/neutral when reconstructed.)
     */
    public static Map<String, Double> indicatorScores(Map<String, Double> v) {
        double price = v.getOrDefault("current_price", 0.0);
        double vwap = v.getOrDefault("vwap", 0.0);
        double atrRaw = v.getOrDefault("atr", 0.0);
        double atr = (atrRaw != 0.0) ? atrRaw : 1.0;

        double sVwap = clamp((price - vwap) / (atr * 2 + 1e-9));
        double sRsi = clamp((v.getOrDefault("rsi", 50.0) - 50) / 25);
        double sMacd = clamp(v.getOrDefault("macd_hist", 0.0) / (atr * 0.1 + 1e-9));

        double bbUpper = v.getOrDefault("bb_upper", 0.0);
        double bbLower = v.getOrDefault("bb_lower", 0.0);
        double bbRange = bbUpper - bbLower;
        double sBb = bbRange > 0
                ? clamp(2 * (price - (bbUpper + bbLower) / 2) / (bbRange + 1e-9)) : 0.0;

        double sEma = clamp((v.getOrDefault("ema9", 0.0) - v.getOrDefault("ema21", 0.0))
                / (price * 0.005 + 1e-9));
        double sDailyVol = clamp(v.getOrDefault("daily_volume_trend", 0.0));
        double sVwapStd = clamp(v.getOrDefault("vwap_slope", 0.0) / 0.5);
        double sStoch = clamp((v.getOrDefault("stoch_k", 0.0) - v.getOrDefault("stoch_d", 0.0)) / 30);
        double sRsiSlope = clamp(v.getOrDefault("rsi_slope", 0.0) / 15);
        double sObv = clamp(v.getOrDefault("obv_trend", 0.0));

        Map<String, Double> scores = new LinkedHashMap<>();
        scores.put("VWAP", sVwap);
        scores.put("RSI", sRsi);
        scores.put("Daily Volume Trend", sDailyVol);
        scores.put("MACD", sMacd);
        scores.put("EMA 9/21 Crossover", sEma);
        scores.put("Bollinger Bands", sBb);
        scores.put("VWAP StdDev Bands", sVwapStd);
        scores.put("ATR", 0.0);
        scores.put("Stochastic Oscillator", sStoch);
        scores.put("OBV", sObv);
        scores.put("RSI Slope", sRsiSlope);
        return scores;
    }

    private static double[] composite(Map<String, Double> v, Map<String, Double> weights) {
        Map<String, Double> scores = indicatorScores(v);
        double totalW = weights.values().stream().mapToDouble(Double::doubleValue).sum();
        double weighted = 0.0;
        for (String k : SIGNAL_KEYS) {
            weighted += weights.getOrDefault(k, 0.0) * scores.get(k);
        }
        double raw = totalW > 0 ? (weighted / totalW) * 100 : 0.0;

        double volConfMult = clip(v.getOrDefault("daily_volume_ratio", 1.0), 0.5, 1.5);
        double confidence = Math.min(100.0, Math.abs(raw) * volConfMult);
        return new double[]{raw, confidence};
    }

    // ── Indicator math (pandas-equivalent) ────────────────────────────────────

    private static double[] vwap(double[] h, double[] l, double[] c, double[] vol, int start) {
        int n = h.length;
        double[] out = new double[n];
        java.util.Arrays.fill(out, NaN);
        double cumVol = 0, cumTpVol = 0;
        for (int i = start; i < n; i++) {
            double tp = (h[i] + l[i] + c[i]) / 3;
            cumVol += vol[i];
            cumTpVol += tp * vol[i];
            out[i] = (cumVol == 0) ? NaN : cumTpVol / cumVol;
        }
        return out;
    }

    private static double[][] vwapBands(double[] h, double[] l, double[] c, double[] vol,
                                        double[] vwap, int start) {
        int n = h.length;
        double[] u1 = new double[n], l1 = new double[n], u2 = new double[n], l2 = new double[n];
        java.util.Arrays.fill(u1, NaN);
        java.util.Arrays.fill(l1, NaN);
        java.util.Arrays.fill(u2, NaN);
        java.util.Arrays.fill(l2, NaN);
        double cumVol = 0, cumVar = 0;
        for (int i = start; i < n; i++) {
            double tp = (h[i] + l[i] + c[i]) / 3;
            cumVol += vol[i];
            cumVar += Math.pow(tp - vwap[i], 2) * vol[i];
            double std = Math.sqrt(cumVol == 0 ? NaN : cumVar / cumVol);
            u1[i] = vwap[i] + std;
            l1[i] = vwap[i] - std;
            u2[i] = vwap[i] + 2 * std;
            l2[i] = vwap[i] - 2 * std;
        }
        return new double[][]{u1, l1, u2, l2};
    }

    private static double[] rsi(double[] close, int period) {
        int n = close.length;
        double[] gain = new double[n], loss = new double[n];
        gain[0] = NaN;
        loss[0] = NaN;
        for (int i = 1; i < n; i++) {
            double d = close[i] - close[i - 1];
            gain[i] = Math.max(d, 0);
            loss[i] = Math.max(-d, 0);
        }
        double alpha = 1.0 / period;                 // com = period-1 → alpha = 1/period
        double[] avgGain = ewmAdjustTrue(gain, alpha, period);
        double[] avgLoss = ewmAdjustTrue(loss, alpha, period);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (Double.isNaN(avgGain[i])) {
                out[i] = NaN;
            } else if (avgLoss[i] == 0) {
                out[i] = 100.0;
            } else {
                out[i] = 100 - (100 / (1 + avgGain[i] / avgLoss[i]));
            }
        }
        return out;
    }

    private static double[][] macd(double[] close, int fast, int slow, int signal) {
        double[] emaFast = emaAdjustFalse(close, 2.0 / (fast + 1));
        double[] emaSlow = emaAdjustFalse(close, 2.0 / (slow + 1));
        int n = close.length;
        double[] line = new double[n], hist = new double[n];
        for (int i = 0; i < n; i++) {
            line[i] = emaFast[i] - emaSlow[i];
        }
        double[] sig = emaAdjustFalse(line, 2.0 / (signal + 1));
        for (int i = 0; i < n; i++) {
            hist[i] = line[i] - sig[i];
        }
        return new double[][]{line, sig, hist};
    }

    private static double[][] bollinger(double[] close, int period, double mult) {
        double[] mid = rollingMean(close, period);
        double[] std = rollingStd(close, period);
        int n = close.length;
        double[] up = new double[n], lo = new double[n];
        for (int i = 0; i < n; i++) {
            up[i] = mid[i] + mult * std[i];
            lo[i] = mid[i] - mult * std[i];
        }
        return new double[][]{up, mid, lo};
    }

    private static double[] atr(double[] h, double[] l, double[] c, int period) {
        int n = h.length;
        double[] tr = new double[n];
        tr[0] = h[0] - l[0];     // pandas max(axis=1) skips the NaN shift terms at i=0
        for (int i = 1; i < n; i++) {
            tr[i] = Math.max(h[i] - l[i], Math.max(Math.abs(h[i] - c[i - 1]), Math.abs(l[i] - c[i - 1])));
        }
        return ewmAdjustTrue(tr, 1.0 / period, period);
    }

    private static double[] volumeRatio(double[] vol, int period) {
        double[] avg = rollingMean(vol, period);
        int n = vol.length;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            out[i] = (Double.isNaN(avg[i]) || avg[i] == 0) ? NaN : vol[i] / avg[i];
        }
        return out;
    }

    private static double[][] stochastic(double[] h, double[] l, double[] c, int kP, int dP) {
        int n = c.length;
        double[] lowMin = rollingMin(l, kP);
        double[] highMax = rollingMax(h, kP);
        double[] k = new double[n];
        for (int i = 0; i < n; i++) {
            double denom = highMax[i] - lowMin[i];
            k[i] = (Double.isNaN(denom) || denom == 0) ? NaN : 100 * (c[i] - lowMin[i]) / denom;
        }
        double[] d = rollingMean(k, dP);
        return new double[][]{k, d};
    }

    private static double[] obv(double[] close, double[] vol) {
        int n = close.length;
        double[] out = new double[n];
        double cum = 0;
        for (int i = 0; i < n; i++) {
            double dir = (i == 0) ? 0 : Math.signum(close[i] - close[i - 1]);
            cum += dir * vol[i];
            out[i] = cum;
        }
        return out;
    }

    private static double[] dailyVolumeStats(List<Bar> daily) {
        if (daily == null || daily.size() < 3) {
            return new double[]{1.0, 0.0, 0.0};
        }
        // Drop the most-recent (possibly partial) day, then take the last 5 complete days.
        int complete = daily.size() - 1;
        int from = Math.max(0, complete - 5);
        int len = complete - from;
        if (len < 2) {
            return new double[]{1.0, 0.0, 0.0};
        }
        double[] vols = new double[len];
        for (int i = 0; i < len; i++) {
            vols[i] = daily.get(from + i).volume();
        }
        double mean = mean(vols, 0, len);
        if (mean <= 0) {
            return new double[]{1.0, 0.0, 0.0};
        }
        double ratio = vols[len - 1] / mean;
        // Linear regression slope of (vols/mean) vs index, normalized to ±1 at ±10%/day.
        double xbar = (len - 1) / 2.0;
        double ybar = 0;
        for (double vv : vols) {
            ybar += vv / mean;
        }
        ybar /= len;
        double num = 0, den = 0;
        for (int i = 0; i < len; i++) {
            num += (i - xbar) * (vols[i] / mean - ybar);
            den += (i - xbar) * (i - xbar);
        }
        double slope = num / den;
        double trend = clip(slope / 0.10, -1.0, 1.0);
        return new double[]{round(ratio, 3), round(trend, 3), round(mean, 0)};
    }

    // ── pandas ewm/rolling primitives ─────────────────────────────────────────

    /** ewm(adjust=False).mean() over a NaN-free series (seeded at the first value). */
    private static double[] emaAdjustFalse(double[] x, double alpha) {
        int n = x.length;
        double[] out = new double[n];
        out[0] = x[0];
        for (int i = 1; i < n; i++) {
            out[i] = alpha * x[i] + (1 - alpha) * out[i - 1];
        }
        return out;
    }

    /** ewm(adjust=True, ignore_na=False, min_periods).mean() with NaN handling. */
    private static double[] ewmAdjustTrue(double[] x, double alpha, int minPeriods) {
        int n = x.length;
        double[] out = new double[n];
        double num = 0, den = 0;
        int count = 0;
        double decay = 1 - alpha;
        for (int i = 0; i < n; i++) {
            if (Double.isNaN(x[i])) {
                num *= decay;
                den *= decay;
            } else {
                num = x[i] + decay * num;
                den = 1 + decay * den;
                count++;
            }
            out[i] = (count >= minPeriods && den != 0) ? num / den : NaN;
        }
        return out;
    }

    private static double[] rollingMean(double[] x, int w) {
        int n = x.length;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (i < w - 1) {
                out[i] = NaN;
                continue;
            }
            double s = 0;
            boolean nan = false;
            for (int j = i - w + 1; j <= i; j++) {
                if (Double.isNaN(x[j])) {
                    nan = true;
                    break;
                }
                s += x[j];
            }
            out[i] = nan ? NaN : s / w;
        }
        return out;
    }

    private static double[] rollingStd(double[] x, int w) {
        int n = x.length;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (i < w - 1) {
                out[i] = NaN;
                continue;
            }
            double m = 0;
            for (int j = i - w + 1; j <= i; j++) {
                m += x[j];
            }
            m /= w;
            double ss = 0;
            for (int j = i - w + 1; j <= i; j++) {
                ss += (x[j] - m) * (x[j] - m);
            }
            out[i] = Math.sqrt(ss / (w - 1));     // ddof=1 (sample std)
        }
        return out;
    }

    private static double[] rollingMin(double[] x, int w) {
        int n = x.length;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (i < w - 1) {
                out[i] = NaN;
                continue;
            }
            double m = Double.POSITIVE_INFINITY;
            for (int j = i - w + 1; j <= i; j++) {
                m = Math.min(m, x[j]);
            }
            out[i] = m;
        }
        return out;
    }

    private static double[] rollingMax(double[] x, int w) {
        int n = x.length;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (i < w - 1) {
                out[i] = NaN;
                continue;
            }
            double m = Double.NEGATIVE_INFINITY;
            for (int j = i - w + 1; j <= i; j++) {
                m = Math.max(m, x[j]);
            }
            out[i] = m;
        }
        return out;
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static double safe(double[] s, double fallback) {
        double v = s[s.length - 1];
        return Double.isNaN(v) ? fallback : v;
    }

    private static int firstValid(double[] x) {
        for (int i = 0; i < x.length; i++) {
            if (!Double.isNaN(x[i])) {
                return i;
            }
        }
        return -1;
    }

    private static double mean(double[] x, int from, int to) {
        double s = 0;
        for (int i = from; i < to; i++) {
            s += x[i];
        }
        return s / (to - from);
    }

    private static double clamp(double v) {
        return Math.max(-1.0, Math.min(1.0, v));
    }

    private static double clip(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }

    private interface DoubleField {
        double get(Bar b);
    }

    private static double[] field(List<Bar> bars, DoubleField f) {
        double[] out = new double[bars.size()];
        for (int i = 0; i < bars.size(); i++) {
            out[i] = f.get(bars.get(i));
        }
        return out;
    }
}
