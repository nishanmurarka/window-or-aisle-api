# Flight chat API and operations

Chat runs in the API process and uses the existing PostgreSQL database. It defaults to disabled (`CHAT_ENABLED=false`). Enable with `CHAT_ENABLED=true` in an isolated test environment. Configuration changes take effect on restart. Keep one API replica until event routing, quotas, and connection budgets are shared.

## REST client contract

All routes below are relative to `/api/v1`. Supply the existing bearer access token and a complete profile. Responses on chat routes use `Cache-Control: no-store`. IDs for users, conversations, and client operations are UUIDs. Treat message IDs, flight IDs, sequences, and counts as decimal strings. Timestamps are UTC ISO 8601 instants. Display names, previews, and message bodies are plain text — render with text nodes only (no HTML/markdown rendering or link previews).

| Method and route | Request | Response |
| --- | --- | --- |
| `POST /conversations` | `flightId`, `recipientUserId`, `clientMessageId`, `text` | `201` with conversation and message. Exact replay returns `200`. |
| `POST /conversations/{id}/messages` | `clientMessageId`, `text` | Same envelope. First recipient reply activates the conversation. |
| `GET /conversations` | optional `filter`, `cursor`, `limit` | `items`, `hasMore`, `nextCursor`. Filters: `INCOMING`, `OUTGOING`, `ACTIVE`, `HISTORY`. Omit filter for open inbox (`INCOMING`, `OUTGOING`, `ACTIVE`). |
| `GET /conversations/{id}` | — | Peer, flight, preview, `effectiveStatus`, `canSend`, `canReply`, `expiresAt`, `purgeAt`, `latestSequence`, `unreadCount`. |
| `GET /conversations/{id}/messages` | `beforeSequence` or `afterSequence`, `limit` | `messages` page and `latestSequence`. Latest/older pages descend by sequence; catch-up (`afterSequence`) pages ascend. |
| `PATCH /conversations/{id}/read` | `throughSequence` | `204`. Monotonically advances caller's marker through a committed sequence. Sending a reply does not acknowledge earlier incoming text. |
| `PATCH /conversations/{id}/ignore` | — | `204`. Recipient only, pending only, idempotent. No notification to initiator. |
| `GET /conversations/unread-summary` | — | `unreadMessages` (active only, excluding self) and `incomingRequests` (actionable pending intros). Add once for the navigation badge. |
| `POST /users/{userId}/block` or `/unblock` | — | `204`. Global across flights. Closed conversations stay closed after unblock. |
| `GET /users/me/blocks` | optional `cursor`, `limit` | Owner's blocked user UUIDs in ascending order. |
| `POST /conversations/{id}/reports` | `reason`, optional `description`, optional `messageId` | `201`. Reasons: `HARASSMENT`, `SPAM`, `SAFETY`, `OTHER`. Only a selected peer message from this conversation is accepted as evidence. |

Example introduction request:

```json
{"flightId":"42","recipientUserId":"27431013-a6f3-4309-9444-d2c2e910f47b","clientMessageId":"fbad744b-e257-41a9-a000-f75349ac9071","text":"Would you like to meet for coffee before boarding?"}
```

The response `message` contains `id`, `senderId`, `sequence`, `clientMessageId`, `text`, and `createdAt`. Sequence starts at `"1"`. Reuse the same `clientMessageId` across ambiguous network retries. Same key with different normalized text returns `409 IDEMPOTENCY_KEY_REUSED`. A second non-replay intro returns `409 CONVERSATION_EXISTS` with `conversationId` when authorized (generic `404 TRAVELLER_UNAVAILABLE` when blocked/unavailable). Pending initiator sends return `409 AWAITING_REPLY`. Hidden senders receive `409 TRIP_VISIBILITY_REQUIRED`.

