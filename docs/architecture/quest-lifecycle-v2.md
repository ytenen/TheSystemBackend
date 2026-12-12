# Quest Lifecycle v2 — architecture and migration plan

**State:** historical design and implementation record; Quest Lifecycle v2 is active in `dev` since PRs #18–19. Legacy cleanup is tracked in PR #20; see the final section.
**Baseline:** Backend `dev` 4fb65b3 (2026-12-02). Java 17 / Spring Boot 3.2 / PostgreSQL 16.
**Do not touch:** release tag v0.1.0, `main`, historical Flyway V1–V4, existing EXP/Stat XP values.

## Decisions

1. Daily settings apply immediately. Identical targets mean no change and **no progress reset**.
2. Completion describes the current targets/progress; reward entitlement is a **separate persisted fact**.
3. Hidden has a frozen daily target snapshot and its own progress/status/ledger entry. Editing Daily never changes Hidden.
4. Every accepted activity can update Daily and Hidden in **one DB transaction**. Only actions present in current Daily are accepted; they also advance Hidden if present in its frozen target set.
5. Hidden is not revealed before completion in normal authorized API responses.
6. The frontend sends an IANA time zone via `X-Game-Time-Zone` (e.g. `Europe/Moscow`). This is client-supplied/untrusted; the server validates and pins it to the account's game-day state. Missing header uses the stored value, or UTC on first use.
7. Remove the NOW/TOMORROW selector from the new Web/Tauri UI. The new settings body is only `{"targets":{...}}`. Legacy NOW can be accepted temporarily; legacy TOMORROW must **not silently become immediate** while the old UI still calls it. Switch API and UI together.
8. A repeated `requestId` with identical payload returns the original JSON response (including original response language). Same ID with different payload -> HTTP 409. Without ID, clients temporarily retain legacy progress semantics.
9. Keep idempotency responses for **90 days**; clean in bounded daily batches only after cutover. **Never delete** the permanent reward ledger in this cleanup.
10. Combine critical lifecycle/settings/idempotency activation changes in one coordinated PR. No mixed active state with known reward abuse.

## Original legacy code and concrete issues (historical baseline)

- `QuestService.updateProgress` checks `isDoubleTargetsMet(targets)` against mutable Daily progress rather than Hidden's own stored progress.
- `DailyQuestSettingsService.updateNow` clears Daily **and Hidden** and relies on status COMPLETED to guard today's reward.
- `applyPendingIfDue` still makes TOMORROW edits effective on reads.
- `PlayerQuest.increaseProgress` uses unchecked int addition.
- `ClockConfig` uses `Clock.systemDefaultZone()`, which is machine dependent.
- `PersonalQuestService.updateProgress` locks a quest row before EXP; Daily locks player first. Standardize order in cutover.
- Frontend `DailyQuestSettings.tsx` defaults to TOMORROW. Do not deploy the new contract before its UI has been updated.

## Data model: inert V5 migration

`player_game_day_state` contains authoritative player's timezone and monotonic `current_period_sequence`, plus the current local `period_key` and the next permitted rollover instant. Treat the HTTP header as a **request to change** zone, not proof of physical location. Validate with `ZoneId.of()`. While a period is active, the zone is pinned; a requested zone change is queued for a later period and subject to a server-enforced cooldown (proposed: 30 days). Never roll the game-day forward solely because a client sends a different timezone. Determine new-day eligibility from the **stored** `next_rollover_at` calculated using the old pinned zone. Recalculate the following rollover using the next zone only after opening a new period. `current_period_sequence` strictly increases; it is never derived from arbitrary client date values. Daylight-saving transitions must be computed via ZoneRules/LocalDate, not a fixed 24-hour duration.

`player_quest_periods` stores one Daily/Hidden instance per player/quest/`period_sequence`, its own progress, completion state, and optional immutable `frozen_targets`. Daily uses current `active_targets` from the settings table; Hidden's snapshot is inserted **once before** a new day's first edit. Reuse the existing global system quest definitions, never generate one `quests` row per day.

