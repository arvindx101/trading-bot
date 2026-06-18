package com.stock.tradingbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Central configuration, the Java equivalent of the Python {@code config.py} constants.
 * Values are bound from {@code application.yml} (prefix {@code bot}); secrets resolve from
 * the repo-root {@code .env} via spring-dotenv.
 *
 * <p>File paths are intentionally not here — they live in a dedicated paths/state component
 * (added in the persistence phase) because they depend on the run-date folder.
 */
@ConfigurationProperties(prefix = "bot")
public record AppProperties(
        // ── Alpaca (paper trading) ──
        String alpacaApiKey,
        String alpacaSecretKey,
        String alpacaPaperUrl,
        String alpacaLiveUrl,
        String alpacaDataUrl,
        boolean liveTrading,

        // ── Account / swing mode (cash account) ──
        String accountMode,           // "standard" | "cash"
        double swingMinComposite,     // conviction bar to open an unsettled-funded (swing) position
        double swingMinConfidence,

        // ── Anthropic ──
        String anthropicApiKey,
        String anthropicBaseUrl,
        String claudeModel,

        // ── Social (optional; bot degrades gracefully if unset) ──
        // Reddit needs no credentials — the research agent uses Reddit's public search.json.
        String xBearerToken,

        // ── Ticker limits ──
        int maxTickersDirect,
        int watchListMax,
        double maxStockPrice,

        // ── Claude cost controls ──
        int claudeBatchSize,
        double compositeScoreThreshold,
        int strategyMemoryMaxChars,

        // ── Risk parameters ──
        double maxPositionPct,
        double riskPerTradePct,
        double stopLossPct,
        double takeProfitPct,
        double maxDailyLossPct,
        double minBuyingPower,
        int bracketReconcileGraceSeconds,   // skip bracket-fill reconciliation for entries this fresh

        // ── Pattern Day Trader (FINRA) guard ──
        boolean pdtSwingEnabled,            // under the equity threshold, open overnight swings instead of day trades
        double pdtEquityThreshold,          // PDT applies to margin accounts below this equity ($25k)

        // ── Entry time window (ET) ──
        int entryStartHour,
        int entryEndHour,

        // ── VIX regime thresholds ──
        double rsiBuyMax,
        double rsiBuyMaxHighVol,
        double vwapSlopeMin,
        double highVolPositionMult,

        // ── Indicator engine ──
        int barsLookback
) {
}