Error codes: `400 VALIDATION_ERROR` / `INVALID_CURSOR`, `401 AUTHENTICATION_REQUIRED`, `403 PROFILE_INCOMPLETE`, `404 CONVERSATION_NOT_FOUND` / `TRAVELLER_UNAVAILABLE`, `409 TRIP_DISCOVERY_CLOSED` / `TRIP_VISIBILITY_REQUIRED` / `AWAITING_REPLY` / `CONVERSATION_CLOSED` / `CONVERSATION_EXISTS` / `IDEMPOTENCY_KEY_REUSED`, `413 FILE_TOO_LARGE` (>16 KiB JSON), `429 RATE_LIMITED` (`Retry-After`), `503 CHAT_UNAVAILABLE` / `PROCESSING_UNAVAILABLE` (`Retry-After`). Constraint violations and programming errors are not masked as retryable `503`.

Pages default to 30 (max 100). Merge inbox pages by conversation ID and refresh page 1 after changes because `lastMessageAt` ordering is mutable. Message cursors are exclusive; advance using the last contiguous sequence when catching up.

### Discovery integration & anonymous counts

`FULL` responses from `GET /api/v1/travellers` exclude blocked pairs before ranking, counting, and pagination (in both the cached membership path and the oversized SQL fallback path), and include batched `relationshipStatus` (`NONE`, `OUTGOING_PENDING`, `INCOMING_PENDING`, `ACTIVE`, `UNAVAILABLE`) with zero per-traveller queries or personalized caching. `PREVIEW` and `CLOSED` responses return `travellers: []` with no per-user relationship status. Phase 1 anonymous aggregate counts on `PREVIEW` and itinerary cards remain flight-wide eligible visible counts (not block-adjusted) so individual blocks or hidden status cannot be inferred from count deltas on non-full views.

## Private live hints (WebSocket + STOMP)

Upgrade to `wss://<api-origin>/api/v1/ws` (local dev: `ws://127.0.0.1:<port>/api/v1/ws`) with the exact configured `FRONTEND_ORIGIN`. Use native STOMP 1.2 (no SockJS, no query-string token). The HTTP upgrade carries no authentication. On `CONNECT`, send a single native **case-sensitive** header `Authorization: Bearer <access-token>`. The server validates JWT signature/issuer/audience/subject/expiry and complete profile, strips the header, checks per-user live tab caps, and binds the user UUID to the session. Cookie-based CSRF enforcement on `/api/v1/auth/**` remains unchanged; chat uses bearer auth only on `CONNECT` with no cookie inference and no client `SEND` destinations.

Subscribe to exactly `/user/queue/chat-events`. Server frames contain only:

```json
{"version":1,"type":"CHAT_CHANGED"}
```

No message text, peer details, flight ID, conversation ID, token, or block reason is sent over WebSocket. Hints are emitted **after commit** via a bounded non-blocking executor for:
- new introductions, replies/messages, read-marker advances, ignores, and blocks (self only on block so the target is not tipped off);
- flight schedule enrichment (`PENDING` and `ACTIVE` participants on that flight);
- itinerary visibility changes (`PENDING` participants for that user on that flight);
- itinerary verification/membership changes (`PENDING` and `ACTIVE` participants for that user on that flight).

A full queue, slow client, server crash, or broker outage can drop a hint — REST is always authoritative.

Client reconciliation protocol (Phase 2B):
1. Subscribe to `/user/queue/chat-events` **before** fetching.
2. Fetch inbox, unread summary, and open conversation catch-up (`afterSequence`).
3. If any hint arrives during a fetch, mark dirty and re-fetch once after completion.
4. Deduplicate by server `id` / `sequence` and match optimistic sends by `clientMessageId`.
5. On sequence gaps, fetch missing ranges via `afterSequence` until caught up; do not advance past gaps.
6. Refresh on tab focus and every 30–60s with jitter while foregrounded.
7. On close, refresh JWT via `/api/v1/auth/refresh` and reconnect with exponential backoff + jitter up to 30s. Server restarts drop all sockets. Logout should disconnect every local tab (existing access JWTs remain valid until their 900s expiry; sockets close automatically at JWT expiry).

