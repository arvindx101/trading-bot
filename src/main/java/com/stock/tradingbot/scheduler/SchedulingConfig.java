package com.stock.tradingbot.scheduler;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables Spring's cron scheduling in production. Disabled in tests
 * ({@code bot.scheduling.enabled=false}) so {@code @Scheduled} jobs never fire mid-test.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "bot.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
