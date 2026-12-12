package org.smorodin.infrastructure.web.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.smorodin.core.model.enums.StatType;
import org.smorodin.core.service.PlayerService;
import org.smorodin.infrastructure.auth.AuthService;
import org.smorodin.infrastructure.web.dto.AuthResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
class StatXpRewardRollbackIntegrationTest {

    @Autowired private AuthService authService;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @SpyBean
    private PlayerService playerService;

    @Test
    void shouldRollbackQuestAndExpIfStatXpGrantFails() throws Exception {
        AuthResponse user = authService.register(
                "stat_rollback_" + UUID.randomUUID().toString().replace("-", ""),
                "TestPassword123!"
        );
        Long id = user.getUserId();
        // Do not open the period before the failing transaction.
        jdbc.update("""
                INSERT INTO player_daily_quest_settings(player_id, active_targets)
                VALUES (?, CAST(? AS json))
                """, id, mapper.writeValueAsString(Map.of("pushups", 1)));
        long startingExp = playerService.getPlayer(id).getExp();
        int startingStrength = playerService.getPlayer(id).getStats().getStrength();

        // General EXP has been granted first when stat XP fails; both must roll back.
        doThrow(new IllegalStateException("Simulated stat XP persistence failure"))
                .when(playerService).addStatXp(eq(id), eq(StatType.STRENGTH), eq(25));

        UUID requestId = UUID.randomUUID();
        String body = mapper.writeValueAsString(Map.of("action", "pushups", "amount", 1,
                "requestId", requestId.toString()));
        Exception failure = assertThrows(Exception.class, () -> mvc.perform(
                post("/api/quests/daily/progress")
                        .header("Authorization", "Bearer " + user.getToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        ));

        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertEquals("Simulated stat XP persistence failure", cause.getMessage());
        assertEquals(startingExp, playerService.getPlayer(id).getExp());
        assertEquals(startingStrength, playerService.getPlayer(id).getStats().getStrength());
        for (StatType stat : StatType.values()) {
            assertEquals(0, playerService.getStatProgress(id).get(stat).currentXp(), stat.name());
        }

        // The ledger row AND period changes created in this transaction must roll back.
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM reward_grants WHERE player_id = ?",
                Integer.class, id));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM player_quest_periods WHERE player_id = ?",
                Integer.class, id));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM player_game_day_state WHERE player_id = ?",
                Integer.class, id));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM player_quest_progress_requests WHERE player_id = ?",
                Integer.class, id));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM player_quests WHERE player_id = ?",
                Integer.class, id));
    }
}
