package org.smorodin.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the new additive V5 against a disposable legacy-shaped PostgreSQL schema.
 * The real public schema and valuable user data are never modified by this test.
 */
@SpringBootTest
class QuestLifecycleSchemaMigrationIntegrationTest {

    @Autowired
    private DataSource dataSource;

    @Test
    void v5MustPreserveLegacyValuesAndEnforcePeriodRewardAndRequestConstraints()
            throws Exception {
        String schema = "quest_v5_test_" + UUID.randomUUID().toString().replace("-", "");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                createLegacyFixture(statement);

                ScriptUtils.executeSqlScript(
                        connection,
                        new ClassPathResource(
                                "db/migration/V5__quest_period_reward_persistence.sql"
                        )
                );

                // V5 is inert. It must not attempt to claim existing rewards,
                // apply queued settings, or modify accumulated stats/EXP.
                try (ResultSet result = statement.executeQuery("""
                        SELECT exp, level, strength, will FROM players WHERE id = 42
                        """)) {
                    assertTrue(result.next());
                    assertEquals(650, result.getLong("exp"));
                    assertEquals(3, result.getInt("level"));
                    assertEquals(15, result.getInt("strength"));
                    assertEquals(10, result.getInt("will"));
                }
                try (ResultSet result = statement.executeQuery("""
                        SELECT current_xp FROM player_stat_progress
                        WHERE player_id = 42 AND stat_type = 'STRENGTH'
                        """)) {
                    assertTrue(result.next());
                    assertEquals(75, result.getInt(1));
                }
                try (ResultSet result = statement.executeQuery("""
                        SELECT active_targets::text, pending_targets::text,
                               pending_effective_date
                        FROM player_daily_quest_settings WHERE player_id = 42
                        """)) {
                    assertTrue(result.next());
                    assertTrue(result.getString(1).contains("pushups"));
                    assertTrue(result.getString(2).contains("squats"));
                    assertEquals("2030-01-02", result.getDate(3).toString());
                }

                for (String table : new String[]{
                        "player_game_day_state",
                        "player_quest_periods",
                        "reward_grants",
                        "player_quest_progress_requests",
                        "legacy_daily_pending_archive"
                }) {
                    try (ResultSet result = statement.executeQuery(
                            "SELECT count(*) FROM " + table)) {
                        assertTrue(result.next());
                        assertEquals(0, result.getInt(1), table + " must begin empty");
                    }
                }

                // The player/game-day record is persisted independently of quests.
                statement.execute("""
                        INSERT INTO player_game_day_state(player_id)
                        VALUES (42)
                        """);
                assertThrows(SQLException.class, () -> statement.execute("""
                        UPDATE player_game_day_state
                        SET current_period_sequence = 1
                        WHERE player_id = 42
                        """));
                statement.execute("""
                        UPDATE player_game_day_state
                        SET current_period_sequence = 1,
                            current_period_key = '2030-01-01',
                            current_period_started_at = '2030-01-01T00:00:00Z',
                            next_rollover_at = '2030-01-02T00:00:00Z'
                        WHERE player_id = 42
                        """);

                statement.execute("""
                        INSERT INTO player_quest_periods (
                            player_id, quest_id, period_sequence, period_key,
                            time_zone, progress, frozen_targets
                        ) VALUES (
                            42, 11, 1, '2030-01-01', 'UTC',
                            '{}'::jsonb, '{"pushups":40}'::jsonb
                        )
                        """);
                assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO player_quest_periods (
                            player_id, quest_id, period_sequence, period_key, time_zone
                        ) VALUES (42, 11, 1, '2030-01-01', 'UTC')
                        """));
                assertThrows(SQLException.class, () -> statement.execute("""
                        UPDATE player_quest_periods
                        SET frozen_targets = '{"pushups":10}'::jsonb
                        WHERE player_id = 42 AND quest_id = 11
                        """));
                statement.execute("""
                        UPDATE player_quest_periods
                        SET progress = '{"pushups":20}'::jsonb,
                            status = 'COMPLETED', completed_at = CURRENT_TIMESTAMP
                        WHERE player_id = 42 AND quest_id = 11
                        """);

                // The DB enforces one immutable completion-grant per scope.
                statement.execute("""
                        INSERT INTO reward_grants (
                            player_id, quest_id, quest_period_id, scope_key,
                            reward_kind, exp_granted, stat_xp_granted, source
                        )
                        SELECT 42, 11, id, 'DAY:1', 'COMPLETION',
                               200, '{"STRENGTH":25,"WILL":25}'::jsonb, 'ISSUED'
                        FROM player_quest_periods WHERE player_id = 42
                        """);
                assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO reward_grants (
                            player_id, quest_id, scope_key, reward_kind,
                            exp_granted, stat_xp_granted, source
                        ) VALUES (
                            42, 11, 'DAY:1', 'COMPLETION',
                            200, '{}'::jsonb, 'ISSUED'
                        )
                        """));
                assertThrows(SQLException.class, () -> statement.execute("""
                        UPDATE reward_grants SET exp_granted = 999
                        WHERE player_id = 42 AND quest_id = 11
                        """));
                assertThrows(SQLException.class, () -> statement.execute("""
                        DELETE FROM reward_grants
                        WHERE player_id = 42 AND quest_id = 11
                        """));

                // Future cutover may record a historical claim with UNKNOWN sums.
                statement.execute("""
                        INSERT INTO reward_grants (
                            player_id, quest_id, scope_key, reward_kind, source
                        ) VALUES (42, 10, 'DAY:1', 'COMPLETION', 'LEGACY_CLAIMED')
                        """);
                try (ResultSet result = statement.executeQuery("""
                        SELECT exp_granted, stat_xp_granted FROM reward_grants
                        WHERE player_id = 42 AND quest_id = 10
                        """)) {
                    assertTrue(result.next());
                    assertNull(result.getObject(1));
                    assertNull(result.getObject(2));
                }
                assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO reward_grants (
                            player_id, quest_id, scope_key, reward_kind,
                            exp_granted, stat_xp_granted, source
                        ) VALUES (
                            42, 10, 'DAY:2', 'COMPLETION',
                            NULL, '{}'::jsonb, 'ISSUED'
                        )
                        """));
                assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO reward_grants (
                            player_id, quest_id, quest_period_id, scope_key,
                            reward_kind, exp_granted, stat_xp_granted, source
                        )
                        SELECT 42, 10, id, 'DAY:3', 'COMPLETION',
                               100, '{}'::jsonb, 'ISSUED'
                        FROM player_quest_periods WHERE player_id = 42
                        """));

                // The UUID is unique for a player across ALL periods.
                String requestInsert = """
                        INSERT INTO player_quest_progress_requests (
                            player_id, request_id, payload_hash,
                            period_sequence, response_body, response_language
                        ) VALUES (
                            42, '550e8400-e29b-41d4-a716-446655440000',
                            '%s', 1, '{"message":"ok"}'::jsonb, 'en'
                        )
                        """.formatted("a".repeat(64));
                statement.execute(requestInsert);
                assertThrows(SQLException.class, () -> statement.execute(requestInsert));

                // Old pending settings are not archived or cleared until cutover.
                try (ResultSet result = statement.executeQuery("""
                        SELECT count(*) FROM legacy_daily_pending_archive
                        """)) {
                    assertTrue(result.next());
                    assertEquals(0, result.getInt(1));
                }
                try (ResultSet result = statement.executeQuery("""
                        SELECT status FROM player_quests
                        WHERE player_id = 42 AND quest_id = 10
                        """)) {
                    assertTrue(result.next());
                    assertEquals("COMPLETED", result.getString(1));
                }
            } finally {
                connection.setSchema("public");
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static void createLegacyFixture(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE players (
                    id BIGINT PRIMARY KEY, exp BIGINT NOT NULL, level INT NOT NULL,
                    strength INT NOT NULL, will INT NOT NULL
                )
                """);
        statement.execute("""
                CREATE TABLE quests (
                    id BIGINT PRIMARY KEY, type VARCHAR(32) NOT NULL
                )
                """);
        statement.execute("""
                CREATE TABLE player_quests (
                    id BIGINT PRIMARY KEY, player_id BIGINT NOT NULL,
                    quest_id BIGINT NOT NULL, progress JSON, status VARCHAR(16),
                    last_reset_date DATE
                )
                """);
        statement.execute("""
                CREATE TABLE player_stat_progress (
                    player_id BIGINT, stat_type VARCHAR(32), current_xp INT,
                    PRIMARY KEY(player_id, stat_type)
                )
                """);
        statement.execute("""
                CREATE TABLE player_daily_quest_settings (
                    player_id BIGINT PRIMARY KEY, active_targets JSON,
                    pending_targets JSON, pending_effective_date DATE
                )
                """);
        statement.execute("""
                INSERT INTO players VALUES (42, 650, 3, 15, 10)
                """);
        statement.execute("""
                INSERT INTO quests VALUES (10, 'DAILY'), (11, 'HIDDEN'), (12, 'PERSONAL')
                """);
        statement.execute("""
                INSERT INTO player_quests VALUES
                (100, 42, 10, '{"pushups":20}'::json, 'COMPLETED', '2030-01-01')
                """);
        statement.execute("""
                INSERT INTO player_stat_progress VALUES (42, 'STRENGTH', 75)
                """);
        statement.execute("""
                INSERT INTO player_daily_quest_settings VALUES (
                    42, '{"pushups":20}'::json,
                    '{"squats":30}'::json, '2030-01-02'
                )
                """);
    }
}
