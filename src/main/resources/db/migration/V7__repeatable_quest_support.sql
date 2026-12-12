-- Repeatable quests are permanent per-player counters with milestone rewards.
-- Existing Daily/Hidden/Personal data and historical reward rows are not rewritten.

ALTER TABLE quests
    DROP CONSTRAINT quests_type_check;

ALTER TABLE quests
    ADD CONSTRAINT quests_type_check CHECK (type IN (
        'DAILY', 'WEEKLY', 'MAIN', 'EVENT', 'HIDDEN', 'PERSONAL', 'REPEATABLE'
    ));

-- Daily/Hidden requests retain a positive period sequence. REPEATABLE requests
-- use NULL and are retained permanently by QuestRequestCleanup.
ALTER TABLE player_quest_progress_requests
    DROP CONSTRAINT player_quest_progress_requests_period_sequence_check;

ALTER TABLE player_quest_progress_requests
    ALTER COLUMN period_sequence DROP NOT NULL;

ALTER TABLE player_quest_progress_requests
    ADD CONSTRAINT chk_progress_request_period_sequence
    CHECK (period_sequence IS NULL OR period_sequence > 0);

CREATE TABLE player_repeatable_quest_progress (
    player_id BIGINT NOT NULL,
    quest_id BIGINT NOT NULL,
    total_progress BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_player_repeatable_quest_progress
        PRIMARY KEY (player_id, quest_id),
    CONSTRAINT fk_repeatable_progress_player
        FOREIGN KEY (player_id) REFERENCES players(id) ON DELETE CASCADE,
    CONSTRAINT fk_repeatable_progress_quest
        FOREIGN KEY (quest_id) REFERENCES quests(id) ON DELETE RESTRICT,
    CONSTRAINT chk_repeatable_total_progress CHECK (total_progress >= 0)
);

CREATE INDEX idx_repeatable_progress_quest
    ON player_repeatable_quest_progress(quest_id);

-- Once a player starts a Repeatable quest, its action/threshold and rewards
-- are immutable. A changed mechanic must use a new template.
CREATE FUNCTION prevent_repeatable_quest_config_update() RETURNS trigger AS $$
BEGIN
    IF OLD.type = 'REPEATABLE'
       AND EXISTS (
           SELECT 1
           FROM player_repeatable_quest_progress p
           WHERE p.quest_id = OLD.id
       )
       AND (
           OLD.type IS DISTINCT FROM NEW.type
           OR OLD.owner_id IS DISTINCT FROM NEW.owner_id
           OR OLD.targets::jsonb IS DISTINCT FROM NEW.targets::jsonb
           OR OLD.exp_reward IS DISTINCT FROM NEW.exp_reward
           OR OLD.stat_xp_rewards::jsonb IS DISTINCT FROM NEW.stat_xp_rewards::jsonb
           OR OLD.reset_interval IS DISTINCT FROM NEW.reset_interval
       ) THEN
        RAISE EXCEPTION
            'Repeatable quest configuration is immutable after progress starts';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_repeatable_quest_config_immutable
    BEFORE UPDATE OF type, owner_id, targets, exp_reward, stat_xp_rewards, reset_interval
    ON quests
    FOR EACH ROW
    EXECUTE FUNCTION prevent_repeatable_quest_config_update();

-- Idempotent Push-ups seed. If the named global template already exists with
-- different mechanics, fail rather than silently changing or duplicating it.
DO $$
DECLARE
    existing_id BIGINT;
BEGIN
    SELECT id INTO existing_id
    FROM quests
    WHERE type = 'REPEATABLE'
      AND owner_id IS NULL
      AND title = 'Push-ups'
    ORDER BY id
    LIMIT 1;

    IF existing_id IS NOT NULL THEN
        IF NOT EXISTS (
            SELECT 1
            FROM quests
            WHERE id = existing_id
              AND targets::jsonb = '{"pushups":10}'::jsonb
              AND exp_reward = 10
              AND stat_xp_rewards::jsonb = '{"STRENGTH":3}'::jsonb
              AND reset_interval = 'NONE'
        ) THEN
            RAISE EXCEPTION
                'Existing global Push-ups Repeatable template has incompatible configuration';
        END IF;
    ELSE
        INSERT INTO quests (
            owner_id, type, title, description, targets,
            exp_reward, stat_xp_rewards, reset_interval
        ) VALUES (
            NULL, 'REPEATABLE', 'Push-ups', 'Log your push-ups',
            '{"pushups":10}'::json,
            10, '{"STRENGTH":3}'::json, 'NONE'
        );
    END IF;
END;
$$;
