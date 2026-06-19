package com.stock.tradingbot.agents;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.IndicatorEngine;
import com.stock.tradingbot.core.IndicatorValues;
import com.stock.tradingbot.core.model.Account;
import com.stock.tradingbot.core.model.Bar;
import com.stock.tradingbot.core.model.BracketOrderResult;
import com.stock.tradingbot.core.model.OrderInfo;
import com.stock.tradingbot.core.model.OrderLeg;
import com.stock.tradingbot.llm.ClaudeApiException;
import com.stock.tradingbot.llm.ClaudeClient;
import com.stock.tradingbot.llm.ClaudeClient.SystemBlock;
import com.stock.tradingbot.llm.JsonExtract;
import com.stock.tradingbot.market.MarketCalendar;
import com.stock.tradingbot.market.SettlementLedger;
import com.stock.tradingbot.market.TradingParamsStore;
import com.stock.tradingbot.market.VixRegime;
import com.stock.tradingbot.market.VixRegimeData;
import java.time.LocalDate;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Core per-cycle trading logic — Java port of {@code trading_agent.py}: batched Claude
 * decisions (with the truncation-safe JSON handling), bracket entries, the two-layer position
 * monitor, and end-of-day force-close.
 */
@Component
public class TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(TradingAgent.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final java.util.Locale US = java.util.Locale.US;

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;
    private final AlpacaClient alpaca;
    private final ClaudeClient claude;
    private final IndicatorEngine engine;
    private final VixRegime vixRegime;
    private final TradingParamsStore tradingParams;
    private final WeightsStore weightsStore;
    private final PositionRepository positions;
    private final TradeJournal journal;
    private final SettlementLedger ledger;
    private final MarketCalendar calendar;
    private final ObjectMapper mapper;

    // Circuit breaker: set on a hard Claude API error so we stop hammering a dead API.
    private volatile boolean claudeDisabled = false;
    private volatile String claudeDisabledReason = "";

    public TradingAgent(AppProperties props, BotPaths paths, StateStore store, AlpacaClient alpaca,
                        ClaudeClient claude, IndicatorEngine engine, VixRegime vixRegime,
                        TradingParamsStore tradingParams, WeightsStore weightsStore,
                        PositionRepository positions, TradeJournal journal, SettlementLedger ledger,
                        MarketCalendar calendar, ObjectMapper mapper) {
        this.props = props;
        this.paths = paths;
        this.store = store;
        this.alpaca = alpaca;
        this.claude = claude;
        this.engine = engine;
        this.vixRegime = vixRegime;
        this.tradingParams = tradingParams;
        this.weightsStore = weightsStore;
        this.positions = positions;
        this.journal = journal;
        this.ledger = ledger;
        this.calendar = calendar;
        this.mapper = mapper;
    }

    private boolean cashMode() {
        return "cash".equalsIgnoreCase(props.accountMode());
    }

    /**
     * PDT guard. Alpaca has no cash accounts — every account is margin, so FINRA Pattern Day
     * Trader rules apply: a margin account under $25k equity may make at most 3 day trades per
     * rolling 5 business days. To trade actively under that ceiling we don't day-trade at all —
     * new entries are opened as <b>overnight swings</b> (held into the next session), and a
     * position closed on a later day is not a "day trade", so PDT never triggers. At/above the
     * equity threshold the bot day-trades normally. {@code equity == portfolio_value} on Alpaca.
     */
    boolean pdtSwingMode(Account account) {
        return props.pdtSwingEnabled()
                && !account.isCashAccount()
                && account.portfolioValue() < props.pdtEquityThreshold();
    }

    /**
     * A swing position that has matured (now sellable) but doesn't yet carry a server-side
     * protective exit. On its first sellable session the monitor attaches a protective OCO so the
     * position is covered between ticks. {@code true} only for SWING_LOCKED positions past their
     * sell_after_date with no protective order yet.
     */
    boolean protectiveOcoNeeded(Map<String, Object> pos, LocalDate today) {
        return "SWING_LOCKED".equals(pos.get("funding_type"))
                && pos.get("protective_order_id") == null
                && canSell(pos, today);
    }

    /**
     * Sell-eligibility for a SWING_LOCKED position. A position is swing-locked either by the
     * cash-mode GFV firewall (bought with unsettled funds) or by the PDT guard (opened as an
     * overnight swing on a sub-$25k account). Either way it carries a {@code sell_after_date}
     * and must not be sold before it — selling earlier would be a good-faith violation (cash)
     * or a same-day round trip / day trade (PDT). Returns true when it may be sold today.
     */
    boolean canSell(Map<String, Object> pos, LocalDate today) {
        if (!"SWING_LOCKED".equals(pos.get("funding_type"))) {
            return true;
        }
        Object after = pos.get("sell_after_date");
        if (after == null) {
            return true;
        }
        return !today.isBefore(LocalDate.parse(after.toString()));
    }

    private void recordSettlementSale(double proceeds) {
        if (cashMode()) {
            ledger.recordSell(proceeds, LocalDate.now(ET));
        }
    }

    /** A stock queued for a Claude decision. */
    public record BatchItem(String symbol, IndicatorValues iv, Map<String, Object> existingPos) {
    }

    // ── Position sizing ──────────────────────────────────────────────────────

    double positionSize(double portfolioValue, double price, double atr) {
        double riskAmount = portfolioValue * props.riskPerTradePct();
        double sharesByRisk = riskAmount / (atr > 0 ? atr : price * 0.02);
        double sharesByPct = (portfolioValue * props.maxPositionPct()) / price;
        return Math.max(1.0, Math.rint(Math.min(sharesByRisk, sharesByPct)));
    }

    // ── Claude batch decision ────────────────────────────────────────────────

    private Map<String, Object> defaultHold() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("action", "HOLD");
        d.put("confidence", 0);
        d.put("reasoning", "Claude unavailable — defaulting to HOLD.");
        d.put("stop_loss_pct", props.stopLossPct());
        d.put("take_profit_pct", props.takeProfitPct());
        d.put("indicator_signals", Map.of());
        return d;
    }

    Map<String, Map<String, Object>> askClaudeBatch(List<BatchItem> batch, Map<String, Object> research,
                                                    String strategyMemory, Map<String, Double> weights) {
        List<String> symbols = batch.stream().map(BatchItem::symbol).toList();
        Map<String, Map<String, Object>> holds = new LinkedHashMap<>();
        for (String s : symbols) {
            holds.put(s, defaultHold());
        }

        if (claudeDisabled) {
            log.warn("Claude disabled ({}) — HOLD for {}", claudeDisabledReason, symbols);
            return holds;
        }

        StringBuilder blocks = new StringBuilder();
        for (BatchItem item : batch) {
            if (blocks.length() > 0) {
                blocks.append("\n\n");
            }
            blocks.append(buildStockBlock(item.symbol(), item.iv(), research, item.existingPos()));
        }

        String userMsg = "Decisions for " + batch.size() + " stock(s):\n\n" + blocks + "\n\n"
                + "BUY=no position+clear signal. CLOSE=thesis broken. HOLD=otherwise.\n"
                + "Output JSON only, keyed by symbol:\n"
                + "{\"<SYM>\":{\"action\":\"<BUY|HOLD|CLOSE>\",\"confidence\":<0-100>,"
                + "\"reasoning\":\"<=10 words>\",\"stop_loss_pct\":<n>,\"take_profit_pct\":<n>,"
                + "\"indicator_signals\":{\"VWAP\":\"<C|I|N>\",\"RSI\":\"<C|I|N>\",\"MACD\":\"<C|I|N>\","
                + "\"BB\":\"<C|I|N>\",\"EMA\":\"<C|I|N>\",\"Volume\":\"<C|I|N>\"}}}"
                + "\nC=correct I=incorrect N=neutral";

        List<SystemBlock> system = new ArrayList<>();
        String weightsJson;
        try {
            weightsJson = mapper.writeValueAsString(weights);
        } catch (Exception e) {
            weightsJson = "{}";
        }
        system.add(SystemBlock.cached(
                "Intraday trader. Output JSON only — no prose outside the JSON.\n"
                + "Return compact single-line JSON (no newlines or extra whitespace).\n"
                + "Override technicals when sentiment strongly contradicts. Capital preservation first.\n"
                + "Indicator weights: " + weightsJson));
        if (strategyMemory != null && !strategyMemory.isEmpty()) {
            system.add(SystemBlock.cached("Today's strategy memory:\n" + strategyMemory));
        }

        ClaudeClient.ClaudeResponse resp;
        try {
            resp = claude.create(100 + 220 * batch.size(), system, userMsg);
        } catch (ClaudeApiException ex) {
            if (ex.statusCode() == 400 || ex.statusCode() == 402 || ex.statusCode() == 429) {
                claudeDisabled = true;
                claudeDisabledReason = "HTTP " + ex.statusCode();
                log.error("CLAUDE API ERROR — circuit breaker tripped: {} — all Claude calls "
                        + "suspended until restart.", claudeDisabledReason);
            } else {
                log.error("Claude API error HTTP {}", ex.statusCode());
            }
            return holds;
        } catch (RuntimeException ex) {
            log.error("Claude API unexpected error: {}", ex.toString());
            return holds;
        }

        String obj = JsonExtract.object(resp.text());
        if (obj != null) {
            try {
                return mapper.readValue(obj, new TypeReference<>() {});
            } catch (Exception e) {
                log.warn("Claude JSON decode failed for batch {}: {}", symbols, e.getMessage());
            }
        }
        String raw = resp.text();
        log.warn("Claude JSON parse error for batch {} (stop_reason={}) — defaulting to HOLD. Raw: {}",
                symbols, resp.stopReason(), raw.substring(0, Math.min(600, raw.length())));
        return holds;
    }

    private String buildStockBlock(String symbol, IndicatorValues iv, Map<String, Object> research,
                                   Map<String, Object> existingPos) {
        Map<String, Object> rs = asMap(research.get(symbol));
        int sentimentScore = (int) num(rs.getOrDefault("sentiment_score", 0));
        String sentimentLabel = str(rs.getOrDefault("sentiment_label", "NEUTRAL"));
        String riskFlag = orNone(rs.get("risk_flag"));
        String catalyst = orNone(rs.get("key_catalyst"));
        String summary = rs.get("summary") == null || str(rs.get("summary")).isEmpty()
                ? "No summary." : str(rs.get("summary"));

        double price = iv.currentPrice();
        String posBlock = "";
        if (existingPos != null) {
            double entry = num(existingPos.get("entry_price"));
            double pnl = (price - entry) / entry * 100;
            posBlock = String.format(US, " | OPEN POS: entry=$%.2f qty=%.0f P&L=%+.2f%% SL=%.1f%% TP=%.1f%%",
                    entry, num(existingPos.get("qty")), pnl,
                    num(existingPos.getOrDefault("stop_loss_pct", props.stopLossPct())),
                    num(existingPos.getOrDefault("take_profit_pct", props.takeProfitPct())));
        }

        String dvol = String.format(US, "%.2fx", iv.dailyVolumeRatio());
        if (iv.dailyVolumeRatio() < 0.5) {
            dvol += " LOW";
        } else if (iv.dailyVolumeRatio() > 3.0) {
            dvol += " HIGH";
        }

        return String.format(US, "==%s== composite=%+.1f signal=%s%s%n", symbol, iv.compositeScore(),
                iv.signal(), posBlock)
                + String.format(US, "  P=$%.2f VWAP=$%.2f(%s) RSI=%.1f(Δ%+.1f) MACD=%.4f BB=[%.2f,%.2f] "
                        + "EMA9=%.2f EMA21=%.2f ATR=%.4f Stoch=%.1f/%.1f Vol=%s%n",
                price, iv.vwap(), price >= iv.vwap() ? "↑" : "↓", iv.rsi(), iv.rsiSlope(),
                iv.macdHist(), iv.bbLower(), iv.bbUpper(), iv.ema9(), iv.ema21(), iv.atr(),
                iv.stochK(), iv.stochD(), dvol)
                + String.format(US, "  NEWS: %s(%+d) catalyst=%s risk=%s%n", sentimentLabel,
                sentimentScore, catalyst, riskFlag)
                + "  " + summary;
    }

    // ── Close helper ─────────────────────────────────────────────────────────

    void closePosition(String symbol, Map<String, Map<String, Object>> openPositions,
                       double currentPrice, IndicatorValues iv, String reason) {
        ReentrantLock lock = positions.lock();

        // 1) Snapshot under lock — do NOT mutate state until the broker confirms the sell.
        lock.lock();
        try {
            Map<String, Map<String, Object>> disk = positions.loadOpenPositions();
            if (!disk.containsKey(symbol)) {
                openPositions.remove(symbol);
                log.debug("closePosition: {} already closed by concurrent thread — skip.", symbol);
                return;
            }
            if (!canSell(disk.get(symbol), LocalDate.now(ET))) {
                log.info("DEFER close {} — unsettled funds, sellable on {} (GFV guard).",
                        symbol, disk.get(symbol).get("sell_after_date"));
                return;     // hold the position; selling now would be a good-faith violation
            }
        } finally {
            lock.unlock();
        }

        // 2) Sell first. Only record a close if the broker actually executed it — otherwise the
        //    local journal/state would diverge from the broker (e.g. shares still held_for_orders
        //    by a live bracket → HTTP 403). On rejection, keep the position and let the bracket
        //    (or the next monitor tick) handle it.
        if (!alpaca.closePosition(symbol)) {
            log.warn("closePosition {}: broker rejected the sell — keeping position (bracket/retry handles it).",
                    symbol);
            return;
        }

        // 3) Confirmed sold — now remove from state and journal the close.
        Map<String, Object> pos;
        lock.lock();
        try {
            Map<String, Map<String, Object>> disk = positions.loadOpenPositions();
            pos = disk.remove(symbol);
            openPositions.remove(symbol);
            if (pos == null) {
                return;     // concurrently removed after our sell
            }
            positions.saveOpenPositions(disk);
        } finally {
            lock.unlock();
        }
        recordSettlementSale(currentPrice * num(pos.get("qty")));
        Map<String, Object> record = journal.buildCloseRecord(
                symbol, pos, currentPrice, reason, OffsetDateTime.now(ET).toString(), iv);
        journal.append(record);
        positions.recordDailyClosed(symbol);
        log.info("CLOSE {}: P&L={}% (${}) | {} | no re-entry today",
                symbol, record.get("pnl_pct"), record.get("pnl_dollar"), reason);
    }

    // ── Position monitor (every 60s) ───────────────────────────────────────────

    public void runPositionMonitor() {
        Map<String, Map<String, Object>> openPositions = positions.loadOpenPositions();
        if (openPositions.isEmpty()) {
            return;
        }
        Map<String, ?> alpacaPositions = alpaca.getPositions();
        OffsetDateTime nowDt = OffsetDateTime.now(ET);
        String now = nowDt.toString();

        for (Map.Entry<String, Map<String, Object>> e : new ArrayList<>(openPositions.entrySet())) {
            String symbol = e.getKey();
            Map<String, Object> pos = e.getValue();

            if (!alpacaPositions.containsKey(symbol)) {
                // Layer 1: bracket fill reconciliation. A symbol missing from /v2/positions does
                // NOT prove a bracket leg filled — a market entry placed seconds ago hasn't shown
                // up there yet. Confirm against the order before fabricating an exit.
                BracketReconcile rec = reconcileBracket(symbol, pos, nowDt);
                if (!rec.close()) {
                    continue;   // entry not yet filled, too fresh, or unconfirmed — leave it in place
                }

                ReentrantLock lock = positions.lock();
                lock.lock();
                try {
                    Map<String, Map<String, Object>> disk = positions.loadOpenPositions();
                    if (!disk.containsKey(symbol)) {
                        openPositions.remove(symbol);
                        continue;
                    }
                    pos = disk.remove(symbol);
                    openPositions.remove(symbol);
                    positions.saveOpenPositions(disk);
                } finally {
                    lock.unlock();
                }

                recordSettlementSale(rec.exitPrice() * num(pos.get("qty")));
                Map<String, Object> record = journal.buildCloseRecord(symbol, pos, rec.exitPrice(), rec.reason(), now, null);
                journal.append(record);
                positions.recordDailyClosed(symbol);
                log.info("BRACKET FILL detected: {} closed via {} | P&L={}% (${}) | no re-entry today",
                        symbol, rec.reason(), record.get("pnl_pct"), record.get("pnl_dollar"));
                continue;
            }

            // A swing-locked position can't be sold the day it's opened (a same-day exit would be a
            // day trade / GFV) — leave it; the EOD force-close holds it and it matures next session.
            LocalDate today = nowDt.toLocalDate();
            boolean swing = "SWING_LOCKED".equals(pos.get("funding_type"));
            if (swing && !canSell(pos, today)) {
                continue;
            }
            // Once a server-side protective exit is attached, let it manage stop/TP. Running the
            // in-process net too would orphan the OCO legs (and risk a double sell).
            if (pos.get("protective_order_id") != null) {
                continue;
            }

            // Layer 2: price-level safety net.
            double currentPrice;
            try {
                currentPrice = alpaca.getLatestPrice(symbol);
            } catch (RuntimeException ex) {
                log.warn("Position monitor: could not get price for {}: {}", symbol, ex.getMessage());
                continue;
            }
            double entryPrice = num(pos.get("entry_price"));
            double pnlPct = (currentPrice - entryPrice) / entryPrice * 100;
            double slPct = num(pos.getOrDefault("stop_loss_pct", props.stopLossPct()));
            double tpPct = num(pos.getOrDefault("take_profit_pct", props.takeProfitPct()));

            // Next-session safety: a matured swing was opened without a same-day stop. Now that
            // selling it is no longer a day trade, attach a server-side protective OCO (stop +
            // take-profit) so it's covered between monitor ticks. If price already breached a level,
            // exit now instead of arming an order that would fire immediately.
            if (protectiveOcoNeeded(pos, today)) {
                double slPrice = num(pos.get("stop_loss_price"));
                double tpPrice = num(pos.get("take_profit_price"));
                if (slPrice > 0 && currentPrice <= slPrice) {
                    log.warn("SWING STOP-LOSS: {} @ ${} ≤ SL ${} — closing.", symbol, round(currentPrice, 2), slPrice);
                    closePosition(symbol, openPositions, currentPrice, null, "swing_stop_loss");
                    continue;
                }
                if (tpPrice > 0 && currentPrice >= tpPrice) {
                    log.info("SWING TAKE-PROFIT: {} @ ${} ≥ TP ${} — closing.", symbol, round(currentPrice, 2), tpPrice);
                    closePosition(symbol, openPositions, currentPrice, null, "swing_take_profit");
                    continue;
                }
                try {
                    String ocoId = alpaca.placeProtectiveOco(symbol, num(pos.get("qty")), slPrice, tpPrice);
                    pos.put("protective_order_id", ocoId);
                    pos.put("order_id", ocoId);   // bracket-fill reconciliation reads this when the OCO fires
                    log.info("PDT swing {} matured — attached protective OCO (SL=${} TP=${} id={}).",
                            symbol, slPrice, tpPrice, ocoId);
                    continue;   // now server-protected
                } catch (RuntimeException ex) {
                    log.warn("Protective OCO failed for {} — using in-process net this session: {}",
                            symbol, ex.getMessage());
                    // fall through to the in-process net below as a backstop
                }
            }

            boolean stop = pnlPct <= -slPct;
            boolean takeProfit = pnlPct >= tpPct;
            if (stop || takeProfit) {
                // Bad-tick guard: IEX quotes can return a stale/erroneous print (e.g. a large-cap
                // "down 7%" in 30s). Confirm the breach with a second quote before acting, and use
                // that fresher quote as the exit price.
                double confirm;
                try {
                    confirm = alpaca.getLatestPrice(symbol);
                } catch (RuntimeException ex) {
                    log.warn("Position monitor: confirm price for {} failed: {}", symbol, ex.getMessage());
                    continue;
                }
                double confirmPnl = (confirm - entryPrice) / entryPrice * 100;
                if (stop && confirmPnl <= -slPct) {
                    log.warn("MONITOR STOP-LOSS: {} P&L={}% (confirmed {}%) breached SL -{}% — closing",
                            symbol, round(pnlPct, 2), round(confirmPnl, 2), slPct);
                    closePosition(symbol, openPositions, confirm, null, "monitor_stop_loss");
                } else if (takeProfit && confirmPnl >= tpPct) {
                    log.info("MONITOR TAKE-PROFIT: {} P&L={}% (confirmed {}%) hit TP {}% — closing",
                            symbol, round(pnlPct, 2), round(confirmPnl, 2), tpPct);
                    closePosition(symbol, openPositions, confirm, null, "monitor_take_profit");
                } else {
                    log.warn("Ignoring unconfirmed {} breach for {}: {}% then {}% (likely bad tick).",
                            stop ? "stop" : "take-profit", symbol, round(pnlPct, 2), round(confirmPnl, 2));
                }
            }
        }
        positions.saveOpenPositions(openPositions);
    }

    /** Decision from bracket reconciliation: whether to close, and if so the leg/price to record. */
    record BracketReconcile(boolean close, String reason, double exitPrice) {
        static final BracketReconcile KEEP = new BracketReconcile(false, null, 0);
    }

    /**
     * Decides whether a position that is absent from Alpaca's positions list was genuinely
     * closed by a bracket leg, versus a freshly-placed market entry that simply hasn't filled
     * into {@code /v2/positions} yet (the false-positive that fabricated phantom same-minute
     * exits). Returns {@link BracketReconcile#KEEP} when the position should be left alone.
     *
     * <ul>
     *   <li><b>Fix B (freshness guard):</b> entries younger than the grace window are skipped —
     *       a market order placed seconds ago can lag the positions endpoint.</li>
     *   <li><b>Fix A (order truth):</b> we fetch the order and only close when the entry leg is
     *       {@code filled} <em>and</em> a child leg (SL/TP) is {@code filled}, recording that
     *       leg's real fill price. If the entry isn't filled, it's the race → keep.</li>
     * </ul>
     * Only when the order can't disambiguate (no order id, or filled with no filled leg —
     * e.g. a manual/EOD liquidation) do we fall back to the old price-based estimate.
     */
    BracketReconcile reconcileBracket(String symbol, Map<String, Object> pos, OffsetDateTime now) {
        // Fix B: freshness guard.
        Object entryTime = pos.get("entry_time");
        if (entryTime != null) {
            try {
                OffsetDateTime entered = OffsetDateTime.parse(entryTime.toString());
                if (Duration.between(entered, now).getSeconds() < props.bracketReconcileGraceSeconds()) {
                    log.debug("reconcileBracket {}: entry {}s ago < grace {}s — not yet filled, keeping.",
                            symbol, Duration.between(entered, now).getSeconds(), props.bracketReconcileGraceSeconds());
                    return BracketReconcile.KEEP;
                }
            } catch (RuntimeException ex) {
                log.warn("reconcileBracket {}: unparseable entry_time '{}' — skipping freshness guard.",
                        symbol, entryTime);
            }
        }

        // Fix A: confirm against the actual order before concluding a fill.
        Object orderId = pos.get("order_id");
        if (orderId != null && !orderId.toString().isBlank()) {
            OrderInfo order;
            try {
                order = alpaca.getOrder(orderId.toString());
            } catch (RuntimeException ex) {
                log.warn("reconcileBracket {}: could not fetch order {} — keeping position: {}",
                        symbol, orderId, ex.getMessage());
                return BracketReconcile.KEEP;   // can't confirm → don't fabricate an exit
            }
            if (order != null) {
                if (!"filled".equalsIgnoreCase(order.status())) {
                    log.debug("reconcileBracket {}: entry order status={} (not filled) — keeping.",
                            symbol, order.status());
                    return BracketReconcile.KEEP;   // the race: entry hasn't filled into positions yet
                }
                if (order.legs() != null) {
                    for (OrderLeg leg : order.legs()) {
                        if ("filled".equalsIgnoreCase(leg.status()) && leg.filledAvgPrice() != null) {
                            boolean isStop = leg.type() != null && leg.type().toLowerCase(US).contains("stop");
                            String reason = isStop ? "bracket_stop_loss_filled" : "bracket_take_profit_filled";
                            return new BracketReconcile(true, reason, leg.filledAvgPrice());
                        }
                    }
                }
                // Entry filled but no child leg shows filled — the position left for another reason
                // (manual close, EOD liquidation). Fall through to the price-based estimate.
            }
        }

        // Fallback: infer the leg from a live quote (best-effort, kept for the ambiguous cases above).
        double entryPrice = num(pos.get("entry_price"));
        double slPrice = entryPrice * (1 - num(pos.getOrDefault("stop_loss_pct", props.stopLossPct())) / 100);
        double tpPrice = entryPrice * (1 + num(pos.getOrDefault("take_profit_pct", props.takeProfitPct())) / 100);
        double currentPrice;
        try {
            currentPrice = alpaca.getLatestPrice(symbol);
        } catch (RuntimeException ex) {
            currentPrice = entryPrice;
        }
        if (currentPrice <= slPrice * 1.005) {
            return new BracketReconcile(true, "bracket_stop_loss_filled", slPrice);
        } else if (currentPrice >= tpPrice * 0.995) {
            return new BracketReconcile(true, "bracket_take_profit_filled", tpPrice);
        }
        return new BracketReconcile(true, "bracket_filled_unknown_leg", currentPrice);
    }

    // ── Main trading cycle ─────────────────────────────────────────────────────

    public void runTradingCycle() {
        ZonedDateTime now = ZonedDateTime.now(ET);
        log.info("Trading cycle @ {} ET", now.toLocalTime().withNano(0));

        var account = alpaca.getAccount();
        double portfolioValue = account.portfolioValue();
        double buyingPower = account.buyingPower();

        // Verify account size before trading: under $25k a margin account can't day-trade
        // (PDT), so new entries are opened as overnight swings instead of same-day round trips.
        boolean pdtSwing = pdtSwingMode(account);
        if (pdtSwing) {
            log.info("PDT swing mode: equity ${} < ${} — new entries held overnight (no day trades).",
                    round(portfolioValue, 2), props.pdtEquityThreshold());
        }

        if (cashMode()) {
            ledger.initIfAbsent(account.cash());
            ledger.rollMatured(LocalDate.now(ET));
        }

        double lastEquity = account.lastEquity();
        double dailyPnlPct = lastEquity != 0 ? (portfolioValue - lastEquity) / lastEquity * 100 : 0;
        if (dailyPnlPct <= -(props.maxDailyLossPct() * 100)) {
            log.warn("Daily loss limit hit ({}%). Halting new entries.", round(dailyPnlPct, 2));
            return;
        }

        VixRegimeData regimeInfo = vixRegime.load();
        String regime = regimeInfo.regime();
        Map<String, Object> params = tradingParams.load();

        boolean canOpen = true;
        if ("CRISIS".equals(regime)) {
            log.warn("CRISIS regime: VIX={} SPY={}% — skipping all new entries.",
                    regimeInfo.vixCurrent(), regimeInfo.spyChangePct());
            canOpen = false;
        }

        int startHour = intg(params.get("entry_start_hour"));
        int endHour = intg(params.get("entry_end_hour"));
        ZonedDateTime entryStart = now.withHour(startHour).withMinute(0).withSecond(0).withNano(0);
        ZonedDateTime entryEnd = now.withHour(endHour).withMinute(0).withSecond(0).withNano(0);
        boolean inWindow = !now.isBefore(entryStart) && now.isBefore(entryEnd);
        if (!inWindow) {
            log.debug("Outside entry window ({}–{} ET) — no new entries.", startHour, endHour);
            canOpen = false;
        }

        boolean highVol = "HIGH_VOL".equals(regime) || "CRISIS".equals(regime);
        double rsiMax = highVol ? num(params.get("rsi_buy_max_high_vol")) : num(params.get("rsi_buy_max"));
        double posMult = highVol ? num(params.get("high_vol_position_mult")) : 1.0;
        double vwapSlopeMin = num(params.get("vwap_slope_min"));

        List<String> watchList = store.readLines(paths.watchListFile()).stream()
                .map(s -> s.toUpperCase().trim()).toList();
        if (watchList.isEmpty()) {
            log.warn("Empty watch list — skipping cycle.");
            return;
        }

        Map<String, Object> research = store.readJson(paths.researchReportFile(), new TypeReference<>() {}, Map::of);
        Map<String, Map<String, Object>> openPositions = positions.loadOpenPositions();
        Set<String> dailyClosed = positions.loadDailyClosed();
        Map<String, Double> weights = weightsStore.load();
        String strategyMemory = store.readText(paths.strategyMemoryFile(), "");
        if (strategyMemory.length() > props.strategyMemoryMaxChars()) {
            strategyMemory = strategyMemory.substring(strategyMemory.length() - props.strategyMemoryMaxChars());
        }

        // Phase 1: indicators for all watch-list stocks.
        List<BatchItem> stockData = new ArrayList<>();
        for (String symbol : watchList) {
            try {
                List<Bar> bars = alpaca.getIntradayBars(symbol, props.barsLookback());
                List<Bar> daily = alpaca.getDailyBars(symbol, 8);
                IndicatorValues iv = engine.compute(symbol, bars, daily, null, weights);
                if (iv == null) {
                    continue;
                }
                stockData.add(new BatchItem(symbol, iv, openPositions.get(symbol)));
            } catch (RuntimeException ex) {
                log.error("Error fetching data for {}: {}", symbol, ex.toString());
            }
        }
        if (stockData.isEmpty()) {
            log.warn("No valid indicator data — skipping cycle.");
            return;
        }

        // Phase 2: filter to stocks needing a Claude decision (new entry candidates only).
        List<BatchItem> needsClaude = new ArrayList<>();
        for (BatchItem item : stockData) {
            if (item.existingPos() != null) {
                log.info("BRACKET-MANAGED {}: composite={} — Alpaca bracket active, skipping Claude",
                        item.symbol(), item.iv().compositeScore());
            } else if (item.iv().compositeScore() > props.compositeScoreThreshold()) {
                needsClaude.add(item);
            } else {
                log.info("SKIP-CLAUDE {}: composite={} — below entry threshold",
                        item.symbol(), item.iv().compositeScore());
            }
        }

        // Phase 3: batched Claude decisions.
        Map<String, Map<String, Object>> decisions = new LinkedHashMap<>();
        int batchSize = props.claudeBatchSize();
        for (int i = 0; i < needsClaude.size(); i += batchSize) {
            List<BatchItem> batch = needsClaude.subList(i, Math.min(i + batchSize, needsClaude.size()));
            decisions.putAll(askClaudeBatch(batch, research, strategyMemory, weights));
        }

        // Phase 4: act on decisions.
        for (BatchItem item : stockData) {
            String symbol = item.symbol();
            IndicatorValues iv = item.iv();
            Map<String, Object> existingPos = item.existingPos();
            try {
                Map<String, Object> decision = decisions.get(symbol);
                if (decision == null) {
                    continue;
                }
                String action = str(decision.getOrDefault("action", "HOLD")).toUpperCase();

                if ("BUY".equals(action) && existingPos == null
                        && buyingPower >= props.minBuyingPower() && canOpen) {
                    if (dailyClosed.contains(symbol)) {
                        log.info("SKIP {} — already closed today.", symbol);
                        continue;
                    }
                    if (iv.rsi() > rsiMax) {
                        log.info("SKIP {} — RSI {} > {} (regime={}).", symbol, iv.rsi(), rsiMax, regime);
                        continue;
                    }
                    if (iv.vwapSlope() < vwapSlopeMin) {
                        log.info("SKIP {} — VWAP slope {} < {} (downtrend).", symbol, iv.vwapSlope(), vwapSlopeMin);
                        continue;
                    }
                    double qty = Math.max(1.0, Math.rint(positionSize(portfolioValue, iv.currentPrice(), iv.atr()) * posMult));
                    double slPct = decision.get("stop_loss_pct") != null
                            ? num(decision.get("stop_loss_pct")) : props.stopLossPct();
                    double tpPct = decision.get("take_profit_pct") != null
                            ? num(decision.get("take_profit_pct")) : props.takeProfitPct();
                    double cost = iv.currentPrice() * qty;

                    // Cash-mode funding classification + conviction gate (small-account swing).
                    String fundingType = "DAY_TRADEABLE";
                    String sellAfter = null;
                    if (cashMode()) {
                        double settled = ledger.settled();
                        if (cost > settled + ledger.unsettled()) {
                            log.info("SKIP {} — insufficient cash (need ${}, have ${} settled+unsettled).",
                                    symbol, round(cost, 2), round(settled + ledger.unsettled(), 2));
                            continue;
                        }
                        if (cost > settled) {   // would tap unsettled proceeds → swing
                            double conf = num(decision.getOrDefault("confidence", 0));
                            if (iv.compositeScore() < props.swingMinComposite() || conf < props.swingMinConfidence()) {
                                log.info("SKIP {} — swing entry needs composite>={}/confidence>={} (got {}/{}).",
                                        symbol, props.swingMinComposite(), props.swingMinConfidence(),
                                        iv.compositeScore(), conf);
                                continue;
                            }
                        }
                        LocalDate after = ledger.recordBuy(cost);
                        if (after != null) {
                            fundingType = "SWING_LOCKED";
                            sellAfter = after.toString();
                        }
                    }

                    // PDT guard: under $25k, open as an overnight swing so it isn't a day trade.
                    if (pdtSwing && !"SWING_LOCKED".equals(fundingType)) {
                        fundingType = "SWING_LOCKED";
                        sellAfter = calendar.nextTradingDay(LocalDate.now(ET)).toString();
                    }

                    // SWING_LOCKED can't carry a same-day protective sell order (a same-day fill
                    // would be a GFV in cash mode / a day trade under PDT) → plain market buy,
                    // managed in-process from the next session; otherwise a server-side bracket.
                    double slPrice;
                    double tpPrice;
                    String orderId;
                    if ("SWING_LOCKED".equals(fundingType)) {
                        orderId = alpaca.placeMarketOrder(symbol, qty, "BUY");
                        slPrice = round(iv.currentPrice() * (1 - slPct / 100), 2);
                        tpPrice = round(iv.currentPrice() * (1 + tpPct / 100), 2);
                    } else {
                        BracketOrderResult order = alpaca.placeBracketOrder(symbol, qty, iv.currentPrice(), slPct, tpPct);
                        orderId = order.id();
                        slPrice = order.stopLossPrice();
                        tpPrice = order.takeProfitPrice();
                    }

                    Map<String, Object> pos = new LinkedHashMap<>();
                    pos.put("entry_price", iv.currentPrice());
                    pos.put("qty", qty);
                    pos.put("stop_loss_pct", slPct);
                    pos.put("take_profit_pct", tpPct);
                    pos.put("stop_loss_price", slPrice);
                    pos.put("take_profit_price", tpPrice);
                    pos.put("entry_time", now.toOffsetDateTime().toString());
                    pos.put("entry_composite_score", iv.compositeScore());
                    pos.put("entry_indicators", mapper.convertValue(iv, Map.class));
                    pos.put("entry_sentiment_score", sentiment(research, symbol));
                    pos.put("claude_reasoning", decision.getOrDefault("reasoning", ""));
                    pos.put("indicator_signals", decision.getOrDefault("indicator_signals", Map.of()));
                    pos.put("order_id", orderId);
                    pos.put("funding_type", fundingType);
                    pos.put("sell_after_date", sellAfter);
                    openPositions.put(symbol, pos);
                    buyingPower -= cost;

                    Map<String, Object> trade = new LinkedHashMap<>();
                    trade.put("type", "BUY");
                    trade.put("symbol", symbol);
                    trade.put("timestamp", now.toOffsetDateTime().toString());
                    trade.put("price", round(iv.currentPrice(), 4));
                    trade.put("qty", qty);
                    trade.put("composite_score", iv.compositeScore());
                    trade.put("indicators", mapper.convertValue(iv, Map.class));
                    trade.put("sentiment_score", sentiment(research, symbol));
                    trade.put("claude_reasoning", decision.getOrDefault("reasoning", ""));
                    trade.put("claude_confidence", decision.getOrDefault("confidence", 0));
                    trade.put("indicator_signals", decision.getOrDefault("indicator_signals", Map.of()));
                    trade.put("stop_loss_pct", slPct);
                    trade.put("take_profit_pct", tpPct);
                    trade.put("stop_loss_price", slPrice);
                    trade.put("take_profit_price", tpPrice);
                    trade.put("funding_type", fundingType);
                    trade.put("vix_regime", regime);
                    trade.put("vix_level", regimeInfo.vixCurrent());
                    trade.put("vwap_slope", iv.vwapSlope());
                    trade.put("pnl_pct", null);
                    trade.put("pnl_dollar", null);
                    journal.append(trade);
                    log.info("BUY {}x {} @ ~${} | SL=${} TP=${} | {} | {}", (long) qty, symbol,
                            round(iv.currentPrice(), 2), slPrice, tpPrice, fundingType,
                            decision.getOrDefault("reasoning", ""));

                } else if ("CLOSE".equals(action) && existingPos != null) {
                    closePosition(symbol, openPositions, iv.currentPrice(), iv, "claude_decision");
                } else if ("HOLD".equals(action)) {
                    log.info("HOLD {}: composite={}, RSI={} | {}", symbol, iv.compositeScore(), iv.rsi(),
                            decision.getOrDefault("reasoning", ""));
                }
                positions.saveOpenPositions(openPositions);
            } catch (RuntimeException ex) {
                log.error("Error processing {}: {}", symbol, ex.toString());
            }
        }
    }

    // ── End-of-day force close ─────────────────────────────────────────────────

    public void forceCloseAll() {
        log.info("Force-closing all positions @ 3:55 PM ET");
        // Cancelling orders is best-effort: a failure here must NOT abort the flatten (a prior
        // outage left positions naked overnight when this threw). Proceed regardless.
        try {
            alpaca.cancelAllOrders();
        } catch (RuntimeException ex) {
            log.warn("Force-close: cancelAllOrders failed ({}) — flattening positions anyway.", ex.getMessage());
        }
        Map<String, Map<String, Object>> openPositions = positions.loadOpenPositions();
        Map<String, Map<String, Object>> kept = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : new ArrayList<>(openPositions.entrySet())) {
            String symbol = e.getKey();
            Map<String, Object> pos = e.getValue();
            try {
                // Cash/PDT swing: hold swing-locked positions (can't sell pre-settlement / would be a day trade).
                if (!canSell(pos, LocalDate.now(ET))) {
                    kept.put(symbol, pos);
                    log.info("EOD hold {} — swing position, sellable on {}.", symbol, pos.get("sell_after_date"));
                    continue;
                }
                double price;
                try {
                    price = alpaca.getLatestPrice(symbol);
                } catch (RuntimeException ex) {
                    price = num(pos.get("entry_price"));
                    log.warn("Could not get price for {} — using entry price.", symbol);
                }
                if (!alpaca.closePosition(symbol)) {
                    kept.put(symbol, pos);   // keep so we don't lose track; reconcile/next session retries
                    log.warn("EOD close {} rejected by broker — keeping in state for reconciliation.", symbol);
                    continue;
                }
                recordSettlementSale(price * num(pos.get("qty")));
                Map<String, Object> record = journal.buildCloseRecord(
                        symbol, pos, price, "end_of_day_force_close", OffsetDateTime.now(ET).toString(), null);
                journal.append(record);
                log.info("EOD close {}: P&L={}% (${})", symbol, record.get("pnl_pct"), record.get("pnl_dollar"));
            } catch (RuntimeException ex) {
                kept.put(symbol, pos);   // never drop a position from state on an error
                log.error("Force-close error for {}: {} — keeping it for reconciliation.", symbol, ex.toString());
            }
        }
        if (kept.isEmpty()) {
            // Belt-and-suspenders: flatten any broker position we don't have locally (orphans).
            try {
                alpaca.closeAllPositions();
            } catch (RuntimeException ex) {
                log.warn("Force-close: closeAllPositions sweep failed: {}", ex.getMessage());
            }
        }
        positions.saveOpenPositions(kept);
        log.info("Force-close done.{}", kept.isEmpty() ? " All flat." : " " + kept.size() + " kept (swing/held/retry).");
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : Map.of();
    }

    private Object sentiment(Map<String, Object> research, String symbol) {
        return asMap(research.get(symbol)).get("sentiment_score");
    }

    private static String orNone(Object o) {
        return o == null || str(o).isEmpty() ? "None" : str(o);
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static int intg(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static double round(double v, int dp) {
        return BigDecimal.valueOf(v).setScale(dp, RoundingMode.HALF_EVEN).doubleValue();
    }
}
