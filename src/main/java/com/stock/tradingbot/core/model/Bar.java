package com.stock.tradingbot.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/** A single OHLCV bar from Alpaca's market-data API (keys are abbreviated: t/o/h/l/c/v). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Bar(
        @JsonProperty("t") Instant timestamp,
        @JsonProperty("o") double open,
        @JsonProperty("h") double high,
        @JsonProperty("l") double low,
        @JsonProperty("c") double close,
        @JsonProperty("v") long volume
) {
}
