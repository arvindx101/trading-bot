package com.stock.tradingbot.core.model;

/**
 * A child leg of a bracket order (the stop-loss or take-profit). {@code type} is Alpaca's
 * order type — {@code "limit"} for the take-profit leg, {@code "stop"}/{@code "stop_limit"}
 * for the stop-loss. {@code filledAvgPrice} is null until the leg fills.
 */
public record OrderLeg(
        String id,
        String side,
        String type,
        String status,
        Double filledAvgPrice
) {
}