`reward_grants` is permanent. Unique `(player_id, quest_id, scope_key, reward_kind)`; Daily/Hidden scope example `DAY:17` where 17 is the player's monotonic day sequence. Personal scope example `INSTANCE:12345` where 12345 is `player_quests.id`. When `source=ISSUED`, actual EXP/Stat XP values are mandatory; for `LEGACY_CLAIMED`, amounts are NULL because historical totals cannot reliably be reconstructed. The ledger is immutable. New ledger inserts and changes to Player/Stat XP must **commit or roll back together**.

`player_quest_progress_requests` holds per-player UUID, canonical payload hash, successful response JSON, language, period sequence, and creation time. A request ID is globally unique **per player across all days**, rather than scoped to a day. A retry across midnight cannot create new activity. The 90-day cleanup applies only to this table, with batch limits and an index on `created_at`.

`legacy_daily_pending_archive` will hold copies of old queued settings at cutover. V5 intentionally leaves it **empty**, so the currently running old service can keep functioning until the coordinated switch.

### Persistence invariants

- DB unique constraints block duplicate periods, grants and request IDs.
- Foreign keys protect ownership; `reward_grants.quest_period_id` (when present) must match its player and quest.
- JSONB values must be objects; validate their numeric values and bounds in the domain/service.
- PostgreSQL triggers prohibit changing the frozen Hidden target snapshot and modifying/deleting reward grants.
- Table creation does **not** migrate/overwrite old player EXP, stats, Stat XP, active/pending targets, or personal quests.
- These new tables remain unused until PR 2's coordinated cutover; no JPA entity mapping is required for PR 1.

## Coordinated cutover (future PR 2)

**Preconditions:** physical backup of PostgreSQL, integrity checks, rehearsal on a copy of a non-empty database, a recorded instant/timezone, and old writers stopped during migration. Prefer a switch at the start of a game day to avoid fake Hidden activity.

1. Create/activate game-day state using the authenticated player ID, the pinned zone and an authoritative server Clock.
2. Archive old `pending_targets` and `pending_effective_date` verbatim, then clear them; never apply old pending settings afterward.
3. Keep `active_targets`, Player EXP, levels, all six stat values, Stat XP and Personal Quests untouched.
4. Conservatively insert `LEGACY_CLAIMED` markers for existing completed Daily/Hidden in the relevant day, and already-completed Personal Quests; **do not grant EXP/Stat XP** in the migration. If historical evidence is ambiguous, block another reward instead of assuming one is available.
5. Do not manufacture Hidden activity from missing historical data. If switching during a day is unavoidable, tag restored periods `LEGACY_IMPORTED` and record restoration limitations.
6. Activate one consistent backend path: updated Daily/Hidden progression, immediate Daily settings, per-day ledger and idempotency.
7. Update Web and Tauri simultaneously so the new UI does not expose TOMORROW.
8. Verify pre/post row counts and checksums for player XP, six stat-XP bars, personal quests and settings, and repeat startup/retry checks.

### Progress transaction (future PR 2)

Use one outer `@Transactional` boundary. Resolve the user from JWT, lock `players` first (same order for Personal), read or insert the request ID record under that lock, load the game period, then Daily/Hidden states. Validate positive `amount`, action and domain limits. Apply activity independently to relevant period progress maps, capped at targets with overflow-safe arithmetic. Mark each completed state independently; only insert and then issue an EXP/Stat XP reward if a unique ledger grant for the quest and period does not exist. Persist response JSON with requestId, commit everything at once. Duplicate request IDs with the same canonical action/amount must return the stored response; changed payload must raise 409. For retries after 90-day cleanup, replay protection of **rewards** remains permanent, but activity idempotency no longer exists.

**Important:** the player-row lock and unique grants are both required; a unique constraint error must not be swallowed after the transaction has become rollback-only. Never emit a reward response without successful commit.

