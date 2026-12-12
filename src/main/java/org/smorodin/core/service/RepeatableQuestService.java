package org.smorodin.core.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.smorodin.core.model.RepeatableProgress;
import org.smorodin.core.model.enums.QuestType;
import org.smorodin.infrastructure.persistence.quest.QuestEntity;
import org.smorodin.infrastructure.persistence.quest.QuestRepository;
import org.smorodin.infrastructure.web.dto.quest.RepeatableMilestoneRewardDto;
import org.smorodin.infrastructure.web.dto.quest.RepeatableProgressResponseDto;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class RepeatableQuestService {
    public static final String REWARD_KIND = "REPEATABLE_MILESTONE";
    private static final int MAX_AMOUNT = 1000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final QuestRepository quests;
    private final DailyQuestLockService playerLock;
    private final RewardLedgerService ledger;

    public RepeatableQuestService(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            Clock clock,
            QuestRepository quests,
            DailyQuestLockService playerLock,
            RewardLedgerService ledger
    ) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.quests = quests;
        this.playerLock = playerLock;
        this.ledger = ledger;
    }

    public record RepeatableView(
            QuestEntity quest,
            String action,
            long totalProgress,
            long milestonesGranted
    ) {}

    private record Config(String action, int threshold) {}
    private record Replay(String hash, String body) {}

    @Transactional(readOnly = true)
    public List<RepeatableView> getAll(Long playerId) {
        validatePlayerId(playerId);
        return quests.findByTypeAndOwnerIdIsNullOrderByIdAsc(QuestType.REPEATABLE)
                .stream()
                .map(quest -> {
                    Config config = config(quest);
                    long total = readProgress(playerId, quest.getId());
                    long milestones = ledger.countGranted(playerId, quest.getId(), REWARD_KIND);
                    return new RepeatableView(quest, config.action(), total, milestones);
                })
                .toList();
    }

    @Transactional
    public String addProgress(Long playerId, Long questId, int amount,
                              UUID requestId, Locale locale) {
        validatePlayerId(playerId);
        if (requestId == null) {
            throw new IllegalArgumentException("Request ID is required");
        }
        // All quest operations for a player share the same first lock.
        // Resolve requestId reuse before validating the new payload so every
        // changed payload under an existing UUID consistently returns HTTP 409.
        playerLock.lockPlayer(playerId);

        String hash = payloadHash(questId, amount);
        List<Replay> previous = jdbc.query("""
                SELECT payload_hash, response_body::text AS body
                FROM player_quest_progress_requests
                WHERE player_id = ? AND request_id = ?
                """, (rs, row) -> new Replay(
                rs.getString("payload_hash"), rs.getString("body")
        ), playerId, requestId);
        if (!previous.isEmpty()) {
            if (!hash.equals(previous.get(0).hash())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Request ID was used with a different payload");
            }
            return previous.get(0).body();
        }

        if (amount <= 0) {
            throw new IllegalArgumentException("Progress amount must be positive");
        }
        if (amount > MAX_AMOUNT) {
            throw new IllegalArgumentException("Amount must not exceed 1000");
        }
        if (questId == null || questId <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Quest not found");
        }

        QuestEntity quest = quests
                .findByIdAndTypeAndOwnerIdIsNull(questId, QuestType.REPEATABLE)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Quest not found"));
        Config config = config(quest);

        // The player-row lock serializes first-row creation; this row lock
        // also documents and enforces the second lock in the agreed order.
        jdbc.update("""
                INSERT INTO player_repeatable_quest_progress(player_id, quest_id)
                VALUES (?, ?)
                ON CONFLICT (player_id, quest_id) DO NOTHING
                """, playerId, questId);
        List<Long> lockedProgress = jdbc.query("""
                SELECT total_progress
                FROM player_repeatable_quest_progress
                WHERE player_id = ? AND quest_id = ?
                FOR UPDATE
                """, (rs, row) -> rs.getLong(1), playerId, questId);
        if (lockedProgress.isEmpty()) {
            throw new IllegalStateException("Repeatable quest progress could not be initialized");
        }

        long previousProgress = lockedProgress.get(0);
        final RepeatableProgress calculated;
        try {
            calculated = RepeatableProgress.afterAddition(
                    previousProgress, amount, config.threshold()
            );
        } catch (ArithmeticException overflow) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Repeatable progress limit reached");
        }
        long totalProgress = calculated.totalProgress();
        Map<String, Integer> statXp = quest.getStatXpRewards() == null
                ? Map.of() : Map.copyOf(quest.getStatXpRewards());
        List<RepeatableMilestoneRewardDto> grants = new ArrayList<>();

        jdbc.update("""
                UPDATE player_repeatable_quest_progress
                SET total_progress = ?, updated_at = ?
                WHERE player_id = ? AND quest_id = ?
                """, totalProgress, Timestamp.from(clock.instant()), playerId, questId);

        for (long milestone = calculated.previousMilestone();
             milestone < calculated.lastMilestone();) {
            milestone++;
            boolean granted = ledger.grant(
                    playerId, quest, null, "MILESTONE:" + milestone, REWARD_KIND
            );
            if (!granted) {
                // A missing grant for a newly crossed milestone is an invariant violation.
                // Roll back the progress update rather than silently losing a reward.
                throw new IllegalStateException("Repeatable milestone was already granted");
            }
            grants.add(new RepeatableMilestoneRewardDto(
                    milestone, quest.getExpReward(), statXp
            ));
        }

        RepeatableProgressResponseDto response = new RepeatableProgressResponseDto(
                questId,
                totalProgress,
                calculated.progressInCurrentCycle(),
                calculated.remainingToNextReward(),
                List.copyOf(grants)
        );
        String serialized = serialize(response);
        Locale responseLocale = locale == null ? Locale.ENGLISH : locale;
        jdbc.update("""
                INSERT INTO player_quest_progress_requests (
                    player_id, request_id, payload_hash, period_sequence,
                    response_body, response_language
                ) VALUES (?, ?, ?, NULL, CAST(? AS jsonb), ?)
                """, playerId, requestId, hash, serialized, responseLocale.toLanguageTag());

        return jdbc.queryForObject("""
                SELECT response_body::text
                FROM player_quest_progress_requests
                WHERE player_id = ? AND request_id = ?
                """, String.class, playerId, requestId);
    }

    private long readProgress(Long playerId, Long questId) {
        List<Long> values = jdbc.query("""
                SELECT total_progress
                FROM player_repeatable_quest_progress
                WHERE player_id = ? AND quest_id = ?
                """, (rs, row) -> rs.getLong(1), playerId, questId);
        return values.isEmpty() ? 0L : values.get(0);
    }

    private Config config(QuestEntity quest) {
        // Reuse domain validation for persisted system-quest configuration.
        quest.toDomain();
        if (quest.getType() != QuestType.REPEATABLE || quest.getOwnerId() != null
                || quest.getResetInterval() != org.smorodin.core.model.enums.ResetInterval.NONE
                || quest.getTargets() == null || quest.getTargets().size() != 1) {
            throw new IllegalStateException("Invalid Repeatable quest template");
        }
        Map.Entry<String, Integer> target = quest.getTargets().entrySet().iterator().next();
        if (target.getKey() == null || target.getKey().isBlank()
                || target.getValue() == null || target.getValue() <= 0) {
            throw new IllegalStateException("Invalid Repeatable quest action or threshold");
        }
        return new Config(target.getKey(), target.getValue());
    }

    private void validatePlayerId(Long playerId) {
        if (playerId == null || playerId <= 0) {
            throw new IllegalArgumentException("Invalid player ID");
        }
    }

    private String serialize(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize Repeatable response", ex);
        }
    }

    private static String payloadHash(Long questId, int amount) {
        try {
            String canonical = "repeatable-progress:v1:questId:" + questId + ":amount:" + amount;
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}