## Persistence, locking, and privacy

- Pair advisory lock (`hashtextextended('chat/' || low || '/' || high, 724197)`) serializes intros, blocks, and sends across flights. Next locks: flight `FOR SHARE`, ordered `user_itinerary` / `user_profiles` `FOR SHARE`, then `conversations` `FOR UPDATE`. Phase 1 paths keep flight → itinerary order and never acquire pair locks after flight locks.
- `lock_timeout` and `statement_timeout` use parameterized `set_config(..., true)`. Transactions cap at 5s.
- Active chat ends at trustworthy scheduled arrival + 24h; history ends at arrival + 7d. Without trustworthy arrival (missing or earlier than departure), sending stops at discovery cutoff and history expires 7d after cutoff. Schedule enrichment shortens stored deadlines via `least(...)` and never extends them.
- `V12__flight_chat.sql` is additive and untouched (`V1`–`V11` untouched). No `V13` migration was needed.
- `ChatPurge.purgeBatch()` deletes up to 100 overdue conversations and 100 overdue reports per transaction with `SKIP LOCKED`, emits split Micrometer delete counters, records duration and oldest-overdue lag, and logs a sanitized summary only. **It is not scheduled in Phase 2A** (activation belongs to Phase 2D).
- No public report-reading endpoint exists. Reports copy only the selected peer message (`ON DELETE` independent of conversation cascade) with a provisional 30-day retention window.

## Configuration defaults

| Property | Env var | Default |
| --- | --- | --- |
| `chat.enabled` | `CHAT_ENABLED` | `false` |
| `chat.concurrent-requests` | `CHAT_CONCURRENT_REQUESTS` | `4` |
| `chat.max-sockets` | `CHAT_MAX_SOCKETS` | `500` |
| `chat.tabs` | `CHAT_MAX_TABS_PER_USER` | `4` |
| `chat.connect-checks` | `CHAT_MAX_CONNECT_CHECKS` | `4` |
| `chat.max-keys` | `CHAT_RATE_LIMIT_MAX_KEYS` | `20000` |
| `chat.trusted-proxies` | `CHAT_TRUSTED_PROXIES` | `127.0.0.1/32,::1/128` |
| `chat.intro-length` / `message-length` | `CHAT_INTRO_LENGTH` / `CHAT_MESSAGE_LENGTH` | `300` / `2000` |
| `chat.active-hours` / `history-days` / `report-days` | `CHAT_ACTIVE_HOURS` / `CHAT_HISTORY_DAYS` / `CHAT_REPORT_DAYS` | `24` / `7` / `30` |
| `chat.intros-per-hour` / `intros-per-minute` | `CHAT_INTROS_PER_HOUR` / `CHAT_INTROS_PER_MINUTE` | `10` / `3` |
| `chat.messages-per-minute` / `messages-per-second` | `CHAT_MESSAGES_PER_MINUTE` / `CHAT_MESSAGES_PER_SECOND` | `30` / `5` |
| `chat.reads-per-minute` / `moderation-per-hour` | `CHAT_READS_PER_MINUTE` / `CHAT_MODERATION_PER_HOUR` | `60` / `5` |
| `chat.upgrades-per-minute` | `CHAT_UPGRADES_PER_MINUTE` | `60` |
| `chat.queue-capacity` / `heartbeat-millis` | `CHAT_QUEUE_CAPACITY` / `CHAT_HEARTBEAT_MILLIS` | `256` / `15000` |
| `chat.lock-millis` / `statement-millis` | `CHAT_LOCK_MILLIS` / `CHAT_STATEMENT_MILLIS` | `2000` / `4000` |

### Caddy reverse proxy & trusted client IPs

`server.forward-headers-strategy` is explicitly `none`. `TrustedClientIpResolver` inspects `X-Forwarded-For` right-to-left **only** when the immediate TCP peer belongs to `CHAT_TRUSTED_PROXIES`; arbitrary client-supplied `X-Forwarded-For` headers from untrusted peers are ignored. Never set `0.0.0.0/0`.