## API contract (after cutover, NOT in PR 1)

`PUT /api/quests/daily/settings`: accepts `{"targets":{"pushups":50}}` -> HTTP 204. No TOMORROW mode in new UI; legacy NOW may be accepted during the transition. Unknown mode -> 400. The old TOMORROW must return 400 after coordinated removal, rather than changing semantics silently.

`GET /api/quests/daily`: retain `id/title/description/targets/progress/expReward/statXpRewards/completed`; add `rewardClaimed` (ledger exists), `rewardAvailable` (!claimed), and `periodKey` (pinned local game date). `completed` may be false while `rewardClaimed` is true. Hidden targets remain private.

`POST /api/quests/daily/progress`: optional `requestId` UUID, existing `action` and `amount`; retain `progress/completed/hiddenCompleted/message/rewardsGranted`, with `rewardsGranted=[]` if no actual grant. Replayed requestId returns same serialized response, including its original language.

`X-Game-Time-Zone` may accompany Daily endpoints; do not trust its value without account-based rate limiting/pinning.

## Test plan (future implementation; V5 has its own SQL migration tests)

1. Daily complete, edit/reset, completion false but ledger claimed; no extra grant; next day may grant again.
2. Hidden goals frozen at first operation (including first operation = settings edit); independent progress and completion.
3. Add/remove/decrease/increase Daily actions does not change Hidden snapshots or stored progress.
4. Identical settings are no-op, no progress reset.
5. One activity updates both eligible quests; no Hidden-only removed-action endpoint.
6. Multiple/day duplicate completions and concurrent attempts: unique ledger grants, no duplicate Player EXP or Stat XP.
7. Same requestId identical payload, changed payload 409, cross-midnight retry, two simultaneous requests, original EN/RU response.
8. Full rollback on failed grant; no orphan grant/period/request record.
9. Timezone change mid-period, malicious header churn, DST crossings, server restart, new local day opening exactly once.
10. Pending archived, never applied; no migration changes to player EXP/level/stats/statXP or personal quests; all legacy completed markers correct.
11. Personal Quest locks/ownership and rewards remain correct, plus regression of existing Daily/Hidden/Personal integration tests.
12. Web + Tauri new contract checks, 90-day bounded cleanup and permanent reward ledger retention.

## PR sequence

- **PR 1 — Architecture & Persistence** (this PR): technical specification, V5 additive tables/constraints and tests. Old mechanics remain active and unchanged.
- **PR 2 — Atomic Unified Lifecycle & API**: Hidden snapshots/progress, Daily reset/no-op, Reward Ledger issuance, timezone state, Personal grant migration, requestId and 90-day cleanup, pending cutover, immediate settings, EN/RU and API. Activate together with the Frontend/Tauri update.
- **PR 3 — Stabilization**: complete concurrency/migration/smoke regression on a nonempty DB, remove dead legacy code/columns only after verified safe cutover.

**Release gate:** never merge an active partially migrated lifecycle that permits duplicate rewards or eases Hidden; no changes to `main` or v0.1.0 tags. PR 1 has no gameplay switch.


## PR 2 implementation status (merged through PR #18; stabilized in PR #19)

Branch: `feature/quest-unified-lifecycle`. HTTP Daily endpoints now use
`UnifiedQuestService`; legacy `QuestService` and `DailyQuestSettingsService`
remain for old Java test compatibility only. They are no longer invoked from
`QuestController`. Remove them in a follow-up stabilization PR after all
callers and tests are migrated. Do **not** reactivate both write paths.

### Live API contract

- `GET /api/quests/daily` retains old fields and adds `rewardClaimed`,
  `rewardAvailable` and `periodKey`. Hidden targets/XP are not disclosed.
- `PUT /api/quests/daily/settings` accepts `{"targets":{...}}` and applies
  immediately. Legacy `NOW` is accepted; `TOMORROW` returns 400.
  Identical targets leave Daily progress untouched. An actual change resets
  only today's Daily progress; it never restores today's reward entitlement.
