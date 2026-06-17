package com.stock.tradingbot.market;

import com.stock.tradingbot.config.AppProperties;
import com.stock.tradingbot.core.AlpacaClient;
import com.stock.tradingbot.core.IndicatorEngine;
import com.stock.tradingbot.core.model.Bar;
import com.stock.tradingbot.persistence.BotPaths;
import com.stock.tradingbot.persistence.StateStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Ranks tickers by a composite volatility score and writes the day's tradeable universe —
 * Java port of {@code volatility_screener.py}, including the small-account max-price filter.
 */
@Component
public class VolatilityScreener {

    private static final Logger log = LoggerFactory.getLogger(VolatilityScreener.class);

    private final AppProperties props;
    private final BotPaths paths;
    private final StateStore store;
    private final AlpacaClient alpaca;

    public VolatilityScreener(AppProperties props, BotPaths paths, StateStore store, AlpacaClient alpaca) {
        this.props = props;
        this.paths = paths;
        this.store = store;
        this.alpaca = alpaca;
    }

    public List<String> run() {
        List<String> tickers = store.readLines(paths.tickersFile()).stream()
                .map(String::toUpperCase).toList();

        if (tickers.size() <= props.maxTickersDirect()) {
            log.info("{} tickers <= {} — no screening needed.", tickers.size(), props.maxTickersDirect());
            List<String> kept = new ArrayList<>();
            for (String t : tickers) {
                if (underMaxPrice(t)) {
                    kept.add(t);
                }
            }
            store.writeLines(paths.dailyTradeableFile(), kept);
            return kept;
        }

        log.info("Screening {} tickers for top 50 by volatility…", tickers.size());
        Map<String, Double> scores = new LinkedHashMap<>();
        for (String t : tickers) {
            double[] sp = scoreTicker(safeDaily(t));
            double score = sp[0];
            double price = sp[1];
            if (props.maxStockPrice() > 0 && price > props.maxStockPrice()) {
                log.debug("  {}: price ${} > ${} max — excluded.", t, price, props.maxStockPrice());
                continue;
            }
            scores.put(t, score);
        }

        List<String> top50 = scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(50)
                .map(Map.Entry::getKey)
                .toList();
        store.writeLines(paths.dailyTradeableFile(), top50);
        log.info("Volatility screen done. Top {}.", top50.size());
        return top50;
    }

    private List<Bar> safeDaily(String symbol) {
        try {
            return alpaca.getDailyBars(symbol, 30);
        } catch (RuntimeException e) {
            log.warn("Volatility score failed for {}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    /** Returns {score, lastPrice}; {0,0} if fewer than 5 bars (matches Python failure path). */
    static double[] scoreTicker(List<Bar> daily) {
        int n = daily == null ? 0 : daily.size();
        if (n < 5) {
            return new double[]{0.0, 0.0};
        }

        double atrPct = IndicatorEngine.dailyAtrPct(daily, 14);

        // range_pct: mean of (high-low)/close over the last 5 bars, ×100
        double rangeSum = 0;
        for (int i = n - 5; i < n; i++) {
            Bar b = daily.get(i);
            rangeSum += (b.high() - b.low()) / b.close();
        }
        double rangePct = rangeSum / 5 * 100;

        // volume ratio: 5-day avg vs full-window avg
        double avgVolAll = 0;
        for (Bar b : daily) {
            avgVolAll += b.volume();
        }
        avgVolAll /= n;
        double avgVol5 = 0;
        for (int i = n - 5; i < n; i++) {
            avgVol5 += daily.get(i).volume();
        }
        avgVol5 /= 5;
        double volRatio = avgVolAll > 0 ? avgVol5 / avgVolAll : 1.0;

        // gap_pct: mean of |open - prevClose|/prevClose over the last 5 bars, ×100 (skip i=0)
        double gapSum = 0;
        int gapCount = 0;
        for (int i = n - 5; i < n; i++) {
            if (i == 0) {
                continue;
            }
            double prevClose = daily.get(i - 1).close();
            gapSum += Math.abs(daily.get(i).open() - prevClose) / prevClose;
            gapCount++;
        }
        double gapPct = gapCount > 0 ? gapSum / gapCount * 100 : 0.0;

        double score = atrPct * 0.35 + rangePct * 0.25 + volRatio * 20 * 0.25 + gapPct * 0.15;
        return new double[]{score, daily.get(n - 1).close()};
    }

    private boolean underMaxPrice(String symbol) {
        if (props.maxStockPrice() <= 0) {
            return true;
        }
        try {
            double price = alpaca.getLatestPrice(symbol);
            if (price > props.maxStockPrice()) {
                log.info("  Skipping {}: price ${} > ${} max.", symbol, price, props.maxStockPrice());
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Price check failed for {}, keeping it: {}", symbol, e.getMessage());
            return true;
        }
    }
}
