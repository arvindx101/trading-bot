package com.stock.tradingbot.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.stock.tradingbot.core.AlpacaClient;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class MarketCalendarTest {

    @Test
    void usesAlpacaCalendarForNextTradingDay() {
        AlpacaClient alpaca = mock(AlpacaClient.class);
        when(alpaca.getCalendarDates(any(), any()))
                .thenReturn(List.of(LocalDate.of(2026, 6, 17), LocalDate.of(2026, 6, 18)));
        assertThat(new MarketCalendar(alpaca).nextTradingDay(LocalDate.of(2026, 6, 16)))
                .isEqualTo(LocalDate.of(2026, 6, 17));
    }

    @Test
    void fallsBackToWeekendSkipOnError() {
        AlpacaClient alpaca = mock(AlpacaClient.class);
        when(alpaca.getCalendarDates(any(), any())).thenThrow(new RuntimeException("offline"));
        // Friday 2026-06-12 → Monday 2026-06-15.
        assertThat(new MarketCalendar(alpaca).nextTradingDay(LocalDate.of(2026, 6, 12)))
                .isEqualTo(LocalDate.of(2026, 6, 15));
    }

    @Test
    void isTradingDayHonorsHolidayCalendar() {
        AlpacaClient alpaca = mock(AlpacaClient.class);
        MarketCalendar cal = new MarketCalendar(alpaca);
        LocalDate juneteenth = LocalDate.of(2026, 6, 19);   // Friday, market holiday
        LocalDate normal = LocalDate.of(2026, 6, 18);        // Thursday, open

        when(alpaca.getCalendarDates(juneteenth, juneteenth)).thenReturn(List.of());          // closed
        when(alpaca.getCalendarDates(normal, normal)).thenReturn(List.of(normal));            // open

        assertThat(cal.isTradingDay(juneteenth)).isFalse();
        assertThat(cal.isTradingDay(normal)).isTrue();
    }
}