- When Caddy runs on host loopback, keep the default `127.0.0.1/32,::1/128`.
- When Caddy runs in a Docker bridge network, set `CHAT_TRUSTED_PROXIES` to Caddy's exact subnet/IP (e.g. `127.0.0.1/32,::1/128,172.18.0.0/16`).
- In the Caddyfile, route `/api/v1/ws` directly to the API container before any SPA fallback so WebSocket `101 Switching Protocols` upgrades succeed over `wss://`. Caddy automatically forwards `X-Forwarded-For` and streams WebSocket connections.

## Observability (Spring Boot Actuator + Micrometer)

- Exposed web endpoints: `health` and `metrics` only (`management.endpoint.health.show-details: never`).
- Liveness (`/actuator/health/liveness`) checks `livenessState` only (DB outage does not trigger container restart storms).
- Readiness (`/actuator/health/readiness`) checks `readinessState` and `db`.
- `/actuator/health`, `/actuator/health/liveness`, and `/actuator/health/readiness` are public with zero details; `/actuator/metrics` and `/actuator/metrics/**` require authenticated `ROLE_ADMIN`; all other `/actuator/**` endpoints are denied.
- Low-cardinality Micrometer meters (no user/flight/conversation/payload tags):
  - `chat.messages.written`, `chat.messages.replayed`, `chat.admission.rejected`
  - `chat.events.dropped` (`reason=queue_full|dispatch_failed`), `chat.events.queue.size`
  - `chat.ws.handshakes.rejected`, `chat.ws.sessions.expired`, `chat.ws.sessions.raw`, `chat.ws.sessions.authenticated`, `chat.ws.subscriptions.active`
  - `chat.ws.executor.inbound.queue`, `chat.ws.executor.outbound.queue`, `chat.ws.executor.rejected` (`channel=inbound|outbound`)
  - `chat.rest.duration` (p50/p95/p99), `chat.db.errors` (`kind=transient`)
  - `chat.purge.deleted` (`table=conversations|user_reports`), `chat.purge.duration`, `chat.purge.overdue.seconds`

## Operator checks & rollback

- Set `chat.concurrent-requests` strictly below Hikari `maximum-pool-size` (`DB_POOL_MAX`, default 10) to reserve capacity for auth, discovery, and ticket verification.
- On reconnect storms or overload: lower socket/admission caps or set `CHAT_ENABLED=false` and restart; clients recover over REST.
- On DB outage: liveness stays UP, readiness drops DOWN, writes fail closed with `503` + `Retry-After: 5`; retry writes with the original `clientMessageId`.
- Roll back safely to the previous compatible image while leaving additive `V12` in place (do not run destructive schema rollbacks).
- Never log JWTs, STOMP frames, message bodies, user names, tickets, or report evidence.

## Remaining external gates (NOT completed or passed locally)

The following require staging/UAT environments or product/privacy sign-off and **must not** be marked complete until executed:
- Caddy `wss://` upgrade smoke check, TLS validation, SPA-fallback exclusion, and container-replacement reconnect verification on GCP VM / UAT.
- Staged load ramp (25, 100, 250, 500 concurrent sockets) with mixed discovery/auth/OCR/chat load, reconnect bursts, and 30–60 minute soak + disconnect heap-cleanup verification.
- Measurement of warm REST p95 (<300 ms goal) and same-network live hint p95 (<500 ms goal) on staging hardware.
- Moderation owner assignment, restricted staff reviewer DB roles & audit logging, formal report-evidence retention approval (provisional 30d), and account-deletion handling policy.
- Backup/WAL restoration rehearsal and overdue-row alerting before enabling scheduled `ChatPurge` in Phase 2D.
- Immediate global access-token revocation on logout (retained existing 900s access JWT architecture; separate approved auth change if ever required).
