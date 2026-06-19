package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.IndicatorEngine;
import com.stock.tradingbot.core.model.Bar;
import com.stock.tradingbot.llm.ClaudeClient;
import com.stock.tradingbot.llm.ClaudeClient.SystemBlock;
import com.stock.tradingbot.llm.JsonExtract;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Daily stock selection — Java port of {@code watch_list_agent.py}. Scores the universe,
 * asks Claude to pick 10–15, falls back to a quantitative top-N, writes watch_list.txt.
 */
@Component
public class WatchListAgent {

    private static final Logger log = LoggerFactory.getLogger(WatchListAgent.class);

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;
    private final AlpacaClient alpaca;
    private final ClaudeClient claude;
    private final ObjectMapper mapper;

    public WatchListAgent(AppProperties props, BotPaths paths, StateStore store,
                          AlpacaClient alpaca, ClaudeClient claude, ObjectMapper mapper) {
        this.props = props;
        this.paths = paths;
        this.store = store;
        this.alpaca = alpaca;
        this.claude = claude;
        this.mapper = mapper;
    }

    public List<String> loadUniverse() {
        var src = store.exists(paths.dailyTradeableFile())
                ? paths.dailyTradeableFile() : paths.tickersFile();
        return store.readLines(src).stream().map(String::toUpperCase).toList();
    }

    public List<String> run() {
        List<String> universe = loadUniverse();
        log.info("Scoring {} stocks for today's watch list…", universe.size());

        List<Map<String, Object>> scored = new ArrayList<>();
        for (String sym : universe) {
            Map<String, Object> s = scoreStock(sym);
            if (s != null) {
                scored.add(s);
            }
        }
        if (scored.isEmpty()) {
            log.error("No stocks scored — watch list empty.");
            return List.of();
        }

        String memory = store.readText(paths.strategyMemoryFile(), "");
        List<SystemBlock> system = new ArrayList<>();
        system.add(SystemBlock.cached(
                "Select 10–15 stocks for intraday trading from the candidates. Prefer vol_spike>1.5, "
                + "atr_pct>1.5%, notable gap_pct.\n"
                + "Output JSON only: {\"picks\":[\"SYM\",...],"
                + "\"reasons\":{\"SYM\":\"<=12 words: why picked, or why skipped\"}}.\n"
                + "Give a reason for EVERY candidate (picked and not). No text outside the JSON."));
        if (!memory.isEmpty()) {
            system.add(SystemBlock.cached("Strategy memory:\n" + memory));
        }

        List<String> watchList;
        Map<String, String> reasons = new LinkedHashMap<>();
        try {
            String user = "Stocks:\n" + mapper.writeValueAsString(scored) + "\n\nPick 10–15.";
            String text = claude.create(1200, system, user).text();
            watchList = parsePicks(text, reasons);
            if (watchList == null) {
                watchList = fallback(scored);
            }
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("Watch list Claude step failed ({}), using quantitative fallback.", e.toString());
            watchList = fallback(scored);
        }

        if (watchList.size() > props.watchListMax()) {
            watchList = watchList.subList(0, props.watchListMax());
        }
        store.writeLines(paths.watchListFile(), watchList);
        persistReasoning(scored, watchList, reasons);
        log.info("Watch list ({} stocks): {}", watchList.size(), watchList);
        return watchList;
    }

    /**
     * Parses Claude's {@code {"picks":[...],"reasons":{...}}} response, filling {@code reasons}
     * (keyed by upper-case symbol). Falls back to a bare ticker array (legacy format). Returns the
     * picks, or null if neither shape parses.
     */
    List<String> parsePicks(String text, Map<String, String> reasons) {
        String objStr = JsonExtract.object(text);
        if (objStr != null) {
            try {
                Map<String, Object> obj = mapper.readValue(objStr, new TypeReference<>() {});
                if (obj.get("reasons") instanceof Map<?, ?> rm) {
                    rm.forEach((k, v) -> reasons.put(String.valueOf(k).toUpperCase(), String.valueOf(v)));
                }
                if (obj.get("picks") instanceof List<?> picks) {
                    return new ArrayList<>(picks.stream().map(p -> String.valueOf(p).toUpperCase()).toList());
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // fall through to array parse
            }
        }
        String arr = JsonExtract.array(text);
        if (arr != null) {
            try {
                List<String> picks = mapper.readValue(arr, new TypeReference<>() {});
                return new ArrayList<>(picks.stream().map(String::toUpperCase).toList());
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // fall through
            }
        }
        return null;
    }

    /** One candidate row: the quant metrics + whether it was picked + Claude's reason. */
    static List<Map<String, Object>> buildReasoningCandidates(
            List<Map<String, Object>> scored, List<String> watchList, Map<String, String> reasons) {
        var picked = new java.util.HashSet<>(watchList);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : scored) {
            String sym = String.valueOf(s.get("symbol")).toUpperCase();
            Map<String, Object> c = new LinkedHashMap<>(s);
            c.put("symbol", sym);
            c.put("picked", picked.contains(sym));
            c.put("reason", reasons.getOrDefault(sym, ""));
            out.add(c);
        }
        return out;
    }

    private void persistReasoning(List<Map<String, Object>> scored, List<String> watchList,
                                  Map<String, String> reasons) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("picks", watchList);
        doc.put("candidates", buildReasoningCandidates(scored, watchList, reasons));
        store.writeJson(paths.watchListReasoningFile(), doc);
    }

    private List<String> fallback(List<Map<String, Object>> scored) {
        return scored.stream()
                .sorted(Comparator.comparingDouble(
                        (Map<String, Object> s) -> num(s.get("vol_spike")) * num(s.get("atr_pct"))).reversed())
                .limit(15)
                .map(s -> (String) s.get("symbol"))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    Map<String, Object> scoreStock(String symbol) {
        List<Bar> daily;
        try {
            daily = alpaca.getDailyBars(symbol, 30);
        } catch (RuntimeException e) {
            log.warn("Scoring failed for {}: {}", symbol, e.getMessage());
            return null;
        }
        int n = daily.size();
        if (n < 5) {
            return null;
        }
        double close = daily.get(n - 1).close();
        double avgVol20 = 0;
        int from = Math.max(0, n - 20);
        for (int i = from; i < n; i++) {
            avgVol20 += daily.get(i).volume();
        }
        avgVol20 /= (n - from);
        double volSpike = avgVol20 > 0 ? daily.get(n - 1).volume() / avgVol20 : 1.0;
        double atrPct = IndicatorEngine.dailyAtrPct(daily, 14);
        double gapPct = n >= 2
                ? (daily.get(n - 1).open() - daily.get(n - 2).close()) / daily.get(n - 2).close() * 100
                : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("symbol", symbol);
        out.put("price", round(close, 2));
        out.put("vol_spike", round(volSpike, 2));
        out.put("atr_pct", round(atrPct, 2));
        out.put("gap_pct", round(gapPct, 2));
        return out;
    }

    private static double num(Object o) {
        return ((Number) o).doubleValue();
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
