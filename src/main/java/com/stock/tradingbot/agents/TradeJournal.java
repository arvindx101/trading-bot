package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.core.IndicatorValues;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Trade journal append + CLOSE-record builder — Java port of the helpers in trading_agent.py. */
@Component
public class TradeJournal {

    private final BotPaths paths;
    private final StateStore store;
    private final ObjectMapper mapper;

    public TradeJournal(BotPaths paths, StateStore store, ObjectMapper mapper) {
        this.paths = paths;
        this.store = store;
        this.mapper = mapper;
    }

    public List<Map<String, Object>> load() {
        return store.readJson(paths.tradeJournalFile(), new TypeReference<>() {}, ArrayList::new);
    }

    public void append(Map<String, Object> entry) {
        List<Map<String, Object>> journal = load();
        journal.add(entry);
        store.writeJson(paths.tradeJournalFile(), journal);
    }

    /**
     * Builds a CLOSE journal entry from a stored open-position map. P&L is derived from
     * pos["entry_price"] and exitPrice; iv (per-cycle close only) captures exit indicators.
     */
    public Map<String, Object> buildCloseRecord(String symbol, Map<String, Object> pos,
                                                double exitPrice, String closeReason,
                                                String timestamp, IndicatorValues iv) {
        double entryPrice = num(pos.get("entry_price"));
        double qty = num(pos.get("qty"));
        double pnlPct = (exitPrice - entryPrice) / entryPrice * 100;
        double pnlDollar = (exitPrice - entryPrice) * qty;

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("type", "CLOSE");
        r.put("symbol", symbol);
        r.put("timestamp", timestamp);
        r.put("exit_price", round(exitPrice, 4));
        r.put("entry_price", round(entryPrice, 4));
        r.put("qty", qty);
        r.put("pnl_pct", round(pnlPct, 2));
        r.put("pnl_dollar", round(pnlDollar, 2));
        r.put("close_reason", closeReason);
        r.put("entry_composite_score", pos.get("entry_composite_score"));
        r.put("exit_composite_score", iv != null ? iv.compositeScore() : null);
        r.put("exit_indicators", iv != null ? mapper.convertValue(iv, Map.class) : Map.of());
        r.put("entry_indicators", pos.getOrDefault("entry_indicators", Map.of()));
        r.put("entry_sentiment_score", pos.get("entry_sentiment_score"));
        r.put("claude_reasoning", pos.getOrDefault("claude_reasoning", ""));
        r.put("indicator_signals_at_entry", pos.getOrDefault("indicator_signals", Map.of()));
        return r;
    }

    static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
