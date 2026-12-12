package org.smorodin.core.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;

/** Bounded daily removal of idempotency cache, never the permanent ledger. */
@Component
public class QuestRequestCleanup {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public QuestRequestCleanup(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    // Cron invokes this method through Spring, so this boundary must be
    // transactional itself. Calling cleanup() internally does not use AOP.
    @Scheduled(cron = "0 15 3 * * *", zone = "UTC")
    @Transactional
    public void scheduledCleanup() {
        cleanup();
    }

    @Transactional
    public int cleanup() {
        int deleted = 0;
        Timestamp cutoff = Timestamp.from(clock.instant().minus(Duration.ofDays(90)));
        for (int batch = 0; batch < 10; batch++) {
            int count = jdbc.update("""
                    DELETE FROM player_quest_progress_requests
                    WHERE (player_id, request_id) IN (
                        SELECT player_id, request_id
                        FROM player_quest_progress_requests
                        WHERE period_sequence IS NOT NULL
                          AND created_at < ?
                        ORDER BY created_at, player_id, request_id
                        LIMIT 1000
                        FOR UPDATE SKIP LOCKED
                        )
                    """, cutoff);
            deleted += count;
            if (count < 1000) break;
        }
        return deleted;
    }
}
