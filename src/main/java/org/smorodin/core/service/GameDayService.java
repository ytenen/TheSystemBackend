package org.smorodin.core.service;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * The caller MUST lock the player first. HTTP timezone is a suggestion only:
 * the active zone is pinned until the next server-authorized rollover.
 */
@Service
public class GameDayService {
    private static final Duration ZONE_CHANGE_COOLDOWN = Duration.ofDays(30);
    private static final Duration MIN_NEXT_DAY_GAP = Duration.ofHours(20);

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public GameDayService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public record GameDay(long sequence, LocalDate key, String timeZone, boolean initialPeriod) {
        public String scopeKey() {
            return "DAY:" + sequence;
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public GameDay open(Long playerId, String requestedTimeZone) {
        ZoneId requested = requestedTimeZone == null || requestedTimeZone.isBlank()
                ? null : parseZone(requestedTimeZone);
        Instant now = clock.instant();

        List<State> existing = jdbc.query("""
                SELECT active_time_zone, pending_time_zone, last_zone_change_at,
                       current_period_sequence, current_period_key, next_rollover_at
                FROM player_game_day_state WHERE player_id = ?
                """, (rs, row) -> new State(
                rs.getString("active_time_zone"), rs.getString("pending_time_zone"),
                rs.getTimestamp("last_zone_change_at") == null ? null
                        : rs.getTimestamp("last_zone_change_at").toInstant(),
                rs.getLong("current_period_sequence"),
                rs.getDate("current_period_key") == null ? null
                        : rs.getDate("current_period_key").toLocalDate(),
                rs.getTimestamp("next_rollover_at") == null ? null
                        : rs.getTimestamp("next_rollover_at").toInstant()
        ), playerId);

        if (existing.isEmpty()) {
            ZoneId initial = requested == null ? ZoneId.of("UTC") : requested;
            LocalDate key = now.atZone(initial).toLocalDate();
            jdbc.update("""
                    INSERT INTO player_game_day_state (
                        player_id, active_time_zone, current_period_sequence,
                        current_period_key, current_period_started_at, next_rollover_at,
                        last_zone_change_at
                    ) VALUES (?, ?, 1, ?, ?, ?, ?)
                    """, playerId, initial.getId(), java.sql.Date.valueOf(key),
                    Timestamp.from(now), Timestamp.from(nextMidnight(key, initial)),
                    requested == null ? null : Timestamp.from(now));
            return new GameDay(1L, key, initial.getId(), true);
        }

        State state = existing.get(0);
        ZoneId active = parseZone(state.activeZone());
        if (!now.isBefore(state.nextRollover())) {
            ZoneId nextZone = state.pendingZone() == null
                    ? active : parseZone(state.pendingZone());
            LocalDate key = now.atZone(nextZone).toLocalDate();
            Instant next = nextMidnight(key, nextZone);
            // A timezone jump can make a local midnight occur too soon.
            // This floor prevents opening several reward periods in one real day.
            while (next.isBefore(now.plus(MIN_NEXT_DAY_GAP))) {
                key = key.plusDays(1);
                next = nextMidnight(key, nextZone);
            }
            long sequence = Math.addExact(state.sequence(), 1L);
            jdbc.update("""
                    UPDATE player_game_day_state
                    SET active_time_zone = ?, pending_time_zone = NULL,
                        current_period_sequence = ?, current_period_key = ?,
                        current_period_started_at = ?, next_rollover_at = ?
                    WHERE player_id = ?
                    """, nextZone.getId(), sequence, java.sql.Date.valueOf(
                    now.atZone(nextZone).toLocalDate()),
                    Timestamp.from(now), Timestamp.from(next), playerId);
            state = new State(nextZone.getId(), null, state.lastZoneChange(),
                    sequence, now.atZone(nextZone).toLocalDate(), next);
            active = nextZone;
        }

        if (requested != null && !requested.equals(active)
                && !requested.getId().equals(state.pendingZone())) {
            if (state.lastZoneChange() == null
                    || !now.isBefore(state.lastZoneChange().plus(ZONE_CHANGE_COOLDOWN))) {
                jdbc.update("""
                        UPDATE player_game_day_state
                        SET pending_time_zone = ?, last_zone_change_at = ?
                        WHERE player_id = ?
                        """, requested.getId(), Timestamp.from(now), playerId);
            }
        }
        return new GameDay(state.sequence(), state.key(), active.getId(), false);
    }

    private static Instant nextMidnight(LocalDate day, ZoneId zone) {
        return day.plusDays(1).atStartOfDay(zone).toInstant();
    }

    private static ZoneId parseZone(String value) {
        if ("Z".equals(value)) return ZoneId.of("UTC");
        if (value.length() > 64 || !ZoneId.getAvailableZoneIds().contains(value)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid game time zone");
        }
        return ZoneId.of(value);
    }

    private record State(String activeZone, String pendingZone, Instant lastZoneChange,
                         long sequence, LocalDate key, Instant nextRollover) {}
}
