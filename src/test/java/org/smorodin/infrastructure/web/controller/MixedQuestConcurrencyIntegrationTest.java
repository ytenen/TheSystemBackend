package org.smorodin.infrastructure.web.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.smorodin.core.model.enums.StatType;
import org.smorodin.core.service.PlayerService;
import org.smorodin.infrastructure.auth.AuthService;
import org.smorodin.infrastructure.web.dto.AuthResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class MixedQuestConcurrencyIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthService auth;
    @Autowired PlayerService players;
    @Autowired JdbcTemplate jdbc;

    @Test
    void concurrentPersonalAndDailyCompletionMustBothGrantExactlyOnce()
            throws Exception {
        AuthResponse user = auth.register(
                "mixed_quest_" + UUID.randomUUID().toString().replace("-", ""),
                "TestPassword123!");
        long playerId = user.getUserId();
        String bearer = "Bearer " + user.getToken();

        MvcResult created = mvc.perform(post("/api/quests/personal")
                        .header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "title", "Concurrent personal goal",
                                "targets", Map.of("lessons", 1)))))
                .andExpect(status().isCreated())
                .andReturn();
        long personalId = mapper.readTree(created.getResponse()
                .getContentAsString()).path("id").asLong();

        // On this first daily edit the Hidden goals are frozen from the
        // previously active defaults; completing one pushup only grants Daily.
        mvc.perform(put("/api/quests/daily/settings")
                        .header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "targets", Map.of("pushups", 1)))))
                .andExpect(status().isNoContent());

        long startingExp = players.getPlayer(playerId).getExp();
        int startingStrengthXp = players.getStatProgress(playerId)
                .get(StatType.STRENGTH).currentXp();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Integer> daily = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new TimeoutException("Timed out waiting for other request");
                }
                return mvc.perform(post("/api/quests/daily/progress")
                                .header("Authorization", bearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"action\":\"pushups\",\"amount\":1}"))
                        .andReturn().getResponse().getStatus();
            };
            Callable<Integer> personal = () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new TimeoutException("Timed out waiting for other request");
                }
                return mvc.perform(post("/api/quests/personal/{id}/progress", personalId)
                                .header("Authorization", bearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"action\":\"lessons\",\"amount\":1}"))
                        .andReturn().getResponse().getStatus();
            };

            Future<Integer> dailyFuture = executor.submit(daily);
            Future<Integer> personalFuture = executor.submit(personal);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(200, dailyFuture.get(30, TimeUnit.SECONDS));
            assertEquals(200, personalFuture.get(30, TimeUnit.SECONDS));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(startingExp + 200, players.getPlayer(playerId).getExp());
        assertEquals(startingStrengthXp + 25, players.getStatProgress(playerId)
                .get(StatType.STRENGTH).currentXp());

        assertEquals(2, jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND source = 'ISSUED'
                """, Integer.class, playerId));

        JsonNode dailyAfter = mapper.readTree(mvc.perform(get("/api/quests/daily")
                        .header("Authorization", bearer))
                .andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
        assertTrue(dailyAfter.path("completed").asBoolean());
        assertTrue(dailyAfter.path("rewardClaimed").asBoolean());

        mvc.perform(post("/api/quests/personal/{id}/progress", personalId)
                        .header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"lessons\",\"amount\":1}"))
                .andExpect(status().isConflict());

        JsonNode repeatedDaily = mapper.readTree(mvc.perform(
                        post("/api/quests/daily/progress")
                                .header("Authorization", bearer)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"action\":\"pushups\",\"amount\":1}"))
                .andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
        assertEquals(0, repeatedDaily.path("rewardsGranted").size());
        assertEquals(startingExp + 200, players.getPlayer(playerId).getExp());
    }
}
