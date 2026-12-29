# WindowOrAisle API

[Phase 2A flight messaging API and operator guide](docs/phase-2a-chat.md)

Java 21 Spring Boot backend for WindowOrAisle. Implements Google OpenID Connect login, RS256 JWT access tokens with rotating HttpOnly refresh cookies, CSRF/Origin-protected auth endpoints, passenger profile completion, and atomic itinerary persistence with potential same-flight traveller search.

The HTTP server and PostgreSQL containers bind to the loopback interface (`127.0.0.1`) for local development.

## Local setup

Install a Java 21 JDK, Docker with the Compose plugin, and OpenSSL (for generating local JWT signing keys). Set `JAVA_HOME` to the JDK and run commands from the repository root. On Linux/macOS, run `chmod +x mvnw` if the wrapper lacks execute permission.

1. Copy `.env.example` to `.env`:
   - PowerShell: `Copy-Item .env.example .env`
   - Linux/macOS: `cp .env.example .env`
2. Replace placeholder database passwords in `.env` with simple unquoted values compatible with both Docker Compose and Java properties (e.g., random alphanumeric strings).
3. Configure Google Cloud OAuth 2.0 credentials (Web application):
   - Authorized redirect URI (assuming port 8080): `http://localhost:8080/login/oauth2/code/google`
   - Scopes: `openid`, `email`, `profile`
   - Set `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET` in `.env` (never commit `.env` or secrets).
4. Generate a local RS256 key pair (minimum 2048-bit) outside git tracking (for example in `./secrets/` and ensure it is ignored before creating):
   ```sh
   mkdir -p secrets
   openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out secrets/jwt-private.pem
   openssl rsa -in secrets/jwt-private.pem -pubout -out secrets/jwt-public.pem
   ```
   Point `JWT_PRIVATE_KEY` and `JWT_PUBLIC_KEY` at those files (e.g., `file:./secrets/jwt-private.pem` and `file:./secrets/jwt-public.pem`) and set `JWT_KEY_ID`.
   Note: `.gitignore` ignores `.env`; keep generated private keys outside the repository or add them to `.gitignore` before committing.
5. Start PostgreSQL: `docker compose up -d --wait db`.
6. Start the API:
   - Windows: `.\mvnw.cmd spring-boot:run`
   - Linux/macOS: `./mvnw spring-boot:run`
   - Base URL: `http://localhost:8080`
   - Stop PostgreSQL with `docker compose stop db`.

## Environment variables

| Variable | Required | Purpose |
| --- | --- | --- |
| `DB_URL` | Yes | JDBC URL for the development database (`jdbc:postgresql://127.0.0.1:5432/window_or_aisle`) |
| `DB_USERNAME`, `DB_PASSWORD` | Yes | Development database credentials |
| `TEST_DB_URL`, `TEST_DB_USERNAME`, `TEST_DB_PASSWORD` | Tests & `uat` | Isolated PostgreSQL connection for automated tests and the `uat` profile (no fallback to `DB_URL` / `DB_USERNAME` / `DB_PASSWORD`) |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | Yes | Google OAuth 2.0 Web application credentials (tests mock Google) |
| `FRONTEND_ORIGIN` | Yes | Trusted React origin for CORS, CSRF Origin validation, and OAuth redirects (e.g., `http://localhost:5173`) |
| `API_ORIGIN` | Yes | Trusted API origin (e.g., `http://localhost:8080`) |
| `JWT_PRIVATE_KEY` | Yes | Spring `Resource` path to PKCS#8 PEM RS256 private key (≥ 2048-bit) |
| `JWT_PUBLIC_KEY` | Yes | Spring `Resource` path to X.509 PEM RS256 public key matching the private key |
| `JWT_KEY_ID` | Yes | Key ID (`kid`) placed in issued JWT headers |
| `AUTH_COOKIE_SECURE` | No (`true`) | Set `false` **only** for local HTTP `localhost` development; must remain `true` under HTTPS in production |
| `SWAGGER_ENABLED` | No (`false`) | Set `true` locally to enable Swagger UI and OpenAPI JSON; keep `false` in production |
| `FLIGHT_DETAILS_API` | Optional | URL template for flight details lookup (`{Airline_code}`, `{flight_number}`, `{date(yyyy/MM/dd)}` or `{YYYY}/{MM}/{DD}`) used by `GET /api/v1/flights/search` |
| `FLIGHT_ROUTE_OPTIONS_API` | Optional | URL template for route lookup (`{origin}`, `{destination}`, `{date(yyyy/MM/dd)}`, formatted as `yyyy/MM/dd`; query params such as `carrierCode` are left untouched) used by `GET /api/v1/flights/search` |
| `AIRPORTS_IMPORT_ON_STARTUP` | No (`true`) | Automatically run idempotent airport CSV ingestion on startup |
| `AIRPORTS_CSV_PATH` | No (`classpath:data/airports.csv`) | Spring `Resource` path (`classpath:` or `file:`) to the UTF-8 OurAirports CSV dataset |
| `TICKET_VERIFY_MAX_FILE_BYTES` | No (`5242880`) | Maximum uploaded ticket file size (bytes) |
| `TICKET_VERIFY_MAX_PDF_PAGES` | No (`5`) | Maximum PDF page count accepted for barcode scanning |
| `TICKET_VERIFY_MAX_IMAGE_PIXELS` | No (`25000000`) | Maximum decoded image or rendered PDF page pixel count |
| `TICKET_VERIFY_SCAN_DPI` / `TICKET_VERIFY_RETRY_DPI` | No (`150` / `250`) | Initial and fallback PDF rendering DPI (capped by pixel limit) |
| `TICKET_VERIFY_SCAN_TIMEOUT_SECONDS` | No (`20`) | Maximum processing time per ticket scan |
| `TICKET_VERIFY_MAX_CONCURRENT_SCANS` | No (`4`) | Global concurrent barcode scan worker cap |
| `TICKET_VERIFY_RATE_LIMIT_PER_MINUTE` | No (`10`) | Per-user ticket verification attempts per minute |

