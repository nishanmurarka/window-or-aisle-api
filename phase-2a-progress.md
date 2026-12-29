# WindowOrAisle — Phase 2A Backend Audit & Progress (Final)

- **Updated:** 2026-12-30 (IST)
- **Repository:** `d:\window-or-aisle\window-or-aisle-api`
- **Branch / base commit:** `f-api-2a` at `2c3dcf0` (`iteration-2_phase-1 (#11)`)
- **Stage:** **M1–M4 complete and locally verified under Java 21.0.12.1 + PostgreSQL 17.12** (no commit/push/merge/deploy performed)
- **Plan reference:** `phase-2a-backend-plan.md` (Iteration 2 / Phase 2A)
- **Feature flag default:** `chat.enabled: ${CHAT_ENABLED:false}` (`src/main/resources/application.yml`)
- **Retention scheduler:** `ChatPurge.purgeBatch()` remains **unscheduled** (activation belongs to Phase 2D)
- **Migrations:** `V1`–`V11` untouched; `V12__flight_chat.sql` preserved untouched; no `V13` needed

---

## 1. Completed Milestones Summary

### M1 — Bug Fixes & Safety/Security Hardening
- **`ChatBodyAdvice.java`:** Replaced blanket `DataAccessException` catch with explicit transient/lock/timeout/connection exception handling (`TransientDataAccessException`, `DataAccessResourceFailureException`, `CannotGetJdbcConnectionException`, `TransactionTimedOutException`, `CannotCreateTransactionException`) **plus** PostgreSQL SQLState check inside `UncategorizedSQLException` (`55P03` lock_timeout, `40P01` deadlock, `40001` serialization_failure, `57014` statement_timeout, `53300` too_many_connections, `08*` connection errors). Real PG17 `lock_timeout` (`55P03`) now returns `503 CHAT_UNAVAILABLE` + `Retry-After: 5`; `DataIntegrityViolationException` and non-transient SQL errors (`23505`, etc.) are never masked as retryable `503`.
- **`ChatSockets.java`:**
  - Added `AtomicBoolean closed` on `Slot`; `sweep()` atomically marks closed, evicts from `slots` and `sessions` immediately, increments `chat.ws.sessions.expired` strictly once per expired socket, and ignores `IOException | IllegalStateException` from `session.close()` with zero slot leaks.
  - Fixed tab-cap enforcement to count only live, non-closed slots (`id.equals(x.user) && live(x)`).
  - Moved `decoder.decode(...)` inside `connectChecks` semaphore (`settings.connectChecks()`).
  - Added strict startup `validateOrigin()` rejecting blank/wildcard/trailing-slash/path/query/fragment/non-HTTP(S) origins.
  - Added bounded native STOMP header validation (max 16 headers, max 4096 chars).
  - Handled `afterConnectionEstablished` race if a slot expired during handshake upgrade.
  - Added explicit `SchedulingConfigurer` with isolated single-thread `chat-sched-` scheduler (eliminating `TaskSchedulerRouter` startup warnings — confirmed `0` occurrences in final logs).
  - Managed bounded inbound/outbound `ThreadPoolTaskExecutor` fields directly with rejection counters and graceful `@PreDestroy` shutdown.
- **`TrustedClientIpResolver.java` (new):** Safe right-to-left `X-Forwarded-For` peeling only when the TCP peer is in validated `chat.trusted-proxies` CIDRs (default `127.0.0.1/32,::1/128`). Untrusted peers cannot spoof headers; zero DNS lookups; `server.forward-headers-strategy: none` explicitly set in `application.yml`. Wired into both `ChatAdmission` and `ChatSockets`.
- **`ChatLimits.java`:** Replaced global `synchronized` monitor with per-key synchronized `Window` inside Caffeine (`expireAfterAccess(1h)`, bounded by `settings.maxKeys()`, failing conservatively on unknown keys once full).
- **`ChatAdmission.java`:** Explicit `"POST"` checks on `/messages` and `/conversations`; `PATCH` check on `/read`; uses `ChatSettings.concurrentRequests()` and `TrustedClientIpResolver`; defensive `instanceof Long` check in `afterCompletion`.
- **`ChatSettings.java` & `application.yml`:** Consolidated `enabled`, `concurrentRequests`, `maxSockets`, `tabs`, `connectChecks`, `maxKeys`, and `trustedProxies` with Jakarta bounds validation and documented all `CHAT_*` env vars (keeping `CHAT_ENABLED:false`).
- **`ChatService.java`:** Parameterized `set_config('lock_timeout', ?, true)` and `set_config('statement_timeout', ?, true)`.

