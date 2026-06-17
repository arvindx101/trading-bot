package com.stock.tradingbot.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Alpaca account snapshot (numeric fields arrive as JSON strings; Jackson coerces them). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Account(
        @JsonProperty("portfolio_value") double portfolioValue,
        @JsonProperty("buying_power") double buyingPower,
        @JsonProperty("last_equity") double lastEquity,
        @JsonProperty("cash") double cash,
        @JsonProperty("status") String status,
        @JsonProperty("account_blocked") boolean accountBlocked,
        @JsonProperty("trading_blocked") boolean tradingBlocked,
        @JsonProperty("pattern_day_trader") boolean patternDayTrader,
        @JsonProperty("daytrade_count") int daytradeCount,
        @JsonProperty("multiplier") String multiplier
) {
    /** Cash accounts report multiplier "1"; margin accounts "2"/"4". */
    public boolean isCashAccount() {
        return "1".equals(multiplier);
    }
}