## Database and Flyway migrations

Flyway applies versioned migrations automatically on startup, and Hibernate runs with `spring.jpa.hibernate.ddl-auto=validate`:

- `V1__create_user_profiles.sql` — `user_profiles` and `user_profile_interests` tables
- `V2__google_identity_and_refresh.sql` — nullable incomplete profile columns, Google identity columns with `UNIQUE (issuer, subject)`, and `refresh_tokens` table with family and expiry indexes
- `V3__itineraries.sql` — `itineraries` table with route/airline checks, generated `flight_key`, per-user uniqueness constraint, and partial discoverable matching index
- `V4__itinerary_user_index.sql` — `itinerary_user_idx` index on `itineraries(user_id)`
- `V5__user_roles.sql` — `role` column on `user_profiles` (`ADMIN`, `USER_FREE`, `USER_SUBSCRIBED`; default `USER_FREE`, preserved across repeat logins and profile updates)
- `V6__airports.sql` — `airports` table (`id`, unique 3-letter `iata_code`, nullable `icao_code`, `name`, `city`, `country_code`, `updated_at`) populated idempotently from `src/main/resources/data/airports.csv` (converted from the provided `airports_world` dataset, 1,166 valid 3-letter IATA airports)
- `V7__flight_instances_and_user_itinerary.sql` — `flight_instances` (unique natural key `(flight_number, departure_date, origin_airport, destination_airport)`) and `user_itinerary` (referencing `user_profiles(id)` UUID and `flight_instances(id)`, unique `(user_id, flight_id)`, status checks, and `idx_itinerary_flight_user (flight_id, user_id)`)
- `V8__nullable_flight_departure_at.sql` — makes `flight_instances.departure_at` nullable so date-only registrations succeed without a timestamp
- `V9__drop_legacy_itineraries.sql` — drops the retired legacy `itineraries` table (`DROP TABLE IF EXISTS itineraries;`)
- `V10__itinerary_barcode_verification.sql` — adds nullable `verification_method` (`BARCODE`) and extends `ck_verification_status` with `DOCUMENT_MATCHED`
- `V11__journey_discovery_and_intentions.sql` — adds `discovery_revision BIGINT NOT NULL DEFAULT 0` on `flight_instances` and `user_itinerary_intentions(itinerary_id, intention)` with allowed-value check constraint

Do not modify migrations already applied to shared environments; add a new versioned migration instead.

## Roles and admin promotion

Every new Google login is created with role `USER_FREE`. Valid values enforced by a database check constraint are `ADMIN`, `USER_FREE`, and `USER_SUBSCRIBED`.

- `role` is returned by `GET /api/v1/users/me` and `POST /api/v1/auth/refresh` (`user.role`), and embedded in the access JWT `roles` claim as `ROLE_ADMIN`, `ROLE_USER_FREE`, or `ROLE_USER_SUBSCRIBED` (mapped into Spring Security authorities).
- `role` is **never** returned in public traveller search results and cannot be changed via `PUT /api/v1/users/me/profile`.
- Subsequent Google logins never overwrite `role`.

