package org.smorodin.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Rehearses V5 + V6 on a non-empty legacy-shaped schema, including orphan
 * player_quests data which historically had no foreign key.
 */
@SpringBootTest
class QuestLegacyPersonalMigrationIntegrationTest {
    @Autowired DataSource dataSource;

    @Test
    void oldPersonalClaimsMustBeRecordedWithoutTouchingExpOrStatXp() throws Exception {
        String schema = "personal_claim_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                statement.execute("""
                        CREATE TABLE players (
                            id BIGINT PRIMARY KEY, exp BIGINT, level INTEGER,
                            strength INTEGER, will INTEGER
                        )
                        """);
                statement.execute("""
                        CREATE TABLE quests (
                            id BIGSERIAL PRIMARY KEY,
                            owner_id BIGINT,
                            type VARCHAR(32) NOT NULL,
                            title VARCHAR(200) NOT NULL,
                            description VARCHAR(1000),
                            targets JSON,
                            exp_reward INTEGER NOT NULL,
                            stat_xp_rewards JSON NOT NULL DEFAULT '{}'::json,
                            reset_interval VARCHAR(255) NOT NULL,
                            CONSTRAINT quests_reset_interval_check
                                CHECK (reset_interval IN ('DAILY', 'WEEKLY', 'NONE')),
                            CONSTRAINT quests_type_check CHECK (type IN (
                                'DAILY', 'WEEKLY', 'MAIN', 'EVENT', 'HIDDEN', 'PERSONAL'
                            ))
                        )
                        """);
                statement.execute("""
                        CREATE TABLE player_quests (
                            id BIGINT PRIMARY KEY, player_id BIGINT, quest_id BIGINT,
                            status VARCHAR(32), progress JSON, last_reset_date DATE
                        )
                        """);
                statement.execute("""
                        CREATE TABLE player_stat_progress (
                            player_id BIGINT, stat_type VARCHAR(32), current_xp INTEGER,
                            PRIMARY KEY (player_id, stat_type)
                        )
                        """);
                statement.execute("""
                        CREATE TABLE player_daily_quest_settings (
                            player_id BIGINT PRIMARY KEY,
                            active_targets JSON, pending_targets JSON,
                            pending_effective_date DATE
                        )
                        """);
                statement.execute("INSERT INTO players VALUES (42, 650, 3, 15, 10)");
                statement.execute("""
                        INSERT INTO quests (
                            id, owner_id, type, title, description, targets,
                            exp_reward, stat_xp_rewards, reset_interval
                        ) VALUES
                        (10, 42, 'PERSONAL', 'Completed personal', NULL,
                            '{"read":1}'::json, 100, '{}'::json, 'NONE'),
                        (11, 42, 'PERSONAL', 'Active personal', NULL,
                            '{"walk":1}'::json, 100, '{}'::json, 'NONE'),
                        (12, NULL, 'DAILY', 'Daily Training', NULL,
                            '{"pushups":20}'::json, 100, '{"STRENGTH":25}'::json, 'DAILY')
                        """);
                statement.execute("""
                        INSERT INTO player_quests VALUES
                        (100, 42, 10, 'COMPLETED', '{}'::json, '2031-05-10'),
                        (101, 42, 11, 'ACTIVE', '{}'::json, '2031-05-10'),
                        (102, 99, 10, 'COMPLETED', '{}'::json, '2031-05-10')
                        """);
                statement.execute("""
                        INSERT INTO player_stat_progress VALUES (42, 'STRENGTH', 75)
                        """);

                ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                        "db/migration/V5__quest_period_reward_persistence.sql"));
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                        "db/migration/V6__import_legacy_personal_reward_claims.sql"));
                // No reward duplicates even if a repair script replays the import.
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                        "db/migration/V6__import_legacy_personal_reward_claims.sql"));

                // A Daily request already stored under V5 keeps its positive sequence.
                statement.execute("""
                        INSERT INTO player_quest_progress_requests (
                            player_id, request_id, payload_hash, period_sequence,
                            response_body, response_language
                        ) VALUES (
                            42, '550e8400-e29b-41d4-a716-446655440000',
                            '%s', 1, '{"message":"daily"}'::jsonb, 'en'
                        )
                        """.formatted("a".repeat(64)));

                ScriptUtils.executeSqlScript(connection, new ClassPathResource(
                        "db/migration/V7__repeatable_quest_support.sql"));

                long repeatableId;
                try (ResultSet rs = statement.executeQuery("""
                        SELECT id, title, description, targets::text, exp_reward,
                               stat_xp_rewards::text, reset_interval, owner_id
                        FROM quests
                        WHERE type = 'REPEATABLE' AND owner_id IS NULL
                        """)) {
                    assertTrue(rs.next());
                    repeatableId = rs.getLong("id");
                    assertEquals("Push-ups", rs.getString("title"));
                    assertEquals("Log your push-ups", rs.getString("description"));
                    assertEquals("{\"pushups\":10}", rs.getString("targets"));
                    assertEquals(10, rs.getInt("exp_reward"));
                    assertEquals("{\"STRENGTH\":3}", rs.getString("stat_xp_rewards"));
                    assertEquals("NONE", rs.getString("reset_interval"));
                    assertNull(rs.getObject("owner_id"));
                    assertFalse(rs.next(), "V7 must seed exactly one global Push-ups template");
                }

                try (ResultSet rs = statement.executeQuery("""
                        SELECT period_sequence FROM player_quest_progress_requests
                        WHERE player_id = 42
                          AND request_id = '550e8400-e29b-41d4-a716-446655440000'
                        """)) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getLong(1));
                }

                // REPEATABLE requests use NULL; positive Daily/Hidden sequences remain valid.
                statement.execute("""
                        INSERT INTO player_quest_progress_requests (
                            player_id, request_id, payload_hash, period_sequence,
                            response_body, response_language
                        ) VALUES (
                            42, '550e8400-e29b-41d4-a716-446655440001',
                            '%s', NULL, '{"message":"repeatable"}'::jsonb, 'en'
                        )
                        """.formatted("b".repeat(64)));
                assertThrows(java.sql.SQLException.class, () -> statement.execute("""
                        INSERT INTO player_quest_progress_requests (
                            player_id, request_id, payload_hash, period_sequence,
                            response_body, response_language
                        ) VALUES (
                            42, '550e8400-e29b-41d4-a716-446655440002',
                            '%s', 0, '{}'::jsonb, 'en'
                        )
                        """.formatted("c".repeat(64))));

                // The new reward kind can use the existing permanent ledger and NULL period.
                statement.execute("""
                        INSERT INTO reward_grants (
                            player_id, quest_id, quest_period_id, scope_key,
                            reward_kind, exp_granted, stat_xp_granted, source
                        ) VALUES (
                            42, %d, NULL, 'MILESTONE:1', 'REPEATABLE_MILESTONE',
                            10, '{"STRENGTH":3}'::jsonb, 'ISSUED'
                        )
                        """.formatted(repeatableId));

                assertThrows(java.sql.SQLException.class, () -> statement.execute("""
                        INSERT INTO player_repeatable_quest_progress(player_id, quest_id, total_progress)
                        VALUES (42, %d, -1)
                        """.formatted(repeatableId)));
                statement.execute("""
                        INSERT INTO player_repeatable_quest_progress(player_id, quest_id, total_progress)
                        VALUES (42, %d, 1)
                        """.formatted(repeatableId));
                assertThrows(java.sql.SQLException.class, () -> statement.execute("""
                        UPDATE quests SET targets = '{"pushups":20}'::json
                        WHERE id = %d
                        """.formatted(repeatableId)));

                assertEquals(1, scalar(statement, """
                        SELECT count(*) FROM reward_grants
                        WHERE player_id = 42 AND quest_id = %d
                          AND reward_kind = 'REPEATABLE_MILESTONE'
                        """.formatted(repeatableId)));

                try (ResultSet rs = statement.executeQuery("""
                        SELECT player_id, quest_id, scope_key, source, exp_granted,
                               stat_xp_granted
                        FROM reward_grants
                        WHERE source = 'LEGACY_CLAIMED'
                        """)) {
                    assertTrue(rs.next());
                    assertEquals(42, rs.getLong("player_id"));
                    assertEquals(10, rs.getLong("quest_id"));
                    assertEquals("INSTANCE:100", rs.getString("scope_key"));
                    assertEquals("LEGACY_CLAIMED", rs.getString("source"));
                    assertNull(rs.getObject("exp_granted"));
                    assertNull(rs.getObject("stat_xp_granted"));
                    assertFalse(rs.next());
                }
                try (ResultSet rs = statement.executeQuery("""
                        SELECT exp, level, strength, will FROM players WHERE id = 42
                        """)) {
                    assertTrue(rs.next());
                    assertEquals(650, rs.getLong("exp"));
                    assertEquals(3, rs.getInt("level"));
                    assertEquals(15, rs.getInt("strength"));
                    assertEquals(10, rs.getInt("will"));
                }
                try (ResultSet rs = statement.executeQuery("""
                        SELECT current_xp FROM player_stat_progress
                        WHERE player_id = 42 AND stat_type = 'STRENGTH'
                        """)) {
                    assertTrue(rs.next());
                    assertEquals(75, rs.getInt(1));
                }
            } finally {
                connection.setSchema("public");
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static int scalar(Statement statement, String sql) throws java.sql.SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
