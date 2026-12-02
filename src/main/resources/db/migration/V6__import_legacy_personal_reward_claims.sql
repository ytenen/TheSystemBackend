-- Completion of a legacy Personal Quest already issued its reward.
-- Import only a fact of having claimed it; never award EXP/Stat XP again.
-- Actual historical amounts are unknown and intentionally remain NULL.
INSERT INTO reward_grants (
    player_id, quest_id, quest_period_id, scope_key, reward_kind, source
)
SELECT DISTINCT
    pq.player_id, pq.quest_id, NULL::BIGINT,
    'INSTANCE:' || pq.id, 'COMPLETION', 'LEGACY_CLAIMED'
FROM player_quests pq
JOIN quests q ON q.id = pq.quest_id
JOIN players p ON p.id = pq.player_id
WHERE q.type = 'PERSONAL' AND pq.status = 'COMPLETED'
ON CONFLICT (player_id, quest_id, scope_key, reward_kind) DO NOTHING;