### M2 — Observability (Actuator + Micrometer), Lifecycle Invalidations & Docs
- **`pom.xml`:** Added BOM-managed `spring-boot-starter-actuator` (Spring Boot `3.5.16`).
- **`application.yml` & `SecurityConfig.java`:**
  - Exposed only `health` and `metrics` with `show-details: never`.
  - Liveness (`/actuator/health/liveness`) checks `livenessState` only (isolated from DB outages).
  - Readiness (`/actuator/health/readiness`) checks `readinessState,db`.
  - Public: `GET /actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` (zero details).
  - Restricted: `GET /actuator/metrics`, `/actuator/metrics/**` require `ROLE_ADMIN`.
  - All other `/actuator/**` paths denied.
- **`ChatMetrics.java`:** Replaced JMX `@ManagedResource` beans with low-cardinality Micrometer meters (`chat.messages.written`, `chat.messages.replayed`, `chat.admission.rejected`, `chat.events.dropped{reason}`, `chat.events.queue.size`, `chat.ws.handshakes.rejected`, `chat.ws.sessions.expired`, `chat.ws.sessions.{raw,authenticated}`, `chat.ws.subscriptions.active`, `chat.ws.executor.{inbound,outbound}.queue`, `chat.ws.executor.rejected{channel}`, `chat.rest.duration` p50/p95/p99, `chat.db.errors{kind=transient}`, `chat.purge.deleted{table}`, `chat.purge.duration`, `chat.purge.overdue.seconds`). Zero PII/user/flight/conversation tags.
- **`ChatInvalidationEvent.java` (new) + `ChatEvents.java`:** Generic `AFTER_COMMIT` `{"version":1,"type":"CHAT_CHANGED"}` hints (no PII, text, flight ID, or reason) emitted for:
  - flight schedule enrichment (`ItineraryRegistrationService.persistRegistration` -> `PENDING`/`ACTIVE` participants on that flight);
  - itinerary visibility changes (`ItineraryPreferencesService.updatePreferences` -> `PENDING` participants for that user/flight);
  - itinerary verification/membership changes (`ItineraryRegistrationService.persistRegistration` -> `PENDING`/`ACTIVE` participants for that user/flight).
  - `ChatEvents` skips offline users via `SimpUserRegistry`, caps lookup at 2000 rows, separates `queue_full` vs `dispatch_failed` counters, and emits throttled sanitized warnings.
- **`ChatPurge.java`:** Split `conversations` vs `user_reports` delete counters, indexed oldest-overdue lag gauge, duration timer, and sanitized summary log. Remains **unscheduled**.
- **`ChatController.java`:** Added per-endpoint OpenAPI `@Operation` summaries/descriptions.
- **`docs/phase-2a-chat.md`:** Updated with Actuator/Micrometer meters, Caddy + `CHAT_TRUSTED_PROXIES`, case-sensitive STOMP `Authorization` header, anonymous aggregate count vs block semantics, full `CHAT_*` env table, lifecycle invalidation rules, and explicit external release gates.

