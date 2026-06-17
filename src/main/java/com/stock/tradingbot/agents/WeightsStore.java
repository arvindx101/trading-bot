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

    private final BotPaths paths;
    private final StateStore store;

    public WeightsStore(BotPaths paths, StateStore store) {
        this.paths = paths;
        this.store = store;
    }

    public Map<String, Double> load() {
        return store.readJson(paths.indicatorWeightsFile(), new TypeReference<>() {}, LinkedHashMap::new);
    }

    public void save(Map<String, Double> weights) {
        store.writeJson(paths.indicatorWeightsFile(), weights);
    }
}
