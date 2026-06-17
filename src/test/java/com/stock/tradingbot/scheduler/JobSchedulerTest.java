package com.stock.tradingbot.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class JobSchedulerTest {

    private static final ZoneId ET = ZoneId.of("America/New_York");

    private static ZonedDateTime et(int y, int mo, int d, int h, int mi) {
        return LocalDateTime.of(y, mo, d, h, mi).atZone(ET);
    }

    @Test
    void tradingWindowIsWeekday930To355() {
        // 2026-06-16 is a Tuesday.
        assertThat(JobScheduler.withinTradingWindow(et(2026, 6, 16, 9, 30))).isTrue();
        assertThat(JobScheduler.withinTradingWindow(et(2026, 6, 16, 15, 54))).isTrue();
        assertThat(JobScheduler.withinTradingWindow(et(2026, 6, 16, 9, 29))).isFalse();
        assertThat(JobScheduler.withinTradingWindow(et(2026, 6, 16, 15, 55))).isFalse();
        // 2026-06-13 is a Saturday.
        assertThat(JobScheduler.withinTradingWindow(et(2026, 6, 13, 12, 0))).isFalse();
    }
}
