package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.IndicatorEngine;
import com.stock.tradingbot.llm.ClaudeClient;
import com.stock.tradingbot.llm.ClaudeClient.SystemBlock;
import com.stock.tradingbot.llm.JsonExtract;
import com.stock.tradingbot.market.TradingParamsStore;
import com.stock.tradingbot.market.VixRegime;
import com.stock.tradingbot.market.VixRegimeData;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Post-market learning. Rather than tuning on a single noisy day, it accumulates a clean,
 * outlier-free batch of closed trades and only updates once the sample is statistically
 * meaningful. Indicator-weight credit is grounded on each indicator's actual entry reading vs.
 * realized P&L (not an LLM's after-the-fact labels); weight and param changes are clamped and
 * regularized so a single batch — or a hallucinated suggestion — can't move the policy far.
 * Claude is used only for qualitative param suggestions and the strategy-memory rewrite.
 */
@Component
public class LearningAgent {

    private static final Logger log = LoggerFactory.getLogger(LearningAgent.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final double WEIGHT_FLOOR = 1.0;

    /** Projection sent to Claude (token-lean); full records are kept for grounded credit/stats. */
    private static final Set<String> SUMMARY_KEYS = Set.of(
            "symbol", "timestamp", "pnl_pct", "pnl_dollar", "close_reason",
            "entry_composite_score", "exit_composite_score",
            "indicator_signals_at_entry", "claude_reasoning", "entry_sentiment_score");

    private static final List<String> PARAM_KEYS = List.of(
            "entry_start_hour", "entry_end_hour", "rsi_buy_max", "rsi_buy_max_high_vol",
            "vwap_slope_min", "high_vol_position_mult", "stop_loss_pct", "take_profit_pct");

    /** Hard bounds per param (matches the prompt's stated ranges) — enforced in code, not trusted. */
    private static final Map<String, double[]> PARAM_BOUNDS = Map.of(
            "entry_start_hour", new double[]{9, 11},
            "entry_end_hour", new double[]{13, 15},
            "rsi_buy_max", new double[]{30, 80},
            "rsi_buy_max_high_vol", new double[]{25, 65},
            "vwap_slope_min", new double[]{-1.0, 0.0},
            "high_vol_position_mult", new double[]{0.25, 0.75},
            "stop_loss_pct", new double[]{1.0, 6.0},
            "take_profit_pct", new double[]{2.0, 12.0});

    /** Max change per param per update — caps how fast any single param can drift. */
    private static final Map<String, Double> PARAM_MAX_STEP = Map.of(
            "entry_start_hour", 1.0, "entry_end_hour", 1.0,
            "rsi_buy_max", 5.0, "rsi_buy_max_high_vol", 5.0,
            "vwap_slope_min", 0.2, "high_vol_position_mult", 0.1,
            "stop_loss_pct", 1.0, "take_profit_pct", 1.0);

    private static final Set<String> INT_PARAMS = Set.of(
            "entry_start_hour", "entry_end_hour", "rsi_buy_max", "rsi_buy_max_high_vol");

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;
    private final ClaudeClient claude;
    private final VixRegime vixRegime;
    private final TradingParamsStore tradingParams;
    private final WeightsStore weightsStore;
    private final TradeJournal journal;
    private final ObjectMapper mapper;

    public LearningAgent(AppProperties props, BotPaths paths, StateStore store, ClaudeClient claude,
                         VixRegime vixRegime, TradingParamsStore tradingParams, WeightsStore weightsStore,
                         TradeJournal journal, ObjectMapper mapper) {
        this.props = props;
        this.paths = paths;
        this.store = store;
        this.claude = claude;
        this.vixRegime = vixRegime;
        this.tradingParams = tradingParams;
        this.weightsStore = weightsStore;
        this.journal = journal;
        this.mapper = mapper;
    }

    /** Closed trades worth learning from: real CLOSEs, no no-signal exits, no bad-tick outliers. */
    static boolean keepForLearning(Map<String, Object> t, double maxAbsPnlPct) {
        if (!"CLOSE".equals(t.get("type"))) {
            return false;
        }
        // No-signal exit: an unknown-leg bracket close is an ambiguous near-flat reconciliation,
        // not a strategy outcome (see the 2026-06-17 phantom-fill incident).
        if ("bracket_filled_unknown_leg".equals(t.get("close_reason"))) {
            return false;
        }
        return Math.abs(num(t.get("pnl_pct"))) <= maxAbsPnlPct;   // drop bad ticks / anomalies
    }

    /** Full filtered CLOSE records since the last learned date (exclusive), within the lookback. */
    List<Map<String, Object>> recentClosedTrades(LocalDate since, LocalDate today) {
        LocalDate floor = today.minusDays(props.learningLookbackDays());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : journal.load()) {
            if (!keepForLearning(t, props.learningMaxAbsPnlPct())) {
                continue;
            }
            LocalDate d = tradeDate(t);
            if (d == null || d.isBefore(floor) || d.isAfter(today)) {
                continue;
            }
            if (since != null && !d.isAfter(since)) {
                continue;   // already learned from on or before `since`
            }
            out.add(t);
        }
        return out;
    }

    public void run() {
        if (!props.learningEnabled()) {
            log.info("Learning disabled (learning-enabled=false) — policy frozen.");
            return;
        }
        LocalDate today = LocalDate.now(ET);
        Map<String, Object> state = loadState();
        LocalDate since = parseDate(state.get("last_learned_at"));

        List<Map<String, Object>> batch = recentClosedTrades(since, today);
        if (batch.size() < props.learningMinTrades()) {
            log.info("Learning: {} clean trades since {} (need {}) — holding policy, accumulating.",
                    batch.size(), since == null ? "inception" : since, props.learningMinTrades());
            return;
        }

        Map<String, Double> currentWeights = weightsStore.load();
        Map<String, Object> currentParams = tradingParams.load();
        VixRegimeData regime = vixRegime.load();
        BatchStats stats = statsOf(batch);

        // Effect tracking + auto-revert: this batch is the forward window for the last applied
        // change. If forward performance regressed vs. the metric the change was meant to beat,
        // restore the prior policy and skip a fresh change this cycle.
        Double priorMetric = state.get("metric_at_change") instanceof Number n ? n.doubleValue() : null;
        if (props.learningAutoRevert() && state.get("prev_weights") != null && priorMetric != null) {
            if (regressed(stats.avgPnlPct(), priorMetric)) {
                Map<String, Double> prevW = loadDoubleMap(state.get("prev_weights"));
                Map<String, Object> prevP = asMap(state.get("prev_params"));
                if (!prevW.isEmpty()) {
                    weightsStore.save(prevW);
                }
                if (!prevP.isEmpty()) {
                    tradingParams.save(new LinkedHashMap<>(prevP));
                }
                log.warn("Learning AUTO-REVERT: forward avg P&L {}% < baseline {}% − margin {} over {} "
                        + "trades — restored the prior policy.", stats.avgPnlPct(), priorMetric,
                        props.learningRevertMargin(), stats.trades());
                appendRevertLog(today.toString(), stats, priorMetric);
                clearPending(today);
                return;   // don't stack a new change on top of a revert
            }
            log.info("Learning: last change validated — forward avg P&L {}% ≥ baseline {}% over {} trades.",
                    stats.avgPnlPct(), priorMetric, stats.trades());
        }

        List<Map<String, Object>> summarized = batch.stream().map(LearningAgent::summarize).toList();
        Map<String, Object> analysis = analyze(today.toString(), regime, summarized, currentWeights, currentParams);
        if (analysis == null) {
            log.error("Could not parse learning analysis — policy unchanged.");
            return;
        }

        // Weights: deterministic, score↔P&L-grounded deltas by default (else the LLM's), then
        // clamp to ±max-step, apply only learning-rate of it, and decay toward equal-weight.
        Map<String, Double> deltas = props.learningGroundedCredit()
                ? groundedDeltas(batch) : claudeDeltas(analysis);
        Map<String, Double> newWeights = applyWeightUpdate(currentWeights, deltas);
        weightsStore.save(newWeights);
        log.info("Weights updated ({}): {}", props.learningGroundedCredit() ? "grounded" : "llm", newWeights);

        // Params: clamp every LLM suggestion to hard bounds and a max per-update step.
        Map<String, Object> newParams = new LinkedHashMap<>(currentParams);
        Map<String, Object> suggested = asMap(analysis.get("suggested_params"));
        List<String> changed = new ArrayList<>();
        for (String key : PARAM_KEYS) {
            if (!suggested.containsKey(key)) {
                continue;
            }
            Object clamped = clampParam(key, suggested.get(key), currentParams.get(key));
            if (clamped != null && !numericEquals(clamped, currentParams.get(key))) {
                changed.add(key + ": " + currentParams.get(key) + " → " + clamped);
                newParams.put(key, clamped);
            }
        }
        tradingParams.save(newParams);
        log.info(changed.isEmpty() ? "Trading params unchanged." : "Trading params updated: " + String.join(", ", changed));

        appendPerformanceLog(today.toString(), regime, analysis, stats, changed, priorMetric);
        updateStrategyMemory(analysis, newWeights, newParams, regime);
        // Checkpoint the pre-change policy + the metric this change must beat next time (fix 5).
        markChange(today, currentWeights, currentParams, stats.avgPnlPct());

        log.info("Learning complete on {} trades. W:{}/L:{} | win {}% | P&L ${} | params changed: {}",
                stats.trades(), stats.wins(), stats.losses(), stats.winRatePct(), stats.totalPnlDollar(), changed.size());
    }

    /** A change regressed if forward avg P&L/trade fell below its baseline by more than the margin. */
    boolean regressed(double forwardAvgPnl, double baselineAvgPnl) {
        return forwardAvgPnl < baselineAvgPnl - props.learningRevertMargin();
    }

    // ── credit assignment & updates ─────────────────────────────────────────────

    /**
     * Grounded per-indicator weight deltas. For each clean trade we recompute the indicator's
     * directional sub-score at entry and check whether it pointed the way the trade actually went
     * ({@code sign(score) * sign(pnl)}). The per-indicator mean of that over the batch is in
     * [-1, 1]; scaling by max-step yields the proposed delta. Deterministic — no LLM judgment.
     */
    Map<String, Double> groundedDeltas(List<Map<String, Object>> batch) {
        Map<String, Double> sum = new LinkedHashMap<>();
        Map<String, Integer> cnt = new LinkedHashMap<>();
        for (Map<String, Object> t : batch) {
            double pnl = num(t.get("pnl_pct"));
            if (pnl == 0) {
                continue;
            }
            double dir = Math.signum(pnl);
            Map<String, Double> scores = IndicatorEngine.indicatorScores(toDoubleMap(asMap(t.get("entry_indicators"))));
            for (var e : scores.entrySet()) {
                if (e.getValue() == 0) {
                    continue;   // indicator had no directional reading on this trade
                }
                sum.merge(e.getKey(), Math.signum(e.getValue()) * dir, Double::sum);
                cnt.merge(e.getKey(), 1, Integer::sum);
            }
        }
        double maxStep = props.learningMaxWeightStep();
        Map<String, Double> deltas = new LinkedHashMap<>();
        for (var e : sum.entrySet()) {
            int c = cnt.getOrDefault(e.getKey(), 0);
            deltas.put(e.getKey(), c > 0 ? (e.getValue() / c) * maxStep : 0.0);
        }
        return deltas;
    }

    /** Fallback when grounded credit is off: take the LLM's weight_adjustment per indicator. */
    Map<String, Double> claudeDeltas(Map<String, Object> analysis) {
        Map<String, Double> deltas = new LinkedHashMap<>();
        for (var e : asMap(analysis.get("indicator_performance")).entrySet()) {
            deltas.put(e.getKey(), num(asMap(e.getValue()).getOrDefault("weight_adjustment", 0)));
        }
        return deltas;
    }

    /** Clamp to ±max-step, apply learning-rate of the delta, decay toward equal-weight, renormalize. */
    Map<String, Double> applyWeightUpdate(Map<String, Double> current, Map<String, Double> deltas) {
        if (current.isEmpty()) {
            return current;
        }
        double maxStep = props.learningMaxWeightStep();
        double lr = props.learningRate();
        double decay = props.learningWeightDecay();
        double mean = current.values().stream().mapToDouble(Double::doubleValue).sum() / current.size();

        Map<String, Double> out = new LinkedHashMap<>();
        for (var e : current.entrySet()) {
            double w = e.getValue();
            double d = clip(deltas.getOrDefault(e.getKey(), 0.0), -maxStep, maxStep);
            double updated = w + lr * d + decay * (mean - w);
            out.put(e.getKey(), Math.max(WEIGHT_FLOOR, updated));
        }
        double total = out.values().stream().mapToDouble(Double::doubleValue).sum();
        if (total <= 0) {
            return out;
        }
        Map<String, Double> norm = new LinkedHashMap<>();
        out.forEach((k, v) -> norm.put(k, round(v / total * 100, 2)));
        return norm;
    }

    /** Clamp an LLM param suggestion to its hard bounds and a max per-update step; null if junk. */
    static Object clampParam(String key, Object suggested, Object current) {
        Double s = toDoubleOrNull(suggested);
        if (s == null) {
            return null;
        }
        double cur = num(current);
        double step = PARAM_MAX_STEP.getOrDefault(key, Double.POSITIVE_INFINITY);
        double[] b = PARAM_BOUNDS.getOrDefault(key,
                new double[]{Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY});
        double v = clip(clip(s, cur - step, cur + step), b[0], b[1]);
        if (INT_PARAMS.contains(key)) {
            return (int) Math.rint(v);   // separate return so the int isn't widened to double
        }
        return round(v, 4);
    }

    // ── batch stats ─────────────────────────────────────────────────────────────

    record BatchStats(int trades, int wins, int losses, double totalPnlDollar,
                      double winRatePct, double avgPnlPct) {
    }

    static BatchStats statsOf(List<Map<String, Object>> batch) {
        int wins = 0;
        double totPnl = 0;
        double sumPct = 0;
        for (Map<String, Object> t : batch) {
            double pp = num(t.get("pnl_pct"));
            if (pp > 0) {
                wins++;
            }
            totPnl += num(t.get("pnl_dollar"));
            sumPct += pp;
        }
        int n = batch.size();
        return new BatchStats(n, wins, n - wins, round(totPnl, 2),
                n > 0 ? round(100.0 * wins / n, 1) : 0, n > 0 ? round(sumPct / n, 3) : 0);
    }

    // ── Claude (qualitative params + learnings) ──────────────────────────────────

    private Map<String, Object> analyze(String today, VixRegimeData regime, List<Map<String, Object>> closed,
                                        Map<String, Double> weights, Map<String, Object> params) {
        List<SystemBlock> system = List.of(SystemBlock.cached(
                "Quant analyst reviewing a batch of closed trades. Output JSON only — no text outside JSON.\n"
                + "Indicator weights are tuned separately from data; focus on params + concise learnings.\n"
                + "Param rules: entry_start_hour 9-11, entry_end_hour 13-15, rsi_buy_max 30-80, "
                + "rsi_buy_max_high_vol 25-65, vwap_slope_min -1.0 to 0.0, high_vol_position_mult 0.25-0.75.\n"
                + "Only change params with strong evidence across the batch; else keep current value."));
        String user = "Date:" + today + " Regime:" + json(regime) + "\nTrades:" + json(closed)
                + "\nWeights:" + json(weights) + "\nParams:" + json(params) + "\n\nReturn JSON:\n"
                + "{\"market_conditions\":\"<trending|ranging|high_vol|low_vol|mixed>\",\"regime_impact\":\"<=8 words>\","
                + "\"indicator_performance\":{\"<name>\":{\"accuracy_pct\":<0-100>,\"weight_adjustment\":<-5to5>,\"notes\":\"<=8 words>\"}},"
                + "\"suggested_params\":{\"entry_start_hour\":<int>,\"entry_end_hour\":<int>,\"rsi_buy_max\":<int>,"
                + "\"rsi_buy_max_high_vol\":<int>,\"vwap_slope_min\":<float>,\"high_vol_position_mult\":<float>,"
                + "\"stop_loss_pct\":<float>,\"take_profit_pct\":<float>},"
                + "\"strategy_learnings\":[\"<=10 words each, max 5 items>\"],\"per_stock_notes\":{\"<SYM>\":\"<=8 words>\"}}";
        String text = claude.create(1200, system, user).text();
        String obj = JsonExtract.object(text);
        if (obj == null) {
            return null;
        }
        try {
            return mapper.readValue(obj, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private void appendPerformanceLog(String today, VixRegimeData regime, Map<String, Object> analysis,
                                      BatchStats stats, List<String> changed, Double priorMetric) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n## ").append(today).append("\n\n");
        sb.append(String.format(java.util.Locale.US,
                "**Regime:** %s | VIX=%.1f (90d avg=%.1f) | SPY=%+.2f%%%n",
                regime.regime(), regime.vixCurrent(), regime.vixAvg90d(), regime.spyChangePct()));
        sb.append(String.format(java.util.Locale.US,
                "**Batch:** %d trades | W:%d L:%d | Win rate: %.1f%% | P&L: $%.2f | Avg P&L/trade: %+.3f%%%n",
                stats.trades(), stats.wins(), stats.losses(), stats.winRatePct(),
                stats.totalPnlDollar(), stats.avgPnlPct()));
        sb.append(String.format(java.util.Locale.US, "**Credit mode:** %s%n",
                props.learningGroundedCredit() ? "grounded (score↔P&L)" : "llm"));
        if (priorMetric != null) {
            sb.append(String.format(java.util.Locale.US,
                    "**Effect since last change:** avg P&L/trade %+.3f%% vs %+.3f%% at change → %s%n",
                    stats.avgPnlPct(), priorMetric,
                    stats.avgPnlPct() >= priorMetric ? "improved/held" : "worse (within revert margin)"));
        }
        sb.append("\n### Strategy Learnings\n\n");
        for (Object lesson : asList(analysis.get("strategy_learnings"))) {
            sb.append("- ").append(lesson).append("\n");
        }
        if (!changed.isEmpty()) {
            sb.append("\n### Param Changes\n\n");
            changed.forEach(c -> sb.append("- ").append(c).append("\n"));
        }
        sb.append("\n---\n");
        String existing = store.readText(paths.indicatorPerformanceLog(), "# Indicator Performance Log\n");
        store.writeText(paths.indicatorPerformanceLog(), existing + sb);
    }

    private void updateStrategyMemory(Map<String, Object> analysis, Map<String, Double> newWeights,
                                      Map<String, Object> newParams, VixRegimeData regime) {
        String currentMemory = store.readText(paths.strategyMemoryFile(), "");
        if (currentMemory.length() > props.strategyMemoryMaxChars()) {
            currentMemory = currentMemory.substring(currentMemory.length() - props.strategyMemoryMaxChars());
        }
        List<SystemBlock> system = List.of(SystemBlock.cached(
                "Rewrite the trading strategy memory document incorporating today's learnings.\n"
                + "Rules: bullet points only — no prose paragraphs. Numbers and conditions, not opinions.\n"
                + "Under 800 words. Remove stale/contradicted entries. Preserve hard rules.\n\n"
                + "Sections (keep all):\n## General Rules\n## Market Regime Playbook\n## Entry Filter Rules\n"
                + "## Momentum Playbook\n## Indicator Weights\n## Per-Stock Notes"));
        String user = "Analysis:" + json(analysis) + "\nWeights:" + json(newWeights)
                + "\nParams:" + json(newParams) + "\nRegime:" + json(regime)
                + "\nCurrent memory:\n" + (currentMemory.isEmpty() ? "None." : currentMemory);
        String text = claude.create(1000, system, user).text();
        store.writeText(paths.strategyMemoryFile(), text);
    }

    // ── learning state (accumulation marker) ─────────────────────────────────────

    private Path stateFile() {
        return paths.dataDir().resolve("learning_state.json");
    }

    Map<String, Object> loadState() {
        if (!store.exists(stateFile())) {
            return new LinkedHashMap<>();
        }
        return store.readJson(stateFile(), new TypeReference<>() {}, LinkedHashMap::new);
    }

    /** Record an applied change: advance the learned marker and checkpoint the pre-change policy. */
    void markChange(LocalDate today, Map<String, Double> prevWeights,
                    Map<String, Object> prevParams, double metricAtChange) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("last_learned_at", today.toString());
        state.put("last_change_at", today.toString());
        state.put("metric_at_change", metricAtChange);
        state.put("prev_weights", prevWeights);
        state.put("prev_params", prevParams);
        store.writeJson(stateFile(), state);
    }

    /** Consume the batch (advance the marker) and drop the pending checkpoint — no double-revert. */
    void clearPending(LocalDate today) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("last_learned_at", today.toString());
        store.writeJson(stateFile(), state);
    }

    private void appendRevertLog(String today, BatchStats stats, double baseline) {
        String note = String.format(java.util.Locale.US,
                "\n## %s — AUTO-REVERT\n\nForward avg P&L/trade %+.3f%% over %d trades fell below the "
                + "%+.3f%% baseline the last change was meant to beat → prior weights/params restored.\n\n---\n",
                today, stats.avgPnlPct(), stats.trades(), baseline);
        String existing = store.readText(paths.indicatorPerformanceLog(), "# Indicator Performance Log\n");
        store.writeText(paths.indicatorPerformanceLog(), existing + note);
    }

    // ── helpers ──

    static LocalDate tradeDate(Map<String, Object> t) {
        String ts = String.valueOf(t.getOrDefault("timestamp", ""));
        if (ts.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(ts.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static LocalDate parseDate(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return LocalDate.parse(o.toString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    static Map<String, Object> summarize(Map<String, Object> t) {
        Map<String, Object> s = new LinkedHashMap<>();
        for (var e : t.entrySet()) {
            if (SUMMARY_KEYS.contains(e.getKey())) {
                s.put(e.getKey(), e.getValue());
            }
        }
        return s;
    }

    private static Map<String, Double> toDoubleMap(Map<String, Object> m) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (var e : m.entrySet()) {
            if (e.getValue() instanceof Number n) {
                out.put(e.getKey(), n.doubleValue());
            }
        }
        return out;
    }

    /** A persisted weights map (from learning_state.json) back to Map&lt;String,Double&gt;. */
    private static Map<String, Double> loadDoubleMap(Object o) {
        return toDoubleMap(asMap(o));
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : Map.of();
    }

    private static List<?> asList(Object o) {
        return o instanceof List ? (List<?>) o : List.of();
    }

    private static boolean numericEquals(Object a, Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            return na.doubleValue() == nb.doubleValue();
        }
        return java.util.Objects.equals(a, b);
    }

    private static Double toDoubleOrNull(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return o == null ? null : Double.valueOf(o.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static double clip(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
