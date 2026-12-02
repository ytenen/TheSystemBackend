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
                        CREATE TABLE quests (id BIGINT PRIMARY KEY, type VARCHAR(32))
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
                        INSERT INTO quests VALUES
                        (10, 'PERSONAL'), (11, 'PERSONAL'), (12, 'DAILY')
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

                try (ResultSet rs = statement.executeQuery("""
                        SELECT player_id, quest_id, scope_key, source, exp_granted,
                               stat_xp_granted
                        FROM reward_grants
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
}
