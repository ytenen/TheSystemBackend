package org.smorodin.core.service;

import org.smorodin.core.model.enums.StatType;
import org.smorodin.infrastructure.persistence.quest.QuestEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * A grant record and every Player EXP/Stat XP mutation share one transaction.
 * Caller owns the player's pessimistic row lock.
 */
@Service
public class RewardLedgerService {
    private final JdbcTemplate jdbc;
    private final RewardService rewards;

    public RewardLedgerService(JdbcTemplate jdbc, RewardService rewards) {
        this.jdbc = jdbc;
        this.rewards = rewards;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean alreadyGranted(Long playerId, Long questId, String scope) {
        Integer total = jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND quest_id = ? AND scope_key = ?
                  AND reward_kind = 'COMPLETION'
                """, Integer.class, playerId, questId, scope);
        return total != null && total > 0;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean grant(Long playerId, QuestEntity quest, Long questPeriodId, String scope) {
        Map<String, Integer> statXp = quest.getStatXpRewards() == null
                ? Map.of() : Map.copyOf(quest.getStatXpRewards());
        int exp = quest.getExpReward();

        Integer inserted = jdbc.query("""
                INSERT INTO reward_grants (
                    player_id, quest_id, quest_period_id, scope_key,
                    reward_kind, exp_granted, stat_xp_granted, source
                ) VALUES (?, ?, ?, ?, 'COMPLETION', ?, CAST(? AS jsonb), 'ISSUED')
                ON CONFLICT (player_id, quest_id, scope_key, reward_kind) DO NOTHING
                RETURNING id
                """, rs -> rs.next() ? rs.getInt(1) : null,
                playerId, quest.getId(), questPeriodId, scope, exp, json(statXp));
        if (inserted == null) {
            return false;
        }
        if (exp > 0) {
            rewards.addExp(playerId, exp);
        }
        for (Map.Entry<String, Integer> reward : statXp.entrySet()) {
            rewards.addStatXp(playerId, StatType.valueOf(reward.getKey()), reward.getValue());
        }
        return true;
    }

    private String json(Map<String, Integer> values) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid reward configuration", e);
        }
    }
}
