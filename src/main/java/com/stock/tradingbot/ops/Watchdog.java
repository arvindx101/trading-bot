package com.stock.tradingbot.ops;

import java.time.DayOfWeek;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Exits the process if the scheduler freezes on a weekday (no heartbeat for >35 min), so a
 * supervisor (systemd Restart) can relaunch it — Java port of the Python watchdog thread.
 */
@Component
public class Watchdog {

    private static final Logger log = LoggerFactory.getLogger(Watchdog.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private final AtomicLong lastBeat = new AtomicLong(System.currentTimeMillis());

    /** Record a heartbeat (called by the scheduler). */
    public void beat() {
        lastBeat.set(System.currentTimeMillis());
    }

    /** Start the watchdog thread (called once at startup, production only). */
    public void start() {
        Thread t = new Thread(this::loop, "watchdog");
        t.setDaemon(true);
        t.start();
        log.info("Watchdog thread started.");
    }

    private void loop() {
        while (true) {
            try {
                Thread.sleep(120_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            ZonedDateTime now = ZonedDateTime.now(ET);
            if (now.getDayOfWeek() == DayOfWeek.SATURDAY || now.getDayOfWeek() == DayOfWeek.SUNDAY) {
                lastBeat.set(System.currentTimeMillis());   // reset over the weekend
                continue;
            }
            long elapsedMin = (System.currentTimeMillis() - lastBeat.get()) / 60_000;
            if (elapsedMin > 35) {
                log.error("WATCHDOG: Scheduler frozen ({} min since last heartbeat). Forcing exit.", elapsedMin);
                System.exit(1);
            }
        }
    }
}