To promote your own account after signing in once (no email is committed in the repo):

```sql
UPDATE user_profiles SET role = 'ADMIN' WHERE email = 'your-verified-email@example.com';
```

Role changes take effect in the access JWT on the next `POST /api/v1/auth/refresh`.

## Build and test

Start the isolated tmpfs PostgreSQL test database:

```sh
docker compose --profile test up -d --wait test-db
```

Run tests and package the application:

- Windows: `.\mvnw.cmd verify`
- Linux/macOS: `./mvnw verify`

Stop the test service with `docker compose --profile test stop test-db`. Automated tests run against PostgreSQL (`TEST_DB_*`), generate ephemeral RSA keys in memory/temp files, and mock Google's OIDC endpoints locally; real Google login requires valid `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET`.

## API endpoints

| Method | Path | Purpose | Access |
| --- | --- | --- | --- |
| `GET` | `/oauth2/authorization/google` | Start Google OIDC login (PKCE S256) | Public browser navigation |
| `GET` | `/login/oauth2/code/google` | OAuth callback; upserts user & sets `refresh_token` cookie, redirects to frontend | Public, state/nonce validated |
| `GET` | `/api/v1/auth/csrf` | Obtain cookie-backed CSRF token (`X-XSRF-TOKEN`) | Public |
| `POST` | `/api/v1/auth/refresh` | Rotate `refresh_token` cookie and return access JWT + current user JSON | Refresh cookie + CSRF + trusted `Origin` |
| `POST` | `/api/v1/auth/logout` | Revoke current refresh family and clear `refresh_token` cookie | Refresh cookie + CSRF + trusted `Origin` |
| `GET` | `/api/v1/users/me` | Current user profile fields (`age`, `gender`, `profession`, `interests`), `role`, and derived `profileCompleted` / `missingFields` | Bearer JWT |
| `PUT` | `/api/v1/users/me/profile` | Create/update authenticated user's profile | Bearer JWT |
| `GET` | `/api/v1/airports` | Public cached airport directory (`Cache-Control: public, max-age=86400`, content SHA-256 `ETag`, `If-None-Match` → `304`, HTTP compression enabled) | Public |
| `GET` | `/api/v1/flights/search` | Look up flight details (`airlineCode` + `flightNumber` + `departureDate`) or route options (`originAirport` + `destinationAirport` + `departureDate`) | Public |
| `GET` | `/api/v1/itineraries` | List the authenticated user's own itineraries across all statuses (`ACTIVE`, `COMPLETED`, `CANCELLED`), ordered by `departureDate DESC, departureAt DESC NULLS LAST, id DESC`, enriched with `intentions`, `discoveryClosesAt`, `discoveryCutoffBasis`, `discoveryOpen`, and batched `visibleTravellerCount` (`Cache-Control: private, no-store`) | Bearer JWT |
| `POST` | `/api/v1/itineraries` | Best-effort schedule resolution outside transaction, upsert `flight_instances`, and register hidden `UNVERIFIED` `user_itinerary` (`isVisible` forced `false`; duplicate returns `200`, cancelled returns `409`) | Bearer JWT + complete profile |
| `PATCH` | `/api/v1/itineraries/{id}/preferences` | Owner-only partial update for trip-specific `intentions` (up to 6 unique enum codes; `[]` clears) and/or `isVisible` (`false` allowed even after cutoff; `true` requires `ACTIVE`, open, and `DOCUMENT_MATCHED`/`VERIFIED`). Atomically increments `flight_instances.discovery_revision` and invalidates flight membership cache after commit (`Cache-Control: private, no-store`) | Bearer JWT + complete profile |
| `POST` | `/api/v1/itineraries/verify` | Upload ticket/boarding pass (`multipart/form-data`: `file`, `flightNumber`, `originAirport`, `destinationAirport`, `departureDate`, optional `isVisible=false`), scan barcodes locally (ZXing + PDFBox + Tika), resolve schedule best-effort outside transaction, parse single-segment IATA BCBP (`M1`), match the 4 flight fields (ignoring passenger name and PNR), and register/promote via shared service (`DOCUMENT_MATCHED` + `BARCODE` or `UNVERIFIED`). Cannot make a closed flight visible | Bearer JWT + complete profile |
| `GET` | `/api/v1/travellers?flightNumber=&departureDate=&originAirport=&destinationAirport=&limit=50&afterUserId=` | Discover eligible (`ACTIVE`, visible, `DOCUMENT_MATCHED`/`VERIFIED`) fellow travellers excluding self using two bounded Caffeine caches (revision-guarded flight membership snapshot expiring no later than `discoveryClosesAt` + reusable profile projections) and a global PostgreSQL CTE fallback for oversized flights. Returns `viewerAccess` (`PREVIEW`, `FULL`, `CLOSED`), `discoveryOpen`, `discoveryClosesAt`, `discoveryCutoffBasis`, `totalVisibleTravellers`. `PREVIEW` returns anonymous count only; `CLOSED` returns empty/zero; `FULL` returns synchronously ranked profiles ordered strictly by `sharedIntentions DESC, sharedInterests DESC, unsigned UUID ASC` (no numeric scores) and ranked-order UUID-anchor pagination (`409 DISCOVERY_CURSOR_STALE` if anchor no longer qualifies). (`Cache-Control: private, no-store`) | Bearer JWT + complete profile |

