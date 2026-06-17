package com.stock.tradingbot.core.model;

/** Result of placing a bracket order: the order id and the computed SL/TP levels. */
public record BracketOrderResult(
        String id,
        String symbol,
        double qty,
        double stopLossPrice,
        double takeProfitPrice
) {
}
