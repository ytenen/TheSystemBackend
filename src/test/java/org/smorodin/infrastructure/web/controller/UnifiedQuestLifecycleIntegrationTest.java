package org.smorodin.infrastructure.web.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.smorodin.core.model.enums.StatType;
import org.smorodin.core.service.PlayerService;
import org.smorodin.core.service.QuestRequestCleanup;
import org.smorodin.infrastructure.auth.AuthService;
import org.smorodin.infrastructure.web.dto.AuthResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class UnifiedQuestLifecycleIntegrationTest {
    private static final Instant START = Instant.parse("2031-05-11T10:00:00Z");

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        AdjustableClock adjustableClock() {
            return new AdjustableClock();
        }
    }

    static class AdjustableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(START);
        void set(Instant value) { now.set(value); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now.get(); }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthService auth;
    @Autowired PlayerService players;
    @Autowired JdbcTemplate jdbc;
    @Autowired QuestRequestCleanup cleanup;
    @Autowired AdjustableClock clock;

    @BeforeEach
    void resetClock() {
        clock.set(START);
    }

    private AuthResponse user() {
        return auth.register("qlife_" + UUID.randomUUID().toString().replace("-", ""),
                "TestPassword123!");
    }

    private String bearer(AuthResponse u) { return "Bearer " + u.getToken(); }
    private String json(Object o) throws Exception { return mapper.writeValueAsString(o); }

    private JsonNode daily(AuthResponse user) throws Exception {
        return mapper.readTree(mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(user)))
                .andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
    }

    private void seedTargets(AuthResponse user, Map<String, Integer> targets)
            throws Exception {
        jdbc.update("""
                INSERT INTO player_daily_quest_settings(player_id, active_targets)
                VALUES (?, CAST(? AS json))
                """, user.getUserId(), json(targets));
        daily(user);
    }

    private void settings(AuthResponse user, Map<String, Integer> targets) throws Exception {
        mvc.perform(put("/api/quests/daily/settings")
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("targets", targets))))
                .andExpect(status().isNoContent());
    }

    private JsonNode progress(AuthResponse user, String action, int amount, UUID requestId,
                              String lang) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("action", action);
        body.put("amount", amount);
        if (requestId != null) body.put("requestId", requestId.toString());
        return mapper.readTree(mvc.perform(post("/api/quests/daily/progress")
                        .header("Authorization", bearer(user))
                        .header("Accept-Language", lang)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    @Test
    void shouldGiveDailyAndHiddenIndependentOneTimeRewards() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 1));
        long exp = players.getPlayer(u.getUserId()).getExp();

        JsonNode first = progress(u, "pushups", 1, null, "en");
        assertTrue(first.path("completed").asBoolean());
        assertFalse(first.path("hiddenCompleted").asBoolean());
        assertEquals(1, first.path("rewardsGranted").size());
        assertEquals("DAILY", first.path("rewardsGranted").get(0).path("questType").asText());

        JsonNode second = progress(u, "pushups", 1, null, "ru");
        assertTrue(second.path("hiddenCompleted").asBoolean());
        assertEquals(1, second.path("rewardsGranted").size());
        assertEquals("HIDDEN", second.path("rewardsGranted").get(0).path("questType").asText());

        assertEquals(exp + 300, players.getPlayer(u.getUserId()).getExp());
        assertEquals(50, players.getStatProgress(u.getUserId())
                .get(StatType.STRENGTH).currentXp());
        assertEquals(25, players.getStatProgress(u.getUserId())
                .get(StatType.WILL).currentXp());
        JsonNode third = progress(u, "pushups", 1, null, "en");
        assertEquals(0, third.path("rewardsGranted").size());
        assertEquals(exp + 300, players.getPlayer(u.getUserId()).getExp());
    }

    @Test
    void editingDailyResetsOnlyDailyAndNeverRenewsClaim() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 2));
        JsonNode before = progress(u, "pushups", 2, null, "en");
        assertTrue(before.path("completed").asBoolean());
        assertTrue(daily(u).path("rewardClaimed").asBoolean());

        long exp = players.getPlayer(u.getUserId()).getExp();
        // Identical target update must be a no-op.
        settings(u, Map.of("pushups", 2));
        assertEquals(2, daily(u).path("progress").path("pushups").asInt());

        settings(u, Map.of("pushups", 1));
        JsonNode afterEdit = daily(u);
        assertFalse(afterEdit.path("completed").asBoolean());
        assertTrue(afterEdit.path("rewardClaimed").asBoolean());
        assertFalse(afterEdit.path("rewardAvailable").asBoolean());
        assertFalse(afterEdit.path("progress").has("pushups"));

        JsonNode after = progress(u, "pushups", 1, null, "en");
        assertTrue(after.path("completed").asBoolean());
        assertEquals(0, after.path("rewardsGranted").size());
        // Hidden snapshot remained 4; it has 2 + 1 progress and is not yet complete.
        assertFalse(after.path("hiddenCompleted").asBoolean());
        assertEquals(exp, players.getPlayer(u.getUserId()).getExp());
        JsonNode finalAction = progress(u, "pushups", 1, null, "en");
        assertTrue(finalAction.path("hiddenCompleted").asBoolean());
        assertEquals(200, players.getPlayer(u.getUserId()).getExp() - exp);
    }

    @Test
    void shouldNotLeakHiddenGoalsOrChangeThemWhenDailyEdits() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 2));
        JsonNode first = daily(u);
        assertFalse(first.has("hiddenTargets"));
        assertFalse(first.toString().contains("\"WILL\":25"));
        settings(u, Map.of("pushups", 1, "squats", 3));

        Long hiddenId = jdbc.queryForObject(
                "SELECT id FROM quests WHERE type = 'HIDDEN' LIMIT 1", Long.class);
        String targets = jdbc.queryForObject("""
                SELECT frozen_targets::text FROM player_quest_periods
                WHERE player_id = ? AND quest_id = ?
                ORDER BY period_sequence DESC LIMIT 1
                """, String.class, u.getUserId(), hiddenId);
        JsonNode frozen = mapper.readTree(targets);
        assertEquals(4, frozen.path("pushups").asInt());
        assertFalse(frozen.has("squats"));

        progress(u, "squats", 3, null, "en");
        assertEquals(4, mapper.readTree(jdbc.queryForObject("""
                SELECT frozen_targets::text FROM player_quest_periods
                WHERE player_id = ? AND quest_id = ?
                ORDER BY period_sequence DESC LIMIT 1
                """, String.class, u.getUserId(), hiddenId)).path("pushups").asInt());
    }

    @Test
    void replayMustBeExactAndPayloadConflictsMustBe409() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 2));
        UUID request = UUID.randomUUID();
        JsonNode first = progress(u, "pushups", 1, request, "ru");
        JsonNode second = progress(u, "pushups", 1, request, "en");
        assertEquals(first, second);
        assertEquals("Прогресс квеста обновлён", second.path("message").asText());
        assertEquals(1, daily(u).path("progress").path("pushups").asInt());

        mvc.perform(post("/api/quests/daily/progress")
                        .header("Authorization", bearer(u))
                        .header("Accept-Language", "ru")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("action", "pushups", "amount", 2,
                                "requestId", request.toString()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(
                        "Идентификатор запроса уже использован с другими данными"));
    }

    @Test
    void mustKeepTimezonePinnedAndRollOnlyAfterServerMidnight() throws Exception {
        AuthResponse u = user();
        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u))
                        .header("X-Game-Time-Zone", "Europe/Moscow"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.periodKey").value("2031-05-11"));
        long sequence = jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state WHERE player_id = ?
                """, Long.class, u.getUserId());

        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u))
                        .header("X-Game-Time-Zone", "Pacific/Honolulu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.periodKey").value("2031-05-11"));
        assertEquals(sequence, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state WHERE player_id = ?
                """, Long.class, u.getUserId()));

        clock.set(Instant.parse("2031-05-11T20:30:00Z"));
        assertEquals(sequence, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state WHERE player_id = ?
                """, Long.class, u.getUserId()));

        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u)))
                .andExpect(status().isOk());
        assertEquals(sequence, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state WHERE player_id = ?
                """, Long.class, u.getUserId()));
        clock.set(Instant.parse("2031-05-12T21:00:00Z"));
        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u)))
                .andExpect(status().isOk());
        assertEquals(sequence + 1, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state WHERE player_id = ?
                """, Long.class, u.getUserId()));
    }

    @Test
    void shouldArchivePendingWithoutApplyingItAndRejectTomorrowMode() throws Exception {
        AuthResponse u = user();
        jdbc.update("""
                INSERT INTO player_daily_quest_settings(
                    player_id, active_targets, pending_targets, pending_effective_date
                ) VALUES (?, CAST(? AS json), CAST(? AS json), ?)
                """, u.getUserId(), "{\"pushups\":2}", "{\"squats\":9}",
                java.sql.Date.valueOf("2031-05-12"));
        JsonNode today = daily(u);
        assertEquals(2, today.path("targets").path("pushups").asInt());
        assertFalse(today.path("targets").has("squats"));

        Integer archived = jdbc.queryForObject("""
                SELECT count(*) FROM legacy_daily_pending_archive WHERE player_id = ?
                """, Integer.class, u.getUserId());
        assertEquals(1, archived);
        Integer pending = jdbc.queryForObject("""
                SELECT count(*) FROM player_daily_quest_settings
                WHERE player_id = ? AND pending_targets IS NOT NULL
                """, Integer.class, u.getUserId());
        assertEquals(0, pending);

        mvc.perform(put("/api/quests/daily/settings")
                        .header("Authorization", bearer(u))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("mode", "TOMORROW",
                                "targets", Map.of("pushups", 5)))))
                .andExpect(status().isBadRequest());
        assertEquals(2, daily(u).path("targets").path("pushups").asInt());
    }

    @Test
    void cleanupMustNotDeleteRewardLedger() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 1));
        UUID request = UUID.randomUUID();
        progress(u, "pushups", 2, request, "en");
        Integer grantsBefore = jdbc.queryForObject(
                "SELECT count(*) FROM reward_grants WHERE player_id = ?",
                Integer.class, u.getUserId());
        assertEquals(2, grantsBefore);

        jdbc.update("""
                UPDATE player_quest_progress_requests
                SET created_at = ?
                WHERE player_id = ?
                """, java.sql.Timestamp.from(START.minusSeconds(91L * 86400)), u.getUserId());
        assertTrue(cleanup.cleanup() >= 1);
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?",
                Integer.class, u.getUserId()));
        assertEquals(grantsBefore, jdbc.queryForObject(
                "SELECT count(*) FROM reward_grants WHERE player_id = ?",
                Integer.class, u.getUserId()));
    }

    @Test
    void legacyHiddenMustRemainInactiveUntilNextGameDay() throws Exception {
        AuthResponse u = user();
        Long id = u.getUserId();
        Long dailyQuestId = jdbc.queryForObject(
                "SELECT id FROM quests WHERE type = 'DAILY' LIMIT 1", Long.class);
        Long hiddenQuestId = jdbc.queryForObject(
                "SELECT id FROM quests WHERE type = 'HIDDEN' LIMIT 1", Long.class);
        jdbc.update("""
                INSERT INTO player_daily_quest_settings(player_id, active_targets)
                VALUES (?, CAST(? AS json))
                """, id, json(Map.of("pushups", 2)));
        jdbc.update("""
                INSERT INTO player_quests (
                    player_id, quest_id, progress, status, last_reset_date
                ) VALUES (?, ?, CAST(? AS json), 'ACTIVE', ?)
                """, id, dailyQuestId, json(Map.of("pushups", 1)),
                java.sql.Date.valueOf("2031-05-11"));
        jdbc.update("""
                INSERT INTO player_quests (
                    player_id, quest_id, progress, status, last_reset_date
                ) VALUES (?, ?, CAST(? AS json), 'ACTIVE', ?)
                """, id, hiddenQuestId, json(Map.of()),
                java.sql.Date.valueOf("2031-05-11"));

        JsonNode imported = daily(u);
        assertEquals(1, imported.path("progress").path("pushups").asInt());
        JsonNode first = progress(u, "pushups", 1, null, "en");
        assertTrue(first.path("completed").asBoolean());
        assertFalse(first.path("hiddenCompleted").asBoolean());
        assertEquals(1, first.path("rewardsGranted").size());
        assertEquals("DAILY", first.path("rewardsGranted").get(0).path("questType").asText());

        Integer oldHiddenClaims = jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND quest_id = ? AND source = 'LEGACY_CLAIMED'
                """, Integer.class, id, hiddenQuestId);
        assertEquals(1, oldHiddenClaims);

        clock.set(Instant.parse("2031-05-12T12:00:00Z"));
        JsonNode newDay = daily(u);
        assertEquals("2031-05-12", newDay.path("periodKey").asText());
        JsonNode fresh = progress(u, "pushups", 4, null, "en");
        assertTrue(fresh.path("hiddenCompleted").asBoolean());
        assertEquals(2, fresh.path("rewardsGranted").size());
    }

    @Test
    void simultaneousIdenticalRequestIdMustRecordOneActivityAndOneGrant() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 1));
        long expBefore = players.getPlayer(u.getUserId()).getExp();
        UUID requestId = UUID.randomUUID();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<JsonNode> call = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new TimeoutException("Start signal timeout");
                }
                return progress(u, "pushups", 1, requestId, "en");
            };
            Future<JsonNode> a = executor.submit(call);
            Future<JsonNode> b = executor.submit(call);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            JsonNode first = a.get(30, TimeUnit.SECONDS);
            JsonNode second = b.get(30, TimeUnit.SECONDS);
            assertEquals(first, second);
            assertEquals(1, first.path("rewardsGranted").size());
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(expBefore + 100, players.getPlayer(u.getUserId()).getExp());
        assertEquals(1, daily(u).path("progress").path("pushups").asInt());
        assertEquals(25, players.getStatProgress(u.getUserId())
                .get(StatType.STRENGTH).currentXp());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND source = 'ISSUED'
                """, Integer.class, u.getUserId()));
    }

    @Test
    void retryAcrossMidnightMustNotOpenAnotherPeriod() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 2));
        UUID requestId = UUID.randomUUID();
        JsonNode first = progress(u, "pushups", 1, requestId, "ru");
        clock.set(Instant.parse("2031-05-12T12:00:00Z"));
        JsonNode retry = progress(u, "pushups", 1, requestId, "en");
        assertEquals(first, retry);
        assertEquals(1L, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state
                WHERE player_id = ?
                """, Long.class, u.getUserId()));
        assertEquals("2031-05-12", daily(u).path("periodKey").asText());
        assertEquals(2L, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state
                WHERE player_id = ?
                """, Long.class, u.getUserId()));
    }

    @Test
    void existingServerDayClaimMustRemainClaimedUnderEarlierClientTimezone()
            throws Exception {
        AuthResponse u = user();
        Long id = u.getUserId();
        Long dailyQuestId = jdbc.queryForObject(
                "SELECT id FROM quests WHERE type = 'DAILY' LIMIT 1", Long.class);
        clock.set(Instant.parse("2031-05-11T02:00:00Z"));
        jdbc.update("""
                INSERT INTO player_quests(
                    player_id, quest_id, progress, status, last_reset_date, completed_at
                ) VALUES (?, ?, CAST(? AS json), 'COMPLETED', ?, ?)
                """, id, dailyQuestId, json(Map.of("pushups", 20)),
                java.sql.Date.valueOf("2031-05-11"),
                java.sql.Timestamp.from(clock.instant()));

        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u))
                        .header("X-Game-Time-Zone", "Pacific/Honolulu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.periodKey").value("2031-05-10"))
                .andExpect(jsonPath("$.rewardClaimed").value(true))
                .andExpect(jsonPath("$.rewardAvailable").value(false));

        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND quest_id = ? AND source = 'LEGACY_CLAIMED'
                """, Integer.class, id, dailyQuestId));
    }

    @Test
    void springDaylightSavingShiftMustOpenExactlyOnePeriodAtEachLocalMidnight()
            throws Exception {
        AuthResponse u = user();
        clock.set(Instant.parse("2027-03-27T22:30:00Z"));
        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u))
                        .header("X-Game-Time-Zone", "Europe/Oslo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.periodKey").value("2027-03-27"));

        clock.set(Instant.parse("2027-03-27T22:59:00Z"));
        assertEquals("2027-03-27", daily(u).path("periodKey").asText());

        // Midnight in Oslo is 23:00 UTC before the DST change.
        clock.set(Instant.parse("2027-03-27T23:01:00Z"));
        assertEquals("2027-03-28", daily(u).path("periodKey").asText());
        java.time.Instant rollover = jdbc.queryForObject("""
                SELECT next_rollover_at FROM player_game_day_state
                WHERE player_id = ?
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), u.getUserId());
        // The next day is only 23 real hours long.
        assertEquals(Instant.parse("2027-03-28T22:00:00Z"), rollover);

        clock.set(Instant.parse("2027-03-28T21:59:00Z"));
        assertEquals("2027-03-28", daily(u).path("periodKey").asText());

        clock.set(Instant.parse("2027-03-28T22:01:00Z"));
        assertEquals("2027-03-29", daily(u).path("periodKey").asText());
        assertEquals(3L, jdbc.queryForObject("""
                SELECT current_period_sequence FROM player_game_day_state
                WHERE player_id = ?
                """, Long.class, u.getUserId()));
    }

    @Test
    void invalidTimeZoneMustNotCreatePeriodOrChangePlayerGoals()
            throws Exception {
        AuthResponse u = user();
        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u))
                        .header("Accept-Language", "ru")
                        .header("X-Game-Time-Zone", "Mars/Olympus"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(
                        "Некорректная игровая временная зона"));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM player_game_day_state WHERE player_id = ?
                """, Integer.class, u.getUserId()));

        mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(u))
                        .header("X-Game-Time-Zone", "Europe/Oslo"))
                .andExpect(status().isOk());
        assertEquals("Europe/Oslo", jdbc.queryForObject("""
                SELECT active_time_zone FROM player_game_day_state
                WHERE player_id = ?
                """, String.class, u.getUserId()));

        mvc.perform(post("/api/quests/daily/progress")
                        .header("Authorization", bearer(u))
                        .header("X-Game-Time-Zone", "Fake/Zone")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("action", "pushups", "amount", 1))))
                .andExpect(status().isBadRequest());
        assertFalse(daily(u).path("progress").has("pushups"));
    }

    @Test
    void oversizedProgressMustCapBothQuestsWithoutIntegerOverflow()
            throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 100000));
        JsonNode response = progress(u, "pushups", Integer.MAX_VALUE, null, "en");
        assertTrue(response.path("completed").asBoolean());
        assertTrue(response.path("hiddenCompleted").asBoolean());
        assertEquals(100000, response.path("progress").path("pushups").asInt());
        assertEquals(2, response.path("rewardsGranted").size());

        JsonNode another = progress(u, "pushups", Integer.MAX_VALUE, null, "en");
        assertEquals(0, another.path("rewardsGranted").size());
        assertEquals(100000, another.path("progress").path("pushups").asInt());
    }

    @Test
    void cleanupMustDeleteOldRequestsInBatchesButRetainRecentEntries()
            throws Exception {
        AuthResponse u = user();
        Long id = u.getUserId();
        int inserted = jdbc.update("""
                INSERT INTO player_quest_progress_requests (
                    player_id, request_id, payload_hash, period_sequence,
                    response_body, response_language, created_at
                )
                SELECT ?, md5('cleanup-' || CAST(? AS text) || '-' || g::text)::uuid,
                       repeat('a', 64), 1, '{}'::jsonb, 'en', ?
                FROM generate_series(1, 1005) g
                """, id, id,
                java.sql.Timestamp.from(START.minusSeconds(91L * 24L * 3600L)));
        assertEquals(1005, inserted);
        jdbc.update("""
                INSERT INTO player_quest_progress_requests (
                    player_id, request_id, payload_hash, period_sequence,
                    response_body, response_language, created_at
                ) VALUES (?, ?, ?, 1, '{}'::jsonb, 'en', ?)
                """, id, UUID.randomUUID(), "b".repeat(64),
                java.sql.Timestamp.from(START.minusSeconds(89L * 24L * 3600L)));

        assertEquals(1005, cleanup.cleanup());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests
                WHERE player_id = ?
                """, Integer.class, id));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants WHERE player_id = ?
                """, Integer.class, id));
    }

    private JsonNode periodState(AuthResponse user, String type) throws Exception {
        return mapper.readTree(jdbc.queryForObject("""
                SELECT jsonb_build_object('progress', p.progress, 'frozen', p.frozen_targets,
                                          'status', p.status)::text
                FROM player_quest_periods p JOIN quests q ON q.id = p.quest_id
                WHERE p.player_id = ? AND q.type = ?
                ORDER BY p.period_sequence DESC LIMIT 1
                """, String.class, user.getUserId(), type));
    }

    private int grantCount(AuthResponse user) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM reward_grants WHERE player_id = ?",
                Integer.class, user.getUserId());
    }

    @Test
    void incompleteDailyEditAndReorderedNoOpMustPreserveHiddenActivity() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 3, "squats", 2));
        long exp = players.getPlayer(u.getUserId()).getExp();

        JsonNode partial = progress(u, "pushups", 1, null, "en");
        assertFalse(partial.path("completed").asBoolean());
        assertFalse(partial.path("hiddenCompleted").asBoolean());
        assertEquals(1, partial.path("progress").path("pushups").asInt());
        assertEquals(0, partial.path("rewardsGranted").size());

        JsonNode dailyBefore = daily(u);
        JsonNode hiddenBefore = periodState(u, "HIDDEN");
        assertEquals(1, hiddenBefore.path("progress").path("pushups").asInt());
        assertEquals(6, hiddenBefore.path("frozen").path("pushups").asInt());
        assertEquals(4, hiddenBefore.path("frozen").path("squats").asInt());

        Map<String, Integer> reversed = new java.util.LinkedHashMap<>();
        reversed.put("squats", 2);
        reversed.put("pushups", 3);
        settings(u, reversed);
        assertEquals(dailyBefore, daily(u));
        assertEquals(hiddenBefore, periodState(u, "HIDDEN"));

        settings(u, Map.of("pushups", 2, "plank", 1));
        JsonNode edited = daily(u);
        assertEquals(mapper.valueToTree(Map.of("pushups", 2, "plank", 1)),
                edited.path("targets"));
        assertTrue(edited.path("progress").isEmpty());
        assertFalse(edited.path("completed").asBoolean());
        assertTrue(edited.path("rewardAvailable").asBoolean());
        assertEquals(hiddenBefore, periodState(u, "HIDDEN"));

        mvc.perform(post("/api/quests/daily/progress")
                        .header("Authorization", bearer(u))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("action", "squats", "amount", 4))))
                .andExpect(status().isBadRequest());
        assertEquals(edited, daily(u));
        assertEquals(hiddenBefore, periodState(u, "HIDDEN"));

        progress(u, "plank", 1, null, "en");
        assertEquals(hiddenBefore, periodState(u, "HIDDEN"));
        assertEquals(exp, players.getPlayer(u.getUserId()).getExp());
        assertEquals(0, grantCount(u));

        JsonNode finished = progress(u, "pushups", 2, null, "en");
        assertTrue(finished.path("completed").asBoolean());
        assertFalse(finished.path("hiddenCompleted").asBoolean());
        assertEquals(1, finished.path("rewardsGranted").size());
        assertEquals(3, periodState(u, "HIDDEN").path("progress").path("pushups").asInt());
        assertEquals(exp + 100, players.getPlayer(u.getUserId()).getExp());
    }

    @Test
    void bothClaimsSurviveFurtherEditsAndNewDayAllowsBothRewards() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 2));
        long exp = players.getPlayer(u.getUserId()).getExp();
        int strength = players.getPlayer(u.getUserId()).getStats().getStrength();

        assertEquals(1, progress(u, "pushups", 2, null, "en").path("rewardsGranted").size());
        assertEquals(1, progress(u, "pushups", 2, null, "en").path("rewardsGranted").size());
        JsonNode completedHidden = periodState(u, "HIDDEN");
        assertEquals("COMPLETED", completedHidden.path("status").asText());
        assertEquals(4, completedHidden.path("progress").path("pushups").asInt());
        assertEquals(2, grantCount(u));

        mvc.perform(put("/api/quests/daily/settings")
                        .header("Authorization", bearer(u))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("mode", "NOW", "targets", Map.of("pushups", 3)))))
                .andExpect(status().isNoContent());
        JsonNode edited = daily(u);
        assertEquals(3, edited.path("targets").path("pushups").asInt());
        assertFalse(edited.path("completed").asBoolean());
        assertTrue(edited.path("rewardClaimed").asBoolean());
        assertEquals(completedHidden, periodState(u, "HIDDEN"));
        JsonNode repeated = progress(u, "pushups", 6, null, "en");
        assertTrue(repeated.path("completed").asBoolean());
        assertFalse(repeated.path("hiddenCompleted").asBoolean());
        assertEquals(3, repeated.path("progress").path("pushups").asInt());
        assertEquals(0, repeated.path("rewardsGranted").size());
        assertEquals(2, grantCount(u));
        assertEquals(exp + 300, players.getPlayer(u.getUserId()).getExp());

        clock.set(Instant.parse("2031-05-12T12:00:00Z"));
        JsonNode next = daily(u);
        assertEquals("2031-05-12", next.path("periodKey").asText());
        assertEquals(3, next.path("targets").path("pushups").asInt());
        assertTrue(next.path("progress").isEmpty());
        assertFalse(next.path("completed").asBoolean());
        assertFalse(next.path("rewardClaimed").asBoolean());
        assertTrue(next.path("rewardAvailable").asBoolean());
        JsonNode freshHidden = periodState(u, "HIDDEN");
        assertEquals("ACTIVE", freshHidden.path("status").asText());
        assertTrue(freshHidden.path("progress").isEmpty());
        assertEquals(6, freshHidden.path("frozen").path("pushups").asInt());

        JsonNode dailyGrant = progress(u, "pushups", 3, null, "en");
        assertEquals("DAILY", dailyGrant.path("rewardsGranted").get(0).path("questType").asText());
        assertFalse(dailyGrant.path("hiddenCompleted").asBoolean());
        JsonNode hiddenGrant = progress(u, "pushups", 3, null, "en");
        assertEquals("HIDDEN", hiddenGrant.path("rewardsGranted").get(0).path("questType").asText());
        assertTrue(hiddenGrant.path("hiddenCompleted").asBoolean());
        assertEquals(0, progress(u, "pushups", 6, null, "en").path("rewardsGranted").size());
        assertEquals(4, grantCount(u));
        assertEquals(exp + 600, players.getPlayer(u.getUserId()).getExp());
        assertEquals(strength + 1, players.getPlayer(u.getUserId()).getStats().getStrength());
        for (StatType stat : StatType.values()) {
            assertEquals(stat == StatType.WILL ? 50 : 0,
                    players.getStatProgress(u.getUserId()).get(stat).currentXp(), stat.name());
        }
    }

    @Test
    void firstSettingsOperationMustFreezePreEditTargets() throws Exception {
        AuthResponse u = user();
        // No GET or progress before the first settings edit.
        jdbc.update("""
                INSERT INTO player_daily_quest_settings(player_id, active_targets)
                VALUES (?, CAST(? AS json))
                """, u.getUserId(), json(Map.of("pushups", 4)));
        settings(u, Map.of("pushups", 1));
        assertEquals(1, daily(u).path("targets").path("pushups").asInt());
        assertEquals(8, periodState(u, "HIDDEN").path("frozen").path("pushups").asInt());
        JsonNode response = progress(u, "pushups", 2, null, "en");
        assertTrue(response.path("completed").asBoolean());
        assertFalse(response.path("hiddenCompleted").asBoolean());
        assertEquals(1, response.path("rewardsGranted").size());
        assertEquals(2, periodState(u, "HIDDEN").path("progress").path("pushups").asInt());
    }

    @Test
    void invalidSettingsAndProgressMustLeaveStateAndRewardsUnchanged() throws Exception {
        AuthResponse u = user();
        seedTargets(u, Map.of("pushups", 3));
        progress(u, "pushups", 1, null, "en");
        JsonNode before = daily(u);
        JsonNode hiddenBefore = periodState(u, "HIDDEN");
        long exp = players.getPlayer(u.getUserId()).getExp();

        for (Map<String, Integer> targets : java.util.List.of(
                Map.<String, Integer>of(), Map.of("pushups", 0), Map.of("pushups", -1),
                Map.of("pushups", 100001), Map.of(" ", 1))) {
            mvc.perform(put("/api/quests/daily/settings")
                            .header("Authorization", bearer(u))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("targets", targets))))
                    .andExpect(status().isBadRequest());
        }
        for (Map<String, Object> body : java.util.List.of(
                Map.<String, Object>of("action", "unknown", "amount", 1),
                Map.<String, Object>of("action", "pushups", "amount", 0),
                Map.<String, Object>of("action", "pushups", "amount", -1))) {
            Map<String, Object> request = new java.util.HashMap<>(body);
            request.put("requestId", UUID.randomUUID().toString());
            mvc.perform(post("/api/quests/daily/progress")
                            .header("Authorization", bearer(u))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(request)))
                    .andExpect(status().isBadRequest());
        }

        assertEquals(before, daily(u));
        assertEquals(hiddenBefore, periodState(u, "HIDDEN"));
        assertEquals(exp, players.getPlayer(u.getUserId()).getExp());
        assertEquals(0, grantCount(u));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?",
                Integer.class, u.getUserId()));
        for (StatType stat : StatType.values()) {
            assertEquals(0, players.getStatProgress(u.getUserId()).get(stat).currentXp(), stat.name());
        }
    }

    @Test
    void oldPendingDueOrFutureMustBeArchivedVerbatimAndNeverActivated() throws Exception {
        for (String date : java.util.List.of("2031-05-10", "2031-05-12")) {
            clock.set(START);
            AuthResponse u = user();
            jdbc.update("""
                    INSERT INTO player_daily_quest_settings(
                        player_id, active_targets, pending_targets, pending_effective_date
                    ) VALUES (?, CAST(? AS json), CAST(? AS json), ?)
                    """, u.getUserId(), json(Map.of("pushups", 2)), json(Map.of("squats", 9)),
                    java.sql.Date.valueOf(date));

            assertEquals(2, daily(u).path("targets").path("pushups").asInt());
            assertEquals(mapper.valueToTree(Map.of("squats", 9)), mapper.readTree(jdbc.queryForObject("""
                    SELECT pending_targets::text FROM legacy_daily_pending_archive WHERE player_id = ?
                    """, String.class, u.getUserId())));
            assertEquals(java.sql.Date.valueOf(date), jdbc.queryForObject("""
                    SELECT pending_effective_date FROM legacy_daily_pending_archive WHERE player_id = ?
                    """, java.sql.Date.class, u.getUserId()));
            for (int attempt = 0; attempt < 2; attempt++) {
                mvc.perform(put("/api/quests/daily/settings")
                                .header("Authorization", bearer(u))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json(Map.of("mode", "TOMORROW",
                                        "targets", Map.of("pushups", 10 + attempt)))))
                        .andExpect(status().isBadRequest());
            }
            assertEquals(0, jdbc.queryForObject("""
                    SELECT count(*) FROM player_daily_quest_settings
                    WHERE player_id = ? AND (pending_targets IS NOT NULL OR pending_effective_date IS NOT NULL)
                    """, Integer.class, u.getUserId()));
            clock.set(Instant.parse("2031-05-13T12:00:00Z"));
            assertEquals(mapper.valueToTree(Map.of("pushups", 2)), daily(u).path("targets"));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM legacy_daily_pending_archive WHERE player_id = ?",
                    Integer.class, u.getUserId()));
        }
    }
}
