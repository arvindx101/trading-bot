package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Loads/saves indicator_weights.json (learned per-indicator weights). */
@Component
public class WeightsStore {

    /**
     * Vetted baseline weights (sum 100). Seeded when no learned file exists so the bot works on a
     * fresh checkout — the learned file is intentionally untracked (see .gitignore) so deploys
     * don't reset it. The learning loop evolves the weights from this baseline.
     */
    static final Map<String, Double> DEFAULT_WEIGHTS = Map.ofEntries(
            Map.entry("VWAP", 19.44), Map.entry("RSI", 16.67),
            Map.entry("EMA 9/21 Crossover", 12.96), Map.entry("Daily Volume Trend", 8.33),
            Map.entry("Bollinger Bands", 8.33), Map.entry("VWAP StdDev Bands", 7.41),
            Map.entry("MACD", 6.48), Map.entry("RSI Slope", 6.48),
            Map.entry("Stochastic Oscillator", 5.56), Map.entry("ATR", 3.7),
            Map.entry("OBV", 3.7), Map.entry("Volume Ratio", 0.94));

    private final BotPaths paths;
    private final StateStore store;

    public WeightsStore(BotPaths paths, StateStore store) {
        this.paths = paths;
        this.store = store;
    }

    /** Saved learned weights, or the vetted defaults if none exist yet (untracked-file safe). */
    public Map<String, Double> load() {
        if (!store.exists(paths.indicatorWeightsFile())) {
            return new LinkedHashMap<>(DEFAULT_WEIGHTS);
        }
        Map<String, Double> saved =
                store.readJson(paths.indicatorWeightsFile(), new TypeReference<>() {}, LinkedHashMap::new);
        return saved.isEmpty() ? new LinkedHashMap<>(DEFAULT_WEIGHTS) : saved;
    }

    public void save(Map<String, Double> weights) {
        store.writeJson(paths.indicatorWeightsFile(), weights);
    }
}
