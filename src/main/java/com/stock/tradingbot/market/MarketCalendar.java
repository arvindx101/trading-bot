package com.stock.tradingbot.market;

import com.stock.tradingbot.core.AlpacaClient;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Market-calendar helper for T+1 settlement. Uses Alpaca's calendar (honors holidays);
 * falls back to a weekend-skipping heuristic if the calendar can't be fetched.
 */
@Component
public class MarketCalendar {

    private final AlpacaClient alpaca;

    public MarketCalendar(AlpacaClient alpaca) {
        this.alpaca = alpaca;
    }

    /**
     * True if {@code date} is a trading day per Alpaca's calendar (honors market holidays such as
     * Juneteenth, Thanksgiving, etc.). Falls back to a weekday check if the calendar can't be
     * fetched — that fallback does NOT know holidays, so the live calendar is preferred.
     */
    public boolean isTradingDay(LocalDate date) {
        try {
            return alpaca.getCalendarDates(date, date).contains(date);
        } catch (RuntimeException e) {
            DayOfWeek dow = date.getDayOfWeek();
            return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
        }
    }

    /** The next trading day strictly after {@code date} (T+1 settlement date). */
    public LocalDate nextTradingDay(LocalDate date) {
        try {
            List<LocalDate> days = alpaca.getCalendarDates(date.plusDays(1), date.plusDays(10));
            for (LocalDate d : days) {
                if (d.isAfter(date)) {
                    return d;
                }
            }
        } catch (RuntimeException ignored) {
            // fall back to weekend skipping
        }
        LocalDate d = date.plusDays(1);
        while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) {
            d = d.plusDays(1);
        }
        return d;
    }
}
