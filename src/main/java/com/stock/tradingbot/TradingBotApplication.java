package com.stock.tradingbot;

import com.stock.tradingbot.config.AppProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Entry point for the Java/Spring port of the trading bot.
 *
 * <p>Runs as a non-web Spring Boot application; APScheduler is replaced by Spring's
 * {@code @EnableScheduling} (see {@code scheduler} package). All times are driven on the
 * America/New_York zone to match the original Python bot.
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(AppProperties.class)
public class TradingBotApplication {

    public static void main(String[] args) {
        SpringApplication.run(TradingBotApplication.class, args);
    }
}