### Discovery cache & consistency properties

| Property | Default | Purpose |
| --- | --- | --- |
| `DISCOVERY_FLIGHT_CACHE_TTL_SECONDS` | `30` | Flight membership snapshot TTL (also capped by `discoveryClosesAt`) |
| `DISCOVERY_FLIGHT_CACHE_MAX_SIZE` | `1000` | Maximum cached open flights |
| `DISCOVERY_PROFILE_CACHE_TTL_SECONDS` | `300` | Reusable traveller profile projection TTL |
| `DISCOVERY_PROFILE_CACHE_MAX_SIZE` | `10000` | Maximum cached profile projections |
| `DISCOVERY_MAX_CACHED_FLIGHT_CANDIDATES` | `500` | Flights exceeding this count use the global PostgreSQL CTE ranking fallback |
| `DISCOVERY_PROFILE_BATCH_SIZE` | `200` | Bounded profile DB hydration batch size on cache miss |

Note: Any future database mutation affecting a flight's discovery membership, status, verification, intentions, visibility, or schedule timestamps must increment `flight_instances.discovery_revision` in the same transaction and publish `FlightDiscoveryInvalidationEvent` for after-commit cache eviction. Non-security profile edits may be briefly stale between commit and after-commit eviction of Cache 2; if multiple API replicas are introduced, add cross-replica profile invalidation. For legacy/null `departure_at` rows, cutoff uses start of `departureDate` in the origin airport's reliable IANA timezone (unambiguous single-zone countries) or `UTC+14` otherwise (`DATE_ONLY` basis).

### Error codes

- `401` `AUTHENTICATION_REQUIRED` — missing/invalid bearer JWT or refresh credential
- `403` `PROFILE_INCOMPLETE` — profile missing one or more required fields (`missingFields` included)
- `403` `CSRF_INVALID` — missing/invalid CSRF token or untrusted `Origin` on cookie-authenticated auth POSTs
- `400` `VALIDATION_ERROR` — invalid request body, preference patch, malformed UUID cursor, itinerary fields, or pagination
- `404` `ITINERARY_NOT_FOUND` — itinerary does not exist or is not owned by the caller
- `409` `ITINERARY_CANCELLED` — prior registration for this flight was cancelled and is not silently reactivated
- `409` `ITINERARY_NOT_VERIFIED` — ticket details must be matched before enabling discovery visibility
- `409` `TRIP_DISCOVERY_CLOSED` — discovery has closed for this trip (intentions edits and enabling visibility are rejected; hiding remains allowed)
- `409` `DISCOVERY_CURSOR_STALE` — pagination anchor user is no longer eligible; restart discovery from page one without `afterUserId`
- `413` `FILE_TOO_LARGE` — ticket upload exceeds 5 MB or image/PDF page exceeds pixel cap
- `415` `UNSUPPORTED_FILE_TYPE` — uploaded file content is not PDF, PNG, or JPEG
- `429` `RATE_LIMITED` — per-user verification attempt limit exceeded
- `502` `FLIGHT_PROVIDER_ERROR` / `503` `FLIGHT_PROVIDER_UNAVAILABLE` — upstream flight provider failure or missing URL configuration
- `503` `PROCESSING_UNAVAILABLE` — ticket scanner busy or timed out
- `500` `INTERNAL_ERROR` — unexpected failure (no stack traces or internal details)

## React login, profile completion, and pending-form flow

