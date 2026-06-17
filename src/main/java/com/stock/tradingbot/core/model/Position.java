package com.stock.tradingbot.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** An open Alpaca position. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Position(
        @JsonProperty("symbol") String symbol,
        @JsonProperty("qty") double qty,
        @JsonProperty("avg_entry_price") double avgEntryPrice,
        @JsonProperty("market_value") double marketValue,
        @JsonProperty("current_price") double currentPrice,
        @JsonProperty("unrealized_pl") double unrealizedPl,
        @JsonProperty("unrealized_plpc") double unrealizedPlpc
) {
}
