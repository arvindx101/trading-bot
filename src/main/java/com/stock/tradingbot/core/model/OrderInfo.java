package com.stock.tradingbot.core.model;

import java.util.List;

/**
 * A single Alpaca order with its nested bracket legs (fetched with {@code nested=true}).
 * Used by the position monitor to confirm a bracket fill against the broker's truth instead
 * of guessing the exit from a live quote. {@code status} is the entry leg's status (e.g.
 * {@code "new"}, {@code "filled"}); {@code legs} holds the stop-loss / take-profit children.
 */
public record OrderInfo(
        String id,
        String symbol,
        String status,
        Double filledAvgPrice,
        List<OrderLeg> legs
) {
}
