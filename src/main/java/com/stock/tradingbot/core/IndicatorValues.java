package com.stock.tradingbot.core;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/**
 * Computed technical indicators + composite score for one symbol — the Java equivalent of
 * the Python {@code IndicatorValues} dataclass. Serialized with snake_case keys so it stays
 * compatible with the Python trade-journal JSON.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record IndicatorValues(
        String symbol,
        String timestamp,
        double currentPrice,
        double vwap,
        double vwapStd1Upper,
        double vwapStd1Lower,
        double vwapStd2Upper,
        double vwapStd2Lower,
        double rsi,
        double macd,
        double macdSignal,
        double macdHist,
        double bbUpper,
        double bbMid,
        double bbLower,
        double ema9,
        double ema21,
        double atr,
        double volumeRatio,
        double stochK,
        double stochD,
        double obv,
        double vwapSlope,
        double rsiSlope,
        double dailyVolumeRatio,
        double dailyVolumeTrend,
        double dailyVolumeMean,
        double compositeScore,
        String signal,
        double confidence
) {
}
