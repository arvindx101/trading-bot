package com.stock.tradingbot.market;

import com.fasterxml.jackson.core.type.TypeReference;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Cash-account settlement ledger (cash_ledger.json) — tracks settled cash plus pending
 * T+1 sale proceeds. Determines whether a buy is funded by settled cash (day-tradeable)
 * or unsettled proceeds (swing-locked until those funds settle). The bot's own source of
 * truth, since paper accounts don't enforce T+1.
 */
@Component
public class SettlementLedger {

    private static final Logger log = LoggerFactory.getLogger(SettlementLedger.class);

    private final BotPaths paths;
    private final StateStore store;
    private final MarketCalendar calendar;

    public SettlementLedger(BotPaths paths, StateStore store, MarketCalendar calendar) {
        this.paths = paths;
        this.store = store;
        this.calendar = calendar;
    }

    private record Lot(double amount, LocalDate settleDate) {
    }

    private record State(double settled, List<Lot> pending) {
    }

    private java.nio.file.Path file() {
        return paths.dataDir().resolve("cash_ledger.json");
    }

    /** Seed the ledger with the current account cash if it doesn't exist yet. */
    public synchronized void initIfAbsent(double accountCash) {
        if (!store.exists(file())) {
            save(new State(accountCash, new ArrayList<>()));
            log.info("Settlement ledger initialized: settled=${}", accountCash);
        }
    }

    public synchronized double settled() {
        return load().settled();
    }

    public synchronized double unsettled() {
        return load().pending().stream().mapToDouble(Lot::amount).sum();
    }

    /** Move matured pending lots into settled cash (call each morning). */
    public synchronized void rollMatured(LocalDate today) {
        State s = load();
        double settled = s.settled();
        List<Lot> remaining = new ArrayList<>();
        for (Lot lot : s.pending()) {
            if (!lot.settleDate().isAfter(today)) {
                settled += lot.amount();
            } else {
                remaining.add(lot);
            }
        }
        save(new State(settled, remaining));
    }

    /**
     * Record a buy of {@code cost}. Consumes settled cash first, then unsettled proceeds
     * (earliest-settling first). Returns the date the position becomes sellable without a
     * good-faith violation — i.e. the latest settle date of any unsettled funds used, or
     * null if fully settled-funded (day-tradeable).
     */
    public synchronized LocalDate recordBuy(double cost) {
        State s = load();
        double settled = s.settled();
        double fromSettled = Math.min(settled, cost);
        settled -= fromSettled;
        double remaining = cost - fromSettled;

        List<Lot> pending = new ArrayList<>(s.pending());
        pending.sort(Comparator.comparing(Lot::settleDate));
        LocalDate sellAfter = null;
        List<Lot> updated = new ArrayList<>();
        for (Lot lot : pending) {
            if (remaining <= 0) {
                updated.add(lot);
                continue;
            }
            double take = Math.min(lot.amount(), remaining);
            remaining -= take;
            sellAfter = lot.settleDate();   // pending is sorted ascending → last taken is latest
            double left = lot.amount() - take;
            if (left > 1e-9) {
                updated.add(new Lot(left, lot.settleDate()));
            }
        }
        save(new State(settled, updated));
        return sellAfter;
    }

    /** Record a sale: proceeds settle on the next trading day (T+1). */
    public synchronized void recordSell(double proceeds, LocalDate today) {
        State s = load();
        List<Lot> pending = new ArrayList<>(s.pending());
        pending.add(new Lot(proceeds, calendar.nextTradingDay(today)));
        save(new State(s.settled(), pending));
    }

    // ── persistence ──

    @SuppressWarnings("unchecked")
    private State load() {
        if (!store.exists(file())) {
            return new State(0.0, new ArrayList<>());
        }
        Map<String, Object> m = store.readJson(file(), new TypeReference<>() {}, LinkedHashMap::new);
        double settled = m.get("settled") instanceof Number n ? n.doubleValue() : 0.0;
        List<Lot> pending = new ArrayList<>();
        Object p = m.get("pending");
        if (p instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> lot) {
                    double amt = lot.get("amount") instanceof Number n ? n.doubleValue() : 0.0;
                    LocalDate date = LocalDate.parse(String.valueOf(lot.get("settle_date")));
                    pending.add(new Lot(amt, date));
                }
            }
        }
        return new State(settled, pending);
    }

    private void save(State s) {
        List<Map<String, Object>> pending = new ArrayList<>();
        for (Lot lot : s.pending()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("amount", lot.amount());
            m.put("settle_date", lot.settleDate().toString());
            pending.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settled", s.settled());
        out.put("pending", pending);
        store.writeJson(file(), out);
    }
}
