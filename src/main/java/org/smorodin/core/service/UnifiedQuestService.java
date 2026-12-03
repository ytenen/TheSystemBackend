package org.smorodin.core.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.smorodin.core.model.Quest;
import org.smorodin.core.model.enums.QuestStatus;
import org.smorodin.core.model.enums.QuestType;
import org.smorodin.infrastructure.i18n.ApiText;
import org.smorodin.infrastructure.persistence.quest.PlayerQuestEntity;
import org.smorodin.infrastructure.persistence.quest.PlayerQuestRepository;
import org.smorodin.infrastructure.persistence.quest.QuestEntity;
import org.smorodin.infrastructure.persistence.quest.QuestRepository;
import org.smorodin.infrastructure.web.dto.quest.GrantedRewardDto;
import org.smorodin.infrastructure.web.dto.quest.ProgressResponseDto;
import org.smorodin.infrastructure.web.dto.quest.UpdateDailyQuestRequestDto;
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
import java.time.LocalDate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Sole HTTP-facing Daily/Hidden path after lifecycle cutover.
 * All writes, ledger entries, XP/EXP and replay records share one transaction.
 * The legacy QuestService remains for unit-test compatibility until cleanup PR.
 */
@Service
public class UnifiedQuestService {
    private static final TypeReference<Map<String, Integer>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final QuestRepository quests;
    private final PlayerQuestRepository legacyProgress;
    private final DailyQuestLockService playerLock;
    private final GameDayService gameDays;
    private final RewardLedgerService ledger;
    private final ApiText messages;

