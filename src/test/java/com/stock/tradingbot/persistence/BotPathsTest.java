package com.stock.tradingbot.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BotPathsTest {

    @Test
    void dailyDirIsTodaysEtFolderAndCreatedOnAccess(@TempDir Path dir) {
        BotPaths paths = new BotPaths(dir.toString());
        String today = LocalDate.now(ZoneId.of("America/New_York")).toString();

        assertThat(paths.runDate()).isEqualTo(today);
        assertThat(paths.dailyDir()).isEqualTo(dir.resolve("data").resolve(today));
        assertThat(Files.isDirectory(paths.dailyDir())).isTrue();           // created on demand

        // Daily artifacts live under today's folder; persistent state under data/.
        assertThat(paths.watchListFile()).isEqualTo(dir.resolve("data").resolve(today).resolve("watch_list.txt"));
        assertThat(paths.tickersFile()).isEqualTo(dir.resolve("data").resolve("tickers.txt"));
    }
}
