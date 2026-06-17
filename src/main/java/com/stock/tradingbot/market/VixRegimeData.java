package com.stock.tradingbot.market;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/** Today's market regime classification (persisted to vix_regime.json). */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonIgnoreProperties(ignoreUnknown = true)
public record VixRegimeData(
        String regime,
        double vixCurrent,
        double vixAvg90d,
        boolean vixRising,
        double spyChangePct,
        String updatedAt
) {
    public static VixRegimeData normalDefault() {
        return new VixRegimeData("NORMAL", 0.0, 0.0, false, 0.0, null);
    }
}