1. **Before login:** A user enters `originAirport`, `destinationAirport`, `departureAt`, `airlineCode`, and optional `flightNumber` in React. When they click **Search Fellow Travellers**, save only the non-sensitive travel form draft (never tokens) in React state or temporary browser storage if needed across the redirect.
2. **Start Google login:** If no in-memory access JWT exists (or refresh returns 401), navigate the browser to `GET http://localhost:8080/oauth2/authorization/google`.
3. **Callback redirect:** The backend exchanges the authorization code server-side, atomically upserts the local user (`user_profiles`) and initial refresh-token hash, invalidates the temporary OAuth session, sets the HttpOnly `refresh_token` cookie scoped to `/api/v1/auth`, and redirects to:
   - `${FRONTEND_ORIGIN}/login/complete` on success (no tokens in URL)
   - `${FRONTEND_ORIGIN}/login/error` on failure (no tokens or sensitive error details)
4. **Complete login in React:** On `/login/complete` (and on app reload / token expiry):
   - Call `GET /api/v1/auth/csrf` with `credentials: "include"`.
   - Call `POST /api/v1/auth/refresh` with `credentials: "include"` and the returned CSRF header (`X-XSRF-TOKEN`).
   - Store `accessToken` **only in memory** (never `localStorage` or `sessionStorage`). The rotated refresh token stays solely in the HttpOnly cookie and never appears in JSON.
   - Coordinate concurrent refresh calls so only one rotation request runs at a time; on a 401 from a business API, refresh once and retry the failed request at most once.
5. **Profile gate:** Check `user.profileCompleted` from the refresh response (or `GET /api/v1/users/me`). All five fields (`name`, `age`, `gender`, `profession`, and at least one nonblank `interests` entry) are required. If incomplete, route to the profile completion form, keep the pending travel draft, and submit `PUT /api/v1/users/me/profile`.
6. **Register and discover travellers:** Once `profileCompleted` is `true`, restore the pending travel draft, call `POST /api/v1/itineraries` (with `isVisible: true` if opting in to discovery) and `GET /api/v1/travellers` with `Authorization: Bearer <accessToken>` (no CSRF header needed on bearer-only endpoints). Clearly inform the user that opting in makes their itinerary discoverable to other travellers on the same flight and that registrations are `UNVERIFIED` (no booking verification).
7. **Logout:** Call `GET /api/v1/auth/csrf` (if needed) then `POST /api/v1/auth/logout` with `credentials: "include"` and `X-XSRF-TOKEN`, and clear the in-memory access token. Existing access JWTs remain valid until their 15-minute expiry.

Note on cookies: Production uses HTTPS with `AUTH_COOKIE_SECURE=true`, `HttpOnly`, `SameSite=Lax`, and `Path=/api/v1/auth`. For local HTTP testing on `localhost`, set `AUTH_COOKIE_SECURE=false` and prefer same-site origins (`localhost` for both frontend and API).

## Swagger UI

With `SWAGGER_ENABLED=true`:
- Swagger UI: `http://localhost:8080/swagger-ui/index.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`

Security is never disabled for Swagger. To call protected endpoints from Swagger UI:
1. Complete browser login (`http://localhost:8080/oauth2/authorization/google`) so your browser holds the HttpOnly `refresh_token` cookie.
2. Open Swagger UI on the trusted `API_ORIGIN` (e.g., `http://localhost:8080/swagger-ui/index.html`) and click **Authorize** (or an endpoint padlock). When unauthorized, [auto-auth.js](src/main/resources/swagger/auto-auth.js) (enabled only when `SWAGGER_ENABLED=true`) automatically:
   - Fetches `GET /api/v1/auth/csrf` if `localStorage["woa_csrf_token"]` is not already stored (and refreshes it once if `POST /api/v1/auth/refresh` returns `403`),
   - Calls `POST /api/v1/auth/refresh` with credentials and `X-XSRF-TOKEN`,
   - Authorizes Swagger's `applicationJwt` bearer scheme in memory only (the access JWT is never stored in `localStorage`).
3. If no valid refresh cookie is present (`401`), Swagger falls back to the normal modal where you can paste an application `accessToken` manually (Google access/ID tokens are rejected) or follow the Google sign-in link.

## Pre-launch scope notes

This milestone does not include chat, PNR lookup, external flight verification, Redis, Kafka, or AI matching. Before public launch, add itinerary discovery withdrawal/deletion, rate limiting / abuse controls (`429 RATE_LIMITED`), privacy notice and retention policies, and confirm age eligibility rules.