### M3 — Comprehensive Locally Executable Test Suite
Added/expanded:
- `src/test/java/com/windoworaisle/api/chat/ChatUnitAndSecurityTest.java` (5 unit tests)
- `src/test/java/com/windoworaisle/api/chat/ChatDisabledAndActuatorTest.java` (2 Spring Boot tests with `chat.enabled=false` default)
- `src/test/java/com/windoworaisle/api/chat/ChatWebSocketSecurityTest.java` (5 real-Tomcat WebSocket/STOMP security, tab-cap, expiry-counts-once, reconnect, idle timeout, oversized frame, and lifecycle invalidation tests)
- `src/test/java/com/windoworaisle/api/chat/ChatIntegrationTest.java` (expanded from 11 to 16 PG17 integration/concurrency/fault/boundary/`EXPLAIN ANALYZE` tests)
- `src/test/java/com/windoworaisle/api/itinerary/ItineraryTestBridge.java` (test-only helper keeping production visibility untouched)
- `src/test/resources/spring.properties` (`spring.test.context.cache.maxSize=4` so cached Hikari pools stay well under PG17's 100-connection default)

---

## 2. Final Verification Results (Java 21.0.12.1 + PostgreSQL 17.12)

Executed via official production-matching Docker image `maven:3.9-eclipse-temurin-21` against local `window-or-aisle-m1-test-db-1` (`postgres:17`, PostgreSQL `17.12`):

```powershell
docker run --rm -v "d:\window-or-aisle\window-or-aisle-api:/workspace" -v "C:\Users\HP\.m2:/root/.m2" -w /workspace -e "TEST_DB_URL=jdbc:postgresql://host.docker.internal:5433/window_or_aisle_test" maven:3.9-eclipse-temurin-21 mvn -B -o verify
```

- **Result:** `BUILD SUCCESS` — **81 tests run, 0 failures, 0 errors, 0 skipped** (total time 5m46s).
- **`TaskSchedulerRouter` warnings:** `0`
- **Repackaged artifact:** `/workspace/target/window-or-aisle-api-0.0.1-SNAPSHOT.jar` built cleanly with Java 21 bytecode (`--release 21`).

| Test class | Passed | Notes |
|---|---:|---|
| `AirportCsvParserTest` | 5 | |
| `AirportDirectoryTest` | 1 | |
| `ChatDisabledAndActuatorTest` | 2 | `CHAT_ENABLED=false` REST/WS `503`, Phase 1 `200`, Actuator probe/metrics RBAC |
| `ChatIntegrationTest` | 16 | Core flow, 20-way intro race, opposite intros, concurrent replies/reads/active sends/ignore/block/hide/purge, `DATE_ONLY` UTC+14 & `arrival+24h`/`7d`, `ItineraryRegistrationService` shortening, mid-tx rollback, real PG17 `55P03` lock timeout & non-masking `23505`, `EXPLAIN ANALYZE` (`messages`, inbox, unread), REST negative auth/cross-user/413/`no-store` |
| `ChatMigrationTest` | 1 | Blank -> V12 and V11 -> V12 upgrade |
| `ChatUnitAndSecurityTest` | 5 | `TrustedClientIpResolver`, `validateOrigin`, `ChatLimits` isolation/cap, Unicode normalization, `ChatEvents` overflow & error isolation |
| `ChatWebSocketSecurityTest` | 5 | Missing/untrusted Origin & query token `403`, bad/expired/wrong-aud/lowercase/incomplete/header-flood `CONNECT`, dup `CONNECT`/bad `SUBSCRIBE`/2nd `SUBSCRIBE`/client `SEND`, 4-tab delivery + 5th-tab reject + expiry-counts-once + reconnect, idle 8s sweep + lifecycle `CHAT_CHANGED` invalidations + oversized frame |
| `BcbpParserTest` | 4 | |
| `DiscoveryCacheConcurrencyTest` | 1 | |
| `DiscoveryClockCutoffTest` | 1 | |
| `FlightRegistrationAndDiscoveryTest` | 4 | |
| `FlightScheduleResolverTest` | 3 | |
| `OversizedDiscoveryFallbackTest` | 1 | Includes oversized SQL block-filtering check |
| `TicketBarcodeScannerTest` | 4 | |
| `TicketVerificationIntegrationTest` | 3 | |
| `TravellerRankingServiceTest` | 2 | |
| `TripEligibilityServiceTest` | 3 | |
| `UserProfileControllerTest` | 2 | |
| `UserProfileIntegrationTest` | 3 | |
| `LoginFlowTest` | 7 | |
| `RefreshTokenServiceUnitTest` | 3 | |
| `FlightLookupTest` | 3 | |
| `MockFlightProviderTest` | 2 | |
| **Total** | **81** | **0 failures, 0 errors, 0 skipped** |

---

## 3. Git State (No Commit / Push / Merge / Deploy)

### Modified tracked files (11, +149 / -13 lines)
- `README.md`
- `pom.xml`
- `src/main/java/com/windoworaisle/api/exception/ApiExceptionHandler.java`
- `src/main/java/com/windoworaisle/api/exception/ApiFailure.java`
- `src/main/java/com/windoworaisle/api/itinerary/ItineraryPreferencesService.java`
- `src/main/java/com/windoworaisle/api/itinerary/ItineraryRegistrationService.java`
- `src/main/java/com/windoworaisle/api/itinerary/TravellerDiscoveryService.java`
- `src/main/java/com/windoworaisle/api/itinerary/TravellerSummary.java`
- `src/main/java/com/windoworaisle/api/security/SecurityConfig.java`
- `src/main/resources/application.yml`
- `src/test/java/com/windoworaisle/api/itinerary/OversizedDiscoveryFallbackTest.java`

### Untracked files
- `docs/phase-2a-chat.md`
- `phase-2a-progress.md`
- `src/main/resources/db/migration/V12__flight_chat.sql`
- `src/main/java/com/windoworaisle/api/chat/` (15 files: original 13 + `TrustedClientIpResolver.java`, `ChatInvalidationEvent.java`)
- `src/test/java/com/windoworaisle/api/chat/` (5 files: original 2 + `ChatUnitAndSecurityTest.java`, `ChatDisabledAndActuatorTest.java`, `ChatWebSocketSecurityTest.java`)
- `src/test/java/com/windoworaisle/api/itinerary/ItineraryTestBridge.java`
- `src/test/resources/spring.properties`

---

## 4. Final Requirement-by-Requirement Audit Against `phase-2a-backend-plan.md`

| Plan Section | Status | Evidence / Remaining Caveats |
|---|---|---|
| §1 Product rules | **Completed (local)** | Single-table conversation + atomic seq 1, strict same `flight_id`, visibility/verification/block/ignore/cutoff/active+24h/history+7d rules, Unicode code-point & byte bounds, no out-of-scope features. Note: report review/retention/deletion policy remains an external approval gate (§12 / Phase 2D). |
| §2 Architecture | **Completed** | Modular `chat` package, constructor injection, REST authoritative, native STOMP server→client only, BOM-managed WebSocket + Actuator starters, no Redis/Kafka/RabbitMQ, discovery caches isolated from chat state/auth. |
| §3 Additive migration & persistence | **Completed** | `V12__flight_chat.sql` untouched (`V1`–`V11` untouched), no `V13` needed, `ddl-auto=validate`, blank & V11→V12 verified by `ChatMigrationTest`, `EXPLAIN ANALYZE` verified on `messages` (10k rows), inbox list, and unread summary. Minor note: PG `[:space:]` is slightly narrower than Java Unicode whitespace, and `user_itinerary` relies on soft-cancel (`CANCELLED`) rather than hard delete. |
| §4 REST contract & discovery | **Completed** | All 12 `/api/v1` endpoints, `no-store`, decimal-string BIGINTs, replay `201`/`200`, error codes + `Retry-After: 5`, keyset pagination, block filtering before ranking/count/pagination (cached & oversized SQL), batched `relationshipStatus` in `FULL` only, per-endpoint OpenAPI `@Operation` docs, `docs/phase-2a-chat.md`. Anonymous `PREVIEW`/itinerary counts remain flight-wide and documented. |
| §5 Transactions, locking & races | **Completed** | Short explicit transactions (`timeout=5`), parameterized `set_config` lock/statement timeouts, pair advisory lock → flight `FOR SHARE` → ordered itinerary/profile `FOR SHARE` → conversation `FOR UPDATE`, Phase 1 flight→itinerary preserved, real PG17 `55P03` mapped to `503`, `23505`/constraint errors never masked, generic `AFTER_COMMIT` `CHAT_CHANGED` invalidations for schedule/visibility/verification changes (self-only on block). |
| §6 WebSocket + STOMP security | **Completed (local) / Caddy UAT pending** | Exact `Origin` validation, no query token, no cookie auth, case-sensitive `Authorization: Bearer <jwt>` on `CONNECT`, `connectChecks` wraps JWT decode, bounded native headers, exact `/user/queue/chat-events` subscription only, client `SEND`/dup `CONNECT`/2nd `SUBSCRIBE`/wildcards rejected with `ERROR` + socket close, `sweep()` evicts/counts strictly once with live-only tab cap, `TrustedClientIpResolver` + `server.forward-headers-strategy: none`, isolated `chat-sched-` scheduler. **Caddy `wss://` upgrade/TLS/SPA-fallback/container-replacement tests NOT run locally.** |
| §7 Event delivery & recovery | **Completed (local)** | Minimal `{"version":1,"type":"CHAT_CHANGED"}` payload, bounded `AFTER_COMMIT` executor, `SimpUserRegistry` filtering, separated `queue_full`/`dispatch_failed` counters, throttled sanitized logs, REST reconciliation contract documented for Phase 2B. Outbox deferred to Phase 2C. |
| §8 Expiry, retention & moderation | **Completed (code) / Phase 2D policy pending** | Clock-based authorization without cron, unscheduled bounded `ChatPurge.purgeBatch()` (`LIMIT 100 FOR UPDATE SKIP LOCKED`), split delete counters, oldest-overdue lag gauge, duration timer, sanitized log, concurrent purge test preserving reports. **Moderation ownership, reviewer DB roles/audit, retention approval, and backup restore rehearsal NOT completed.** |
| §9 Resource budgets, observability & ops | **Completed (local) / Load pending** | `CHAT_ENABLED=false` default, validated `ChatSettings` + documented `CHAT_*` env vars, per-key `ChatLimits` with conservative cap, Actuator `health/liveness` + `health/readiness` (`show-details: never`), `ROLE_ADMIN`-gated `metrics`, low-cardinality Micrometer meters, operator runbook. **Latency p95/p99 and 500-socket capacity targets NOT benchmarked on staging.** |
| §10 Mandatory test matrix | **Completed (local subset) / Staging & load pending** | 81/81 passed under Java 21.0.12.1 + PG17.12 across unit, REST negative, boundaries, concurrency, mid-tx rollback, PG17 `55P03`, WebSocket security/lifecycle, `EXPLAIN ANALYZE`, and migration upgrade. **Staged 25/100/250/500-socket ramp, mixed OCR/chat load, reconnect bursts, and 30–60m soak NOT executed.** |
| §11–12 Decisions & external gates | **Explicitly documented** | Existing 900s access JWT revocation behavior retained (sockets close at JWT expiry). All non-local gates explicitly listed below and NOT marked passed. |

---

## 5. External Gates Remaining (NOT Completed / NOT Passed Locally)

1. **Staging / UAT Caddy verification:** Real `wss://` `101 Switching Protocols` upgrade through Caddy, valid TLS, `/api/v1/ws` excluded from SPA fallback, container-replacement reconnect smoke test, and `CHAT_TRUSTED_PROXIES` matching actual Caddy bridge IP/CIDR.
2. **Capacity & soak testing:** Staged ramp (25, 100, 250, 500 concurrent sockets) with mixed discovery/auth/OCR/chat load, reconnect bursts, 30–60 minute soak + disconnect heap-cleanup verification, and measured warm REST p95 (<300 ms goal) and same-network hint p95 (<500 ms goal) on staging hardware.
3. **Moderation, privacy & compliance sign-off (before Phase 2D):** Moderation owner assignment, restricted staff reviewer DB roles & audit logging, formal report-evidence retention approval (provisional 30d), account-deletion handling policy, and backup/WAL restoration rehearsal + overdue-row alerting before scheduling `ChatPurge`.
4. **Access-token revocation window:** Existing logout revokes refresh-token families; already-issued access JWTs survive up to 900s (WebSocket sessions close at JWT expiry). Immediate global revocation requires a separate approved auth change.
5. **Local `.env` housekeeping (unrelated):** Remove stale `TICKET_VERIFY_BYPASS_BARCODE_MATCH=true` from local `.env` if still present.
