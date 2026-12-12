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
import org.springframework.boot.test.mock.mockito.SpyBean;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class RepeatableQuestIntegrationTest {
    private static final Instant START = Instant.parse("2031-05-11T10:00:00Z");

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        AdjustableClock repeatableAdjustableClock() {
            return new AdjustableClock();
        }
    }

    static class AdjustableClock extends Clock {
        private volatile Instant now = START;
        void set(Instant value) { now = value; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now; }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthService auth;
    @Autowired PlayerService players;
    @Autowired JdbcTemplate jdbc;
    @Autowired QuestRequestCleanup cleanup;
    @Autowired AdjustableClock clock;

    @SpyBean
    private PlayerService playerServiceSpy;

    @BeforeEach
    void resetClock() {
        clock.set(START);
    }

    private AuthResponse user() {
        return auth.register("repeatable_" + UUID.randomUUID().toString().replace("-", ""),
                "TestPassword123!");
    }

    private String bearer(AuthResponse user) {
        return "Bearer " + user.getToken();
    }

    private String json(Object value) throws Exception {
        return mapper.writeValueAsString(value);
    }

    private long questId(AuthResponse user) throws Exception {
        JsonNode quests = getQuests(user, "en");
        assertTrue(quests.size() >= 1);
        return quests.get(0).path("id").asLong();
    }

    private JsonNode getQuests(AuthResponse user, String language) throws Exception {
        String body = mvc.perform(get("/api/quests/repeatable")
                        .header("Authorization", bearer(user))
                        .header("Accept-Language", language))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body);
    }

    private String postRaw(AuthResponse user, long questId, int amount, UUID requestId)
            throws Exception {
        return mvc.perform(post("/api/quests/repeatable/{questId}/progress", questId)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", amount, "requestId", requestId.toString()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private JsonNode add(AuthResponse user, long questId, int amount) throws Exception {
        return mapper.readTree(postRaw(user, questId, amount, UUID.randomUUID()));
    }

    @Test
    void newPlayerMustSeeGlobalPushUpsWithZeroProgressAndRussianText() throws Exception {
        AuthResponse user = user();
        JsonNode quests = getQuests(user, "ru");

        assertEquals(1, quests.size());
        JsonNode quest = quests.get(0);
        assertEquals("REPEATABLE", quest.path("type").asText());
        assertEquals("Push-ups", jdbc.queryForObject(
                "SELECT title FROM quests WHERE id = ?", String.class, quest.path("id").asLong()));
        assertEquals("Отжимания", quest.path("title").asText());
        assertEquals("Записывай выполненные отжимания", quest.path("description").asText());
        assertEquals("pushups", quest.path("action").asText());
        assertEquals(0, quest.path("totalProgress").asLong());
        assertEquals(10, quest.path("rewardThreshold").asInt());
        assertEquals(0, quest.path("progressInCurrentCycle").asLong());
        assertEquals(10, quest.path("remainingToNextReward").asLong());
        assertEquals(0, quest.path("milestonesGranted").asLong());
        assertEquals(10, quest.path("expPerReward").asInt());
        assertEquals(3, quest.path("statXpPerReward").path("STRENGTH").asInt());
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM player_repeatable_quest_progress WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }

    @Test
    void sevenThenThreeMustGrantOnlyWhenThresholdIsReached() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        long initialExp = players.getPlayer(user.getUserId()).getExp();

        JsonNode partial = add(user, id, 7);
        assertEquals(7, partial.path("totalProgress").asLong());
        assertEquals(0, partial.path("rewardsGranted").size());
        assertEquals(0, getQuests(user, "en").get(0).path("milestonesGranted").asLong());

        JsonNode completed = add(user, id, 3);
        assertEquals(10, completed.path("totalProgress").asLong());
        assertEquals(0, completed.path("progressInCurrentCycle").asLong());
        assertEquals(10, completed.path("remainingToNextReward").asLong());
        assertEquals(1, completed.path("rewardsGranted").size());
        assertEquals(1, completed.path("rewardsGranted").get(0).path("milestone").asLong());
        assertEquals(initialExp + 10, players.getPlayer(user.getUserId()).getExp());
    }

    @Test
    void shouldCarryRemainderAndGrantExactlyOneNewMilestoneAtThirtySevenPlusEight()
            throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        long initialExp = players.getPlayer(user.getUserId()).getExp();

        add(user, id, 10);
        add(user, id, 10);
        add(user, id, 10);
        add(user, id, 7);

        JsonNode before = getQuests(user, "en").get(0);
        assertEquals(37, before.path("totalProgress").asLong());
        assertEquals(7, before.path("progressInCurrentCycle").asLong());
        assertEquals(3, before.path("milestonesGranted").asLong());

        JsonNode response = add(user, id, 8);
        assertEquals(id, response.path("questId").asLong());
        assertEquals(45, response.path("totalProgress").asLong());
        assertEquals(5, response.path("progressInCurrentCycle").asLong());
        assertEquals(5, response.path("remainingToNextReward").asLong());
        assertEquals(1, response.path("rewardsGranted").size());
        assertEquals(4, response.path("rewardsGranted").get(0).path("milestone").asLong());
        assertEquals(10, response.path("rewardsGranted").get(0).path("expGranted").asInt());
        assertEquals(3, response.path("rewardsGranted").get(0)
                .path("statXpGranted").path("STRENGTH").asInt());

        JsonNode after = getQuests(user, "en").get(0);
        assertEquals(45, after.path("totalProgress").asLong());
        assertEquals(4, after.path("milestonesGranted").asLong());
        assertEquals(initialExp + 40, players.getPlayer(user.getUserId()).getExp());
        assertEquals(12, players.getStatProgress(user.getUserId())
                .get(StatType.STRENGTH).currentXp());

        JsonNode fifth = add(user, id, 5);
        assertEquals(50, fifth.path("totalProgress").asLong());
        assertEquals(0, fifth.path("progressInCurrentCycle").asLong());
        assertEquals(10, fifth.path("remainingToNextReward").asLong());
        assertEquals(1, fifth.path("rewardsGranted").size());
        assertEquals(5, fifth.path("rewardsGranted").get(0).path("milestone").asLong());
        assertEquals(5, getQuests(user, "en").get(0).path("milestonesGranted").asLong());
        assertEquals(initialExp + 50, players.getPlayer(user.getUserId()).getExp());
        assertEquals(15, players.getStatProgress(user.getUserId())
                .get(StatType.STRENGTH).currentXp());
    }

    @Test
    void twentyFiveRepetitionsMustGrantThreeRewardsAndCarryFive() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        long initialExp = players.getPlayer(user.getUserId()).getExp();

        JsonNode response = add(user, id, 25);
        assertEquals(25, response.path("totalProgress").asLong());
        assertEquals(5, response.path("progressInCurrentCycle").asLong());
        assertEquals(5, response.path("remainingToNextReward").asLong());
        assertEquals(3, response.path("rewardsGranted").size());
        assertEquals(1, response.path("rewardsGranted").get(0).path("milestone").asLong());
        assertEquals(2, response.path("rewardsGranted").get(1).path("milestone").asLong());
        assertEquals(3, response.path("rewardsGranted").get(2).path("milestone").asLong());
        assertEquals(3, getQuests(user, "en").get(0).path("milestonesGranted").asLong());
        assertEquals(initialExp + 30, players.getPlayer(user.getUserId()).getExp());
        assertEquals(9, players.getStatProgress(user.getUserId())
                .get(StatType.STRENGTH).currentXp());
    }

    @Test
    void sameRequestMustReplayOriginalResponseAndDifferentPayloadMustConflict() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        UUID requestId = UUID.randomUUID();

        String first = postRaw(user, id, 10, requestId);
        String retry = postRaw(user, id, 10, requestId);
        assertEquals(first, retry);

        mvc.perform(post("/api/quests/repeatable/{questId}/progress", id)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", 9, "requestId", requestId.toString()))))
                .andExpect(status().isConflict());

        assertEquals(10, getQuests(user, "en").get(0).path("totalProgress").asLong());
        assertEquals(1, getQuests(user, "en").get(0).path("milestonesGranted").asLong());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests
                WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }

    @Test
    void mustRejectMissingRequestIdInvalidAmountsAndNonRepeatableQuest() throws Exception {
        AuthResponse user = user();
        long id = questId(user);

        mvc.perform(post("/api/quests/repeatable/{questId}/progress", id)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", 1))))
                .andExpect(status().isBadRequest());

        for (int amount : new int[]{0, -1, 1001}) {
            mvc.perform(post("/api/quests/repeatable/{questId}/progress", id)
                            .header("Authorization", bearer(user))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("amount", amount,
                                    "requestId", UUID.randomUUID().toString()))))
                    .andExpect(status().isBadRequest());
        }

        Long dailyId = jdbc.queryForObject(
                "SELECT id FROM quests WHERE type = 'DAILY' LIMIT 1", Long.class);
        mvc.perform(post("/api/quests/repeatable/{questId}/progress", dailyId)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", 1,
                                "requestId", UUID.randomUUID().toString()))))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/quests/repeatable/{questId}/progress", 999999L)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", 1,
                                "requestId", UUID.randomUUID().toString()))))
                .andExpect(status().isNotFound());

        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM player_repeatable_quest_progress WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }

    @Test
    void concurrentDifferentRequestsMustNotLoseProgressOrDuplicateMilestone() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        long initialExp = players.getPlayer(user.getUserId()).getExp();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<String> task = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new TimeoutException("Start signal timed out");
                }
                return postRaw(user, id, 5, UUID.randomUUID());
            };
            Future<String> first = executor.submit(task);
            Future<String> second = executor.submit(task);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        JsonNode quest = getQuests(user, "en").get(0);
        assertEquals(10, quest.path("totalProgress").asLong());
        assertEquals(1, quest.path("milestonesGranted").asLong());
        assertEquals(initialExp + 10, players.getPlayer(user.getUserId()).getExp());
        assertEquals(3, players.getStatProgress(user.getUserId())
                .get(StatType.STRENGTH).currentXp());
        assertEquals(2, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }

    @Test
    void parallelDuplicateRequestIdMustOnlyApplyProgressOnce() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        UUID requestId = UUID.randomUUID();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<String> task = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new TimeoutException("Start signal timed out");
                }
                return postRaw(user, id, 5, requestId);
            };
            Future<String> first = executor.submit(task);
            Future<String> second = executor.submit(task);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        JsonNode quest = getQuests(user, "en").get(0);
        assertEquals(5, quest.path("totalProgress").asLong());
        assertEquals(0, quest.path("milestonesGranted").asLong());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }

    @Test
    void statXpFailureMustRollbackProgressLedgerExpAndRequest() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        long initialExp = players.getPlayer(user.getUserId()).getExp();

        doThrow(new IllegalStateException("Simulated Repeatable Stat XP failure"))
                .when(playerServiceSpy).addStatXp(
                        eq(user.getUserId()), eq(StatType.STRENGTH), eq(3));

        UUID requestId = UUID.randomUUID();
        Exception failure = assertThrows(Exception.class, () -> mvc.perform(
                post("/api/quests/repeatable/{questId}/progress", id)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", 10, "requestId", requestId.toString())))
        ));
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertEquals("Simulated Repeatable Stat XP failure", cause.getMessage());

        assertEquals(initialExp, players.getPlayer(user.getUserId()).getExp());
        assertEquals(0, players.getStatProgress(user.getUserId())
                .get(StatType.STRENGTH).currentXp());
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM player_repeatable_quest_progress WHERE player_id = ?
                """, Integer.class, user.getUserId()));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants WHERE player_id = ?
                """, Integer.class, user.getUserId()));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }

    @Test
    void repeatableRequestMustSurviveCleanupAndDailyGameDayRollover() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        UUID requestId = UUID.randomUUID();
        String original = postRaw(user, id, 10, requestId);

        clock.set(START.plusSeconds(21L * 3600L));
        JsonNode daily = mapper.readTree(mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer(user))
                        .header("X-Game-Time-Zone", "UTC"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals("2031-05-12", daily.path("periodKey").asText());

        jdbc.update("""
                UPDATE player_quest_progress_requests SET created_at = ?
                WHERE player_id = ? AND request_id = ?
                """, java.sql.Timestamp.from(START.minusSeconds(91L * 86400L)),
                user.getUserId(), requestId);

        assertEquals(0, cleanup.cleanup());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests
                WHERE player_id = ? AND request_id = ? AND period_sequence IS NULL
                """, Integer.class, user.getUserId(), requestId));
        assertEquals(original, postRaw(user, id, 10, requestId));
        assertEquals(10, getQuests(user, "en").get(0).path("totalProgress").asLong());
        assertEquals(1, getQuests(user, "en").get(0).path("milestonesGranted").asLong());
    }
 
    @Test
    void repeatableProgressMustBeIndependentBetweenPlayers() throws Exception {
        AuthResponse first = user();
        AuthResponse second = user();
        long id = questId(first);

        add(first, id, 10);

        JsonNode firstQuest = getQuests(first, "en").get(0);
        JsonNode secondQuest = getQuests(second, "en").get(0);
        assertEquals(10, firstQuest.path("totalProgress").asLong());
        assertEquals(1, firstQuest.path("milestonesGranted").asLong());
        assertEquals(0, secondQuest.path("totalProgress").asLong());
        assertEquals(0, secondQuest.path("milestonesGranted").asLong());
    }

    @Test
    void requestPayloadHashMustIncludeQuestId() throws Exception {
        AuthResponse user = user();
        long pushUpsId = questId(user);
        UUID requestId = UUID.randomUUID();
        postRaw(user, pushUpsId, 1, requestId);

        long squatsId = jdbc.queryForObject("""
                INSERT INTO quests (
                    owner_id, type, title, description, targets,
                    exp_reward, stat_xp_rewards, reset_interval
                ) VALUES (
                    NULL, 'REPEATABLE', 'Squats', 'Log your squats',
                    '{"squats":20}'::json, 5, '{"STRENGTH":1}'::json, 'NONE'
                )
                RETURNING id
                """, Long.class);
        try {
            mvc.perform(post("/api/quests/repeatable/{questId}/progress", squatsId)
                            .header("Authorization", bearer(user))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("amount", 1, "requestId", requestId.toString()))))
                    .andExpect(status().isConflict());
            assertEquals(0, jdbc.queryForObject("""
                    SELECT count(*) FROM player_repeatable_quest_progress
                    WHERE player_id = ? AND quest_id = ?
                    """, Integer.class, user.getUserId(), squatsId));
        } finally {
            jdbc.update("DELETE FROM quests WHERE id = ?", squatsId);
        }
    }

    @Test
    void bigintOverflowMustNotChangeProgressOrCreateRewardOrRequest() throws Exception {
        AuthResponse user = user();
        long id = questId(user);
        jdbc.update("""
                INSERT INTO player_repeatable_quest_progress(player_id, quest_id, total_progress)
                VALUES (?, ?, ?)
                """, user.getUserId(), id, Long.MAX_VALUE);

        mvc.perform(post("/api/quests/repeatable/{questId}/progress", id)
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amount", 1,
                                "requestId", UUID.randomUUID().toString()))))
                .andExpect(status().isConflict());

        assertEquals(Long.MAX_VALUE, jdbc.queryForObject("""
                SELECT total_progress FROM player_repeatable_quest_progress
                WHERE player_id = ? AND quest_id = ?
                """, Long.class, user.getUserId(), id));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants WHERE player_id = ?
                """, Integer.class, user.getUserId()));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?
                """, Integer.class, user.getUserId()));
    }
}
