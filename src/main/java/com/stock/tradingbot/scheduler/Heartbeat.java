package com.stock.tradingbot.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Liveness heartbeat — mirrors the Python bot's 30-minute heartbeat. Also keeps the JVM
 * alive (the scheduling thread pool is non-daemon) in this non-web application.
 *
 * <p>Placeholder for the full scheduler wired up in a later phase.
 */
@Component
public class Heartbeat {

    private static final Logger log = LoggerFactory.getLogger(Heartbeat.class);

    @Scheduled(cron = "0 */30 * * * MON-FRI", zone = "America/New_York")
    public void beat() {
        log.info("♥ HEARTBEAT — bot alive");
    }
}
