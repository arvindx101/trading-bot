package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.config.AppProperties;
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
 * Post-market learning — Java port of {@code learning_agent.py}. Claude reviews the day's
 * closed trades, then the bot adjusts indicator weights + trading params and rewrites the
 * strategy memory.
 */
@Component
public class LearningAgent {

    private static final Logger log = LoggerFactory.getLogger(LearningAgent.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private static final Set<String> SUMMARY_KEYS = Set.of(
            "symbol", "timestamp", "pnl_pct", "pnl_dollar", "close_reason",
            "entry_composite_score", "exit_composite_score",
            "indicator_signals_at_entry", "claude_reasoning", "entry_sentiment_score");

    private static final List<String> PARAM_KEYS = List.of(
            "entry_start_hour", "entry_end_hour", "rsi_buy_max", "rsi_buy_max_high_vol",
            "vwap_slope_min", "high_vol_position_mult", "stop_loss_pct", "take_profit_pct");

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

    List<Map<String, Object>> loadTodaysClosedTrades() {
        String today = LocalDate.now(ET).toString();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : journal.load()) {
            // Skip no-signal exits: an unknown-leg bracket close is an ambiguous near-flat
            // reconciliation (entry/EOD), not a strategy outcome — learning from it poisons
            // weights and rules. See the 2026-06-17 phantom-fill incident.
            if ("bracket_filled_unknown_leg".equals(t.get("close_reason"))) {
                continue;
            }
            if ("CLOSE".equals(t.get("type"))
                    && String.valueOf(t.getOrDefault("timestamp", "")).startsWith(today)) {
                Map<String, Object> summary = new LinkedHashMap<>();
                for (var e : t.entrySet()) {
                    if (SUMMARY_KEYS.contains(e.getKey())) {
                        summary.put(e.getKey(), e.getValue());
                    }
                }
                out.add(summary);
            }
        }
        return out;
    }

    public void run() {
        String today = LocalDate.now(ET).toString();
        List<Map<String, Object>> closed = loadTodaysClosedTrades();
        if (closed.isEmpty()) {
            log.info("No closed trades today — nothing to learn from.");
            return;
        }

        Map<String, Double> currentWeights = weightsStore.load();
        Map<String, Object> currentParams = tradingParams.load();
        VixRegimeData regime = vixRegime.load();

        Map<String, Object> analysis = analyze(today, regime, closed, currentWeights, currentParams);
        if (analysis == null) {
            log.error("Could not parse learning agent analysis.");
            return;
        }

        // Step 2: update indicator weights.
        Map<String, Double> newWeights = new LinkedHashMap<>(currentWeights);
        Map<String, Object> perf = asMap(analysis.get("indicator_performance"));
        for (var e : perf.entrySet()) {
            if (newWeights.containsKey(e.getKey())) {
                double adj = num(asMap(e.getValue()).getOrDefault("weight_adjustment", 0));
                newWeights.put(e.getKey(), Math.max(1.0, newWeights.get(e.getKey()) + adj));
            }
        }
        double total = newWeights.values().stream().mapToDouble(Double::doubleValue).sum();
        if (total > 0) {
            Map<String, Double> normalized = new LinkedHashMap<>();
            newWeights.forEach((k, v) -> normalized.put(k, round(v / total * 100, 2)));
            newWeights = normalized;
        }
        weightsStore.save(newWeights);
        log.info("Weights updated: {}", newWeights);

        // Step 3: update trading params.
        Map<String, Object> suggested = asMap(analysis.get("suggested_params"));
        Map<String, Object> newParams = new LinkedHashMap<>(currentParams);
        List<String> changed = new ArrayList<>();
        for (String key : PARAM_KEYS) {
            if (suggested.containsKey(key) && !numericEquals(suggested.get(key), currentParams.get(key))) {
                changed.add(key + ": " + currentParams.get(key) + " → " + suggested.get(key));
                newParams.put(key, suggested.get(key));
            }
        }
        tradingParams.save(newParams);
        log.info(changed.isEmpty() ? "Trading params unchanged today."
                : "Trading params updated: " + String.join(", ", changed));

        appendPerformanceLog(today, regime, analysis, currentWeights, newWeights, changed);
        updateStrategyMemory(analysis, newWeights, newParams, regime);

        log.info("Learning agent complete. W:{}/L:{}, P&L=${} | Regime={} | Params changed: {}",
                analysis.get("winning_trades"), analysis.get("losing_trades"),
                analysis.getOrDefault("total_pnl_dollar", 0), regime.regime(), changed.size());
    }

    private Map<String, Object> analyze(String today, VixRegimeData regime, List<Map<String, Object>> closed,
                                        Map<String, Double> weights, Map<String, Object> params) {
        List<SystemBlock> system = List.of(SystemBlock.cached(
                "Quant analyst reviewing closed trades. Output JSON only — no text outside JSON.\n"
                + "Weight rules: max ±5/indicator/day, total must sum to 100.\n"
                + "Param rules: entry_start_hour 9-11, entry_end_hour 13-15, rsi_buy_max 30-80, "
                + "rsi_buy_max_high_vol 25-65, vwap_slope_min -1.0 to 0.0, high_vol_position_mult 0.25-0.75.\n"
                + "Only change params with strong evidence; else keep current value."));
        String user = "Date:" + today + " Regime:" + json(regime) + "\nTrades:" + json(closed)
                + "\nWeights:" + json(weights) + "\nParams:" + json(params) + "\n\nReturn JSON:\n"
                + "{\"total_trades\":<int>,\"winning_trades\":<int>,\"losing_trades\":<int>,"
                + "\"total_pnl_dollar\":<float>,\"win_rate_pct\":<float>,"
                + "\"market_conditions\":\"<trending|ranging|high_vol|low_vol|mixed>\",\"regime_impact\":\"<=8 words>\","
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
                                      Map<String, Double> oldW, Map<String, Double> newW, List<String> changed) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n## ").append(today).append("\n\n");
        sb.append(String.format(java.util.Locale.US,
                "**Regime:** %s | VIX=%.1f (90d avg=%.1f) | SPY=%+.2f%%%n",
                regime.regime(), regime.vixCurrent(), regime.vixAvg90d(), regime.spyChangePct()));
        sb.append(String.format(java.util.Locale.US, "**Trades:** %s total | W:%s L:%s | Win rate: %s%% | P&L: $%s%n",
                analysis.getOrDefault("total_trades", 0), analysis.getOrDefault("winning_trades", 0),
                analysis.getOrDefault("losing_trades", 0), analysis.getOrDefault("win_rate_pct", 0),
                analysis.getOrDefault("total_pnl_dollar", 0)));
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

    // ── helpers ──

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

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
