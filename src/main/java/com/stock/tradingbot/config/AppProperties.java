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

        // ── Learning loop (post-day weight/param tuning) ──
        boolean learningEnabled,            // master toggle for the learning agent
        int learningMinTrades,              // min accumulated closed trades before an update runs (anti-noise)
        int learningLookbackDays,           // max age (days) of trades pooled into a learning batch
        double learningMaxAbsPnlPct,        // drop trades with |pnl_pct| above this as bad-tick outliers
        double learningMaxWeightStep,       // hard ± cap on any indicator weight change per update
        double learningRate,                // fraction of the proposed weight delta actually applied
        double learningWeightDecay,         // each update, pull weights this fraction toward the equal-weight prior
        boolean learningGroundedCredit,     // derive weight deltas from score↔P&L, not the LLM's labels
        boolean learningAutoRevert,         // revert a change whose forward performance got worse
        double learningRevertMargin,        // required avg-P&L-per-trade worsening (pct points) to trigger a revert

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