- `POST /api/quests/daily/progress` accepts optional UUID `requestId`.
  `rewardsGranted` is always a list. Exact retry JSON and its original
  language are replayed. A changed payload with the same ID returns 409.
- Frontend sends `X-Game-Time-Zone` from
  `Intl.DateTimeFormat().resolvedOptions().timeZone` on Daily requests.
  Missing header uses the pinned zone or UTC. Only recognized IANA IDs are
  accepted. Client-provided zones never directly select a reward period.
- The current Web/Tauri TOMORROW toggle must be removed *before deploying
  the backend cutover*. Otherwise old clients will get 400 on their default
  settings submission.

### Time-zone rollover

The first request pins a player zone. Subsequent changes are queued rather than
changing the current day. A 30-day cooldown limits accepted zone changes. Only
the stored next rollover instant can open the next monotonic period; after
changing zone, a minimum 20-hour gap protects against same-day replays.
Zone rules are used for DST instead of adding 24 fixed hours. Missed days
open only one new period on the next operation.

### Historical cutover

V6 only marks previously completed Personal Quests as `LEGACY_CLAIMED`,
without modifying any EXP/Stats/Stat XP. For existing Daily/Hidden the first
user access performs a conservative per-player import. If a legacy Daily or
Hidden record has activity or a completion matching the relevant server date,
the imported Hidden is non-rewardable and cannot advance until next period;
a previously claimed Daily remains claimed. The old Hidden activity history
cannot be reconstructed and must not be fabricated.

The old pending TOMORROW settings are archived verbatim and then cleared at
first access, not applied. Active settings remain intact. This transition is
transactional per player under the same player row lock.

### Transactionality and retention

PostgreSQL unique constraints plus a player `FOR UPDATE` lock guard every
period, request ID and completion grant. Rewards and grant rows commit or roll
back together. Personal Quest completion shares the ledger and lock ordering.
The scheduled cleanup runs at 03:15 UTC, deleting up to 10,000 request IDs
older than 90 days per run. It **never deletes** reward grants.

### Release checklist

- Run `mvn -B clean verify` on Java 17 / PostgreSQL 16 with migrations V1-V6.
- Rehearse V5/V6 on a non-empty database backup before deployment.
- Deploy with a deliberate Web/Tauri UI contract switch; rollback must not
  run the old award path against new period data.
- Confirm live timezone header, retry semantics, completed-but-claimed UI,
  hidden target privacy, and 90-day cache retention.
- Do not merge this critical PR or change release tags without review.

## PR 4 — Legacy execution path cleanup (PR #20)

The cleanup is based on `dev` at `2e0a5ac` and does not change the live
Daily/Hidden/Personal contracts, reward algorithms, or game-day rules.

- `QuestService`, `DailyQuestSettingsService` and the unused
  `PlayerDailyQuestSettingsRepository` are removed in the cleanup branch.
  The corresponding legacy-only tests have been superseded by active HTTP
  lifecycle, Stat XP, concurrency and rollback regression tests.
- `UnifiedQuestService` is the only Daily/Hidden execution path.
  Preserve `PlayerQuest`, `PlayerQuestEntity`, `PlayerQuestRepository`
  for Personal Quests and first-period legacy import, and
  `DailyQuestLockService` for the shared player-row lock.
- Keep the Daily settings entity, the legacy NOW DTO mode, pending/archive
  fields, old records and all Flyway V1–V6 migrations. Do not reactivate
  TOMORROW or reconstruct historical rewards.
- The replacement-test commit passed Java 17/PostgreSQL 16
  `mvn -B clean verify` before the deletion commit (115 tests).
  The full suite must pass again after cleanup. Merge requires owner approval.
- The owner's Web/Tauri smoke test of the prior Lifecycle v2 is confirmed;
  rehearsal of V5/V6 against a copy of a nonempty database is still a separate
  release gate.