    public UnifiedQuestService(
            JdbcTemplate jdbc, ObjectMapper mapper, Clock clock,
            QuestRepository quests, PlayerQuestRepository legacyProgress,
            DailyQuestLockService playerLock, GameDayService gameDays,
            RewardLedgerService ledger, ApiText messages
    ) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.quests = quests;
        this.legacyProgress = legacyProgress;
        this.playerLock = playerLock;
        this.gameDays = gameDays;
        this.ledger = ledger;
        this.messages = messages;
    }

    public record DailyView(Quest quest, Map<String, Integer> progress,
                            boolean completed, boolean rewardClaimed, LocalDate periodKey) {}

    private record Period(long id, Long questId, Map<String, Integer> progress,
                          Map<String, Integer> frozenTargets, boolean completed,
                          boolean legacyImported) {}

    private record Context(GameDayService.GameDay day, QuestEntity dailyTemplate,
                           QuestEntity hiddenTemplate, Map<String, Integer> targets,
                           Period daily, Period hidden) {}

    @Transactional
    public DailyView daily(Long playerId, String timeZone) {
        playerLock.lockPlayer(playerId);
        Context ctx = open(playerId, timeZone);
        return new DailyView(withTargets(ctx.dailyTemplate(), ctx.targets()),
                Map.copyOf(ctx.daily().progress()), ctx.daily().completed(),
                ledger.alreadyGranted(playerId, ctx.dailyTemplate().getId(),
                        ctx.day().scopeKey()), ctx.day().key());
    }

    @Transactional
    public void settings(Long playerId, UpdateDailyQuestRequestDto request, String timeZone) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request is required");
        }
        if (request.getMode() == UpdateDailyQuestRequestDto.UpdateMode.TOMORROW) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "TOMORROW mode is no longer supported");
        }
        validateTargets(request.getTargets());

        playerLock.lockPlayer(playerId);
        // First create today's Hidden frozen targets from goals BEFORE the edit.
        Context ctx = open(playerId, timeZone);
        Map<String, Integer> newTargets = Map.copyOf(request.getTargets());
        if (ctx.targets().equals(newTargets)) {
            return;
        }

        String json = json(newTargets);
        int changed = jdbc.update("""
                UPDATE player_daily_quest_settings SET active_targets = CAST(? AS json)
                WHERE player_id = ?
                """, json, playerId);
        if (changed == 0) {
            jdbc.update("""
                    INSERT INTO player_daily_quest_settings(player_id, active_targets)
                    VALUES (?, CAST(? AS json))
                    """, playerId, json);
        }

        // An edit can make Daily incomplete again, even if its reward was claimed.
        // It NEVER touches the Hidden row or the reward ledger.
        jdbc.update("""
                UPDATE player_quest_periods
                SET progress = '{}'::jsonb, status = 'ACTIVE', completed_at = NULL
                WHERE id = ?
                """, ctx.daily().id());
    }

    @Transactional
    public String progress(Long playerId, String action, int amount, UUID requestId,
                           String timeZone, Locale locale) {
        if (amount <= 0) {
            throw new IllegalArgumentException("Progress amount must be positive");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("Action cannot be empty");
        }
        playerLock.lockPlayer(playerId);

        String hash = requestId == null ? null : payloadHash(action, amount);
        if (requestId != null) {
            List<Replay> previous = jdbc.query("""
                    SELECT payload_hash, response_body::text AS body
                    FROM player_quest_progress_requests
                    WHERE player_id = ? AND request_id = ?
                    """, (rs, row) -> new Replay(rs.getString("payload_hash"),
                    rs.getString("body")), playerId, requestId);
            if (!previous.isEmpty()) {
                if (!hash.equals(previous.get(0).hash())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "Request ID was used with a different payload");
                }
                return previous.get(0).body();
            }
        }

        Context ctx = open(playerId, timeZone);
        if (!ctx.targets().containsKey(action)) {
            throw new IllegalArgumentException("Unknown quest action: " + action);
        }

        Period daily = ctx.daily();
        Period hidden = ctx.hidden();
        Map<String, Integer> dailyProgress = new HashMap<>(daily.progress());
        Map<String, Integer> hiddenProgress = new HashMap<>(hidden.progress());
        List<GrantedRewardDto> grants = new ArrayList<>();

        boolean dailyJustCompleted = false;
        boolean hiddenJustCompleted = false;

        if (!daily.completed()) {
            advance(dailyProgress, ctx.targets(), action, amount);
            if (met(dailyProgress, ctx.targets())) {
                dailyJustCompleted = true;
                if (ledger.grant(playerId, ctx.dailyTemplate(), daily.id(), ctx.day().scopeKey())) {
                    grants.add(grantDto(ctx.dailyTemplate()));
                }
            }
            saveProgress(daily.id(), dailyProgress, dailyJustCompleted);
        }

        // A legacy Hidden's independent activity cannot be reconstructed.
        // Keep it inactive until the next clean period rather than show
        // an unearned "Hidden completed" event with no grant.
        if (!hidden.completed() && !hidden.legacyImported()
                && hidden.frozenTargets().containsKey(action)) {
            advance(hiddenProgress, hidden.frozenTargets(), action, amount);
            if (met(hiddenProgress, hidden.frozenTargets())) {
                hiddenJustCompleted = true;
                if (ledger.grant(playerId, ctx.hiddenTemplate(), hidden.id(), ctx.day().scopeKey())) {
                    grants.add(grantDto(ctx.hiddenTemplate()));
                }
            }
            saveProgress(hidden.id(), hiddenProgress, hiddenJustCompleted);
        }

        String messageKey = hiddenJustCompleted ? "progress.hidden.completed"
                : dailyJustCompleted ? "progress.daily.completed" : "progress.updated";

        ProgressResponseDto response = ProgressResponseDto.builder()
                .progress(Map.copyOf(dailyProgress))
                .completed(daily.completed() || dailyJustCompleted)
                .hiddenCompleted(hiddenJustCompleted)
                .message(messages.get(messageKey, locale))
                .rewardsGranted(List.copyOf(grants))
                .build();

        String serialized = serialize(response);
        if (requestId != null) {
            jdbc.update("""
                    INSERT INTO player_quest_progress_requests (
                        player_id, request_id, payload_hash, period_sequence,
                        response_body, response_language
                    ) VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)
                    """, playerId, requestId, hash, ctx.day().sequence(), serialized,
                    locale.toLanguageTag());
            // Return the same JSONB-normalized body on first execution and retry.
            return jdbc.queryForObject("""
                    SELECT response_body::text FROM player_quest_progress_requests
                    WHERE player_id = ? AND request_id = ?
                    """, String.class, playerId, requestId);
        }
        return serialized;
    }

    private Context open(Long playerId, String timeZone) {
        GameDayService.GameDay day = gameDays.open(playerId, timeZone);
        archiveOldPending(playerId);
        QuestEntity daily = template(QuestType.DAILY);
        QuestEntity hidden = template(QuestType.HIDDEN);
        Map<String, Integer> targets = activeTargets(playerId, daily);
        boolean legacy = isLegacyToday(playerId, daily, hidden, day);

        Period dailyPeriod = ensure(playerId, daily, day, null, legacy);
        Period hiddenPeriod = ensure(playerId, hidden, day, doubleTargets(targets), legacy);
        return new Context(day, daily, hidden, targets, dailyPeriod, hiddenPeriod);
    }

    private QuestEntity template(QuestType type) {
        return quests.findByType(type).stream().findFirst().orElseThrow(
                () -> new IllegalStateException(type + " quest template not found")
        );
    }

    private Map<String, Integer> activeTargets(Long playerId, QuestEntity daily) {
        List<String> stored = jdbc.query("""
                SELECT active_targets::text AS targets
                FROM player_daily_quest_settings WHERE player_id = ?
                """, (rs, row) -> rs.getString("targets"), playerId);
        return stored.isEmpty() ? Map.copyOf(daily.getTargets()) : Map.copyOf(readMap(stored.get(0)));
    }

    private boolean isLegacyToday(Long playerId, QuestEntity daily,
                                  QuestEntity hidden, GameDayService.GameDay day) {
        if (day.sequence() != 1L) return false;
        return List.of(daily, hidden).stream()
                .map(quest -> legacyProgress.findByPlayerIdAndQuestId(playerId, quest.getId()))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .anyMatch(p -> legacyDateRelevant(p, day)
                        && (p.getStatus() == QuestStatus.COMPLETED
                        || (p.getProgress() != null && !p.getProgress().isEmpty())));
    }

    /**
     * Old daily dates used the server's local day. A first-time player timezone
     * can be up to one calendar day behind that old server date. Prefer
     * conservatively importing a claim to accidentally re-awarding it.
     */
    private static boolean legacyDateRelevant(PlayerQuestEntity old,
                                              GameDayService.GameDay day) {
        LocalDate previousServerDate = old.getLastResetDate();
        return previousServerDate != null
                && !previousServerDate.isBefore(day.key())
                && !previousServerDate.isAfter(day.key().plusDays(1));
    }

    private Period ensure(Long playerId, QuestEntity quest, GameDayService.GameDay day,
                          Map<String, Integer> frozen, boolean legacy) {
        List<Period> existing = jdbc.query("""
                SELECT id, quest_id, progress::text AS progress,
                       frozen_targets::text AS frozen_targets, status, source
                FROM player_quest_periods
                WHERE player_id = ? AND quest_id = ? AND period_sequence = ?
                """, (rs, row) -> new Period(
                rs.getLong("id"), rs.getLong("quest_id"),
                readMap(rs.getString("progress")),
                rs.getString("frozen_targets") == null ? null
                        : readMap(rs.getString("frozen_targets")),
                "COMPLETED".equals(rs.getString("status")),
                "LEGACY_IMPORTED".equals(rs.getString("source"))
        ), playerId, quest.getId(), day.sequence());
        if (!existing.isEmpty()) return existing.get(0);

        Optional<PlayerQuestEntity> old = legacy
                ? legacyProgress.findByPlayerIdAndQuestId(playerId, quest.getId()) : Optional.empty();
        boolean oldToday = old.isPresent() && legacyDateRelevant(old.get(), day);
        boolean completed = oldToday && old.get().isCompleted();

        Map<String, Integer> importedProgress = oldToday && quest.getType() == QuestType.DAILY
                ? new HashMap<>(old.get().getProgress() == null
                    ? Map.of() : old.get().getProgress()) : new HashMap<>();
        if (oldToday && quest.getType() == QuestType.HIDDEN) {
            // Old Hidden did not have a reliable independent history.
            // The day of migration is conservatively non-rewardable.
            importedProgress.clear();
        }
        Long id = jdbc.query("""
                INSERT INTO player_quest_periods (
                    player_id, quest_id, period_sequence, period_key,
                    time_zone, progress, frozen_targets, status, completed_at, source
                ) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?)
                RETURNING id
                """, rs -> rs.next() ? rs.getLong(1) : null,
                playerId, quest.getId(), day.sequence(),
                java.sql.Date.valueOf(day.key()), day.timeZone(),
                json(importedProgress), frozen == null ? null : json(frozen),
                completed ? "COMPLETED" : "ACTIVE",
                completed ? Timestamp.from(clock.instant()) : null,
                legacy ? "LEGACY_IMPORTED" : "NEW");
        if (id == null) throw new IllegalStateException("Could not initialize quest period");

        if (legacy && (completed || quest.getType() == QuestType.HIDDEN)) {
            jdbc.update("""
                    INSERT INTO reward_grants (
                        player_id, quest_id, quest_period_id, scope_key, source
                    ) VALUES (?, ?, ?, ?, 'LEGACY_CLAIMED')
                    ON CONFLICT (player_id, quest_id, scope_key, reward_kind) DO NOTHING
                    """, playerId, quest.getId(), id, day.scopeKey());
        }
        return new Period(id, quest.getId(), importedProgress, frozen, completed, legacy);
    }

    private void archiveOldPending(Long playerId) {
        jdbc.update("""
                INSERT INTO legacy_daily_pending_archive (
                    player_id, pending_targets, pending_effective_date
                )
                SELECT player_id, CAST(pending_targets AS jsonb), pending_effective_date
                FROM player_daily_quest_settings
                WHERE player_id = ? AND pending_targets IS NOT NULL
                ON CONFLICT (player_id) DO NOTHING
                """, playerId);
        jdbc.update("""
                UPDATE player_daily_quest_settings
                SET pending_targets = NULL, pending_effective_date = NULL
                WHERE player_id = ? AND pending_targets IS NOT NULL
                """, playerId);
    }

    private void saveProgress(long id, Map<String, Integer> progress, boolean complete) {
        jdbc.update("""
                UPDATE player_quest_periods
                SET progress = CAST(? AS jsonb), status = CASE WHEN ? THEN 'COMPLETED' ELSE status END,
                    completed_at = CASE WHEN ? THEN ? ELSE completed_at END
                WHERE id = ?
                """, json(progress), complete, complete,
                Timestamp.from(clock.instant()), id);
    }

    private static void advance(Map<String, Integer> progress, Map<String, Integer> targets,
                                String action, int amount) {
        Integer goal = targets.get(action);
        if (goal == null) return;
        int current = progress.getOrDefault(action, 0);
        int next = (int) Math.min((long) goal, (long) current + amount);
        progress.put(action, next);
    }

    private static boolean met(Map<String, Integer> progress, Map<String, Integer> targets) {
        return targets.entrySet().stream()
                .allMatch(entry -> progress.getOrDefault(entry.getKey(), 0) >= entry.getValue());
    }

    private static Map<String, Integer> doubleTargets(Map<String, Integer> targets) {
        Map<String, Integer> result = new HashMap<>();
        targets.forEach((key, target) -> result.put(key, Math.multiplyExact(target, 2)));
        return Map.copyOf(result);
    }

    private void validateTargets(Map<String, Integer> targets) {
        if (targets == null || targets.isEmpty() || targets.size() > 20) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Training must contain 1 to 20 exercises");
        }
        targets.forEach((action, target) -> {
            if (action == null || action.isBlank() || action.length() > 100) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Invalid exercise name");
            }
            if (target == null || target < 1 || target > 100000) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Exercise target must be between 1 and 100000");
            }
        });
    }

    private Quest withTargets(QuestEntity template, Map<String, Integer> targets) {
        Quest old = template.toDomain();
        return new Quest.Builder()
                .id(old.getId()).ownerId(old.getOwnerId()).type(old.getType())
                .title(old.getTitle()).description(old.getDescription())
                .targets(targets).expReward(old.getExpReward())
                .statXpRewards(old.getStatXpRewards()).resetInterval(old.getResetInterval())
                .startDate(old.getStartDate()).endDate(old.getEndDate())
                .aiContext(old.getAiContext()).fileReference(old.getFileReference())
                .build();
    }

    private static GrantedRewardDto grantDto(QuestEntity quest) {
        return new GrantedRewardDto(quest.getType(), quest.getExpReward(),
                quest.getStatXpRewards() == null ? Map.of() : Map.copyOf(quest.getStatXpRewards()));
    }

    private Map<String, Integer> readMap(String value) {
        try {
            return mapper.readValue(value, MAP_TYPE);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Corrupted quest JSON data", ex);
        }
    }

    private String json(Object value) {
        return serialize(value);
    }

    private String serialize(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize quest response", ex);
        }
    }

    private static String payloadHash(String action, int amount) {
        try {
            byte[] input = ("quest-progress:v1:" + action.length() + ":" + action + ":" + amount)
                    .getBytes(StandardCharsets.UTF_8);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private record Replay(String hash, String body) {}
}
