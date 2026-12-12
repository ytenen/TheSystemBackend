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
        return alreadyGranted(playerId, questId, scope, "COMPLETION");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean alreadyGranted(Long playerId, Long questId, String scope, String rewardKind) {
        Integer total = jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND quest_id = ? AND scope_key = ?
                  AND reward_kind = ?
                """, Integer.class, playerId, questId, scope, rewardKind);
        return total != null && total > 0;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long countGranted(Long playerId, Long questId, String rewardKind) {
        Long total = jdbc.queryForObject("""
                SELECT count(*) FROM reward_grants
                WHERE player_id = ? AND quest_id = ? AND reward_kind = ?
                """, Long.class, playerId, questId, rewardKind);
        return total == null ? 0L : total;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean grant(Long playerId, QuestEntity quest, Long questPeriodId, String scope) {
        return grant(playerId, quest, questPeriodId, scope, "COMPLETION");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean grant(Long playerId, QuestEntity quest, Long questPeriodId,
                         String scope, String rewardKind) {
        if (rewardKind == null || rewardKind.isBlank()) {
            throw new IllegalArgumentException("Reward kind is required");
        }
        Map<String, Integer> statXp = quest.getStatXpRewards() == null
                ? Map.of() : Map.copyOf(quest.getStatXpRewards());
        int exp = quest.getExpReward();

        Long inserted = jdbc.query("""
                INSERT INTO reward_grants (
                    player_id, quest_id, quest_period_id, scope_key,
                    reward_kind, exp_granted, stat_xp_granted, source
                ) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), 'ISSUED')
                ON CONFLICT (player_id, quest_id, scope_key, reward_kind) DO NOTHING
                RETURNING id
                """, rs -> rs.next() ? rs.getLong(1) : null,
                playerId, quest.getId(), questPeriodId, scope, rewardKind, exp, json(statXp));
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
