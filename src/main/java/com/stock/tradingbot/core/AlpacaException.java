package com.stock.tradingbot.core;

/** Thrown when the Alpaca API returns a non-2xx response. Carries the HTTP status. */
public class AlpacaException extends RuntimeException {

    private final int statusCode;

    public AlpacaException(int statusCode, String body) {
        super("Alpaca API HTTP " + statusCode + ": " + body);
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }
}
