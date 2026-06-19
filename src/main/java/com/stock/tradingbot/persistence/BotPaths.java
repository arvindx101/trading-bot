package com.stock.tradingbot.persistence;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Filesystem layout, the Java equivalent of the path constants in {@code config.py}.
 *
 * <ul>
 *   <li>{@code BASE_DIR} — project root (operational files; defaults to the working dir).</li>
 *   <li>{@code DATA_DIR} — {@code data/}; persistent state that carries across days.</li>
 *   <li>{@code DAILY_DIR} — {@code data/<today ET>/}; artifacts regenerated each day.
 *       Resolved on access from the current ET date, so a long-running process rolls to a
 *       new folder automatically at midnight (jobs run 8:45–16:15 ET, far from the boundary).</li>
 * </ul>
 */
@Component
public class BotPaths {

    private static final Logger log = LoggerFactory.getLogger(BotPaths.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private final Path baseDir;
    private final Path dataDir;

    public BotPaths(@Value("${bot.base-dir:#{systemProperties['user.dir']}}") String baseDir) {
        this.baseDir = Path.of(baseDir).toAbsolutePath().normalize();
        this.dataDir = this.baseDir.resolve("data");
    }

    @PostConstruct
    void createDirs() {
        dailyDir();   // also creates dataDir + today's folder
        log.info("Paths ready: base={} data={} daily={}", baseDir, dataDir, dataDir.resolve(runDate()));
    }

    public Path baseDir() { return baseDir; }
    public Path dataDir() { return dataDir; }
    public String runDate() { return LocalDate.now(ET).toString(); }   // yyyy-MM-dd, current ET date

    /** Today's dated folder (created on demand) — rolls automatically each ET day. */
    public Path dailyDir() {
        Path daily = dataDir.resolve(runDate());
        try {
            Files.createDirectories(daily);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create daily directory", e);
        }
        return daily;
    }

    // ── Persistent state (carries across trading days) ──
    public Path tickersFile()              { return dataDir.resolve("tickers.txt"); }
    public Path tradeJournalFile()         { return dataDir.resolve("trade_journal.json"); }
    public Path indicatorWeightsFile()     { return dataDir.resolve("indicator_weights.json"); }
    public Path strategyMemoryFile()       { return dataDir.resolve("strategy_memory.md"); }
    public Path indicatorPerformanceLog()  { return dataDir.resolve("indicator_performance_log.md"); }
    public Path openPositionsFile()        { return dataDir.resolve("open_positions.json"); }
    public Path tradingParamsFile()        { return dataDir.resolve("trading_params.json"); }
    public Path accountSnapshotFile()      { return dataDir.resolve("account_snapshot.json"); }

    // ── Daily artifacts (regenerated each day → data/<today ET>/) ──
    public Path dailyTradeableFile() { return dailyDir().resolve("daily_tradeable.txt"); }
    public Path watchListFile()      { return dailyDir().resolve("watch_list.txt"); }
    public Path watchListReasoningFile() { return dailyDir().resolve("watch_list_reasoning.json"); }
    public Path researchReportFile() { return dailyDir().resolve("research_report.json"); }
    public Path dailyClosedFile()    { return dailyDir().resolve("daily_closed.json"); }
    public Path vixRegimeFile()      { return dailyDir().resolve("vix_regime.json"); }
}
