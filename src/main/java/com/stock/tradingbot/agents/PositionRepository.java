package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Open-positions + same-day-closed state, with a lock for safe concurrent closes — Java port
 * of the persistence helpers and {@code _POSITIONS_LOCK} in {@code trading_agent.py}.
 */
@Component
public class PositionRepository {

    private static final Logger log = LoggerFactory.getLogger(PositionRepository.class);

    private final BotPaths paths;
    private final StateStore store;

    /** Held only for the file read-modify-write during a close; never during API calls. */
    private final ReentrantLock lock = new ReentrantLock();

    public PositionRepository(BotPaths paths, StateStore store) {
        this.paths = paths;
        this.store = store;
    }

    public ReentrantLock lock() {
        return lock;
    }

    public Map<String, Map<String, Object>> loadOpenPositions() {
        return store.readJson(paths.openPositionsFile(), new TypeReference<>() {}, LinkedHashMap::new);
    }

    public void saveOpenPositions(Map<String, Map<String, Object>> positions) {
        store.writeJson(paths.openPositionsFile(), positions);
    }

    public Set<String> loadDailyClosed() {
        List<String> data = store.readJson(paths.dailyClosedFile(), new TypeReference<>() {}, ArrayList::new);
        return new LinkedHashSet<>(data);
    }

    public void recordDailyClosed(String symbol) {
        Set<String> closed = loadDailyClosed();
        closed.add(symbol);
        store.writeJson(paths.dailyClosedFile(), new ArrayList<>(closed));
    }

    public void resetDailyClosed() {
        store.writeJson(paths.dailyClosedFile(), List.of());
        log.info("Daily closed list reset for new trading day.");
    }
}
