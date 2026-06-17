package com.stock.tradingbot.ops;

import com.stock.tradingbot.persistence.BotPaths;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Exclusive file lock ensuring a single bot instance — Java port of the Python flock guard.
 * The channel/lock are held for the process lifetime.
 */
@Component
public class SingleInstanceLock {

    private static final Logger log = LoggerFactory.getLogger(SingleInstanceLock.class);

    private final BotPaths paths;
    @SuppressWarnings({"unused", "FieldCanBeLocal"})
    private FileChannel channel;
    @SuppressWarnings({"unused", "FieldCanBeLocal"})
    private FileLock lock;

    public SingleInstanceLock(BotPaths paths) {
        this.paths = paths;
    }

    /** Acquire the lock or exit(0) if another instance already holds it. */
    public void acquire() {
        try {
            channel = FileChannel.open(paths.baseDir().resolve("trading_bot.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = channel.tryLock();
            if (lock == null) {
                System.out.println("[trading_bot] Another instance is already running — exiting.");
                System.exit(0);
            }
        } catch (IOException e) {
            log.error("Could not acquire instance lock: {}", e.getMessage());
            System.exit(1);
        }
    }
}
