# External-review fixes C — AI refactor, Groq, README, licence (2026-12-15)

- **AI service split:** the ~2,800-line AiRecommendationService is now orchestration plus IntentParser, PolicyReplies, ReplyFormatter, ChatSessionStore and GroqPhraser components (delegating facade keeps the public API; 58/58 eval flows unchanged).
- **Groq wired honestly:** with a key configured, Groq rephrases search replies only — validated that every price/rating/number survives, plain text enforced, 3s timeout, deterministic fallback. Booking/policy/state never reach the LLM. Without a key, fully deterministic.
- **README** updated to match (anonymous chat curl works via optional-auth, Groq scope stated, test count, licence) and **MIT LICENSE** added.

# External-review fixes B — gateway/auth/timezone (2026-12-15)

- **JWT secret:** public compose fallback removed; compose refuses to start without `JWT_SECRET`, app config has no default, and the old fallback value is on the forbidden-secrets list in both auth-service and gateway.
- **Timezone:** `TZ=Asia/Kolkata` on every compose service (booking logic also uses an IST Clock — see fixes A).
- **Login rate limit behind Caddy:** `X-Forwarded-For` honoured only from configured trusted proxies (`TRUSTED_PROXIES`, set to the compose network in prod); direct clients cannot spoof it. Per-client login buckets in production.
- **AI chat auth:** `POST /ai/chat` is optional-auth at the gateway — anonymous describe-only, valid token carries identity for booking, identity headers stripped when anonymous.

# External-review fixes A — booking/payment correctness (2026-12-15)

- **Late capture auto-refund:** payment completing after hold expiry (verify or webhook) now refunds in full automatically, idempotently, records REFUNDED state and publishes the refund event. Money is never kept without a booking.
- **IST clock:** booking/payment wall-clock logic uses an injected `Clock` in Asia/Kolkata (refund windows, holds, past-slot checks), not container-local time.
- **Concurrent cancels:** booking row lock (`SELECT ... FOR UPDATE`) serialises cancel/confirm/webhook transitions; refund carries a stable idempotency reference; a second cancel returns the existing result with no second refund. Proven by a real-DB race test.
- **Closed venue / past slot:** create rejects slots outside arena open/close hours and slots already started (IST).
- **Availability includes live holds:** held slots no longer show as free; expired holds still block nothing.

# CHANGES — SWE-intern hardening pass (2026-11-11)

Everything below was done locally in this checkout. **Nothing was pushed
to GitHub.** Audit findings are from reading the source as committed at
`6039324 "Update ci.yml"`; every fix lists the file, what was wrong, and
what changed.

## 0. Toolchain installed in this VM

| Tool | How | Result |
| --- | --- | --- |
| OpenJDK 21.0.13 | `apt-get install -y openjdk-21-jdk` | `java -version` → openjdk 21.0.13.0.3 |
| Maven 3.8.7 | `apt-get install -y maven` | Works for nothing here (see proxy note) |
| Maven 3.9.9 | tarball from `archive.apache.org` → `/opt/apache-maven-3.9.9`, symlinked as `mvn399` | **The working Maven** |
| Node 24 | already present | `node --check frontend/app.js` |
| Docker 29.1.3 | `apt-get install -y docker.io` | Installed, **cannot run** (see below) |

**Maven + egress proxy (the first real bug found):** this VM reaches the
internet through a proxy at `hatch-egress-proxy:3128`. Maven ignores the
proxy env vars, and the proxy hostname resolves to IPv4 first (where port
3128 is not the proxy) and IPv6 second (where it lives). Two fixes, both
in the repo/VM now:

- `/root/.m2/settings.xml` (chmod 600) generated from the VM's own
  `HTTPS_PROXY` env var — proxy host/port/username/password. **The proxy
  password rotates**: the value written into settings.xml differed from
  the env var ~40 minutes later, so regenerate this file from the
  current env if downloads start failing with `407` again. Never put
  the password in the repo.
- `.mvn/maven.config` in the repo with `-Djava.net.preferIPv6Addresses=true`,
  so `mvn test` picks the fix up automatically.
- Maven 3.8.7 fails against this proxy even with both fixes
  (`407 Proxy Authentication Required` / invalid HTTP response);
  **Maven 3.9.9 works**. Use `mvn399` (or any Maven ≥ 3.9) in this VM.

**Docker cannot run in this VM:** `dockerd` fails with
`Failed to create bridge docker0 via netlink: operation not permitted`
(even with `--iptables=false`) — the VM has no NET_ADMIN capability, so
no bridge network can be created. `docker compose up` was therefore
**never run or verified here**. It must be run on Ajey's machine.

## 1. Why the app was not working

Each root cause, the evidence, and the fix. (Frontend details also in
`frontend/README.md`.)

| # | Root cause | Evidence | Fix |
| --- | --- | --- | --- |
| 1 | **Frontend called `GET /arenas` with no token** → gateway 401 → the catch block set `isDemoMode = true` and showed fake arenas. On a fresh load the app *always* showed fake data, even with the backend running | Old `checkBackendAvailability()` / `loadArenas()` sent no `Authorization` header; `MOCK_ARENAS` rendered instead | `GET /arenas/**` is now public at the gateway (read-only discovery; `POST`/`PUT`/`DELETE` still need a token), and the rewrite sends the JWT on every protected call |
| 2 | **Login response shape wrong** — frontend read `data.user`; the API returns a flat `{userId, token, email, name, role, expiresIn}`. `currentUser` became `undefined`, so the user looked logged out after a "successful" login | Old `handleAuthSuccess(data.user, data.token)`; `LoginResponse` has no `user` field | Rewrite reads the flat response; `userId` was also added to `LoginResponse` (`auth-service/.../dto/AuthDTOs.java`) so the frontend never has to parse the JWT |
| 3 | **Booking sent `bookingDate`; the API expects `date`** — Jackson ignored the unknown field, `date` was null, `@NotNull` failed → **400 on every real booking** | `CreateBookingRequest.date` vs old frontend body | Rewrite sends `date` |
| 4 | **Booking history read fields that don't exist** (`bk.bookingDate`, `bk.arenaName`) — every row showed `undefined` / "Premium Arena" | `BookingResponse` has `date`, no arena name | Rewrite uses `date` and looks the arena name up by id |
| 5 | **Search offered sports the backend doesn't have** (BASKETBALL/TENNIS/SWIMMING) → 500 from `Arena.Sport.valueOf` | `Arena.Sport` = `FOOTBALL \| BADMINTON \| BOTH` | Sport filter now only offers FOOTBALL/BADMINTON; invalid sport values are also a 400 now, not a 500 (arena `GlobalExceptionHandler`) |
| 6 | **Radius slider collected but never used**; `/arenas/nearby` never called | `search-radius` value read nowhere in old `app.js` | Slider removed (nearby needs lat/lng; the app has no geolocation) |
| 7 | **AI chat posted without a token** → 401 → silent fallback to a hardcoded local reply, so the AI "worked" only as a fake | Old `sendChatMessage()` had no auth header | Rewrite sends the token and shows a "local engine" note when `fallback: true` |
| 8 | **Demo mode masked every failure** — any fetch failure (including 401) meant "backend offline", with a mock login (`mock-jwt-token`, fake user id 99) and fake localStorage bookings | `isDemoMode`, `MOCK_SLOTS`, `MOCK_ARENAS` in old `app.js` | Demo mode deleted entirely. Backend-down now shows a red banner (`/actuator/health` check on load) and the real error |
| 9 | **No CORS on the gateway** — a browser frontend's `fetch` calls were blocked outright | Gateway `application.yml` had no CORS config | `spring.cloud.gateway.globalcors` added (dev-only, all origins — restrict before deployment) |
| 10 | **Register sent roles the backend doesn't recognise** (`ROLE_USER` / `ROLE_OWNER`) — owners silently became players | `RegisterRequest.role` accepts `PLAYER` / `ARENA_OWNER` | Form now sends `PLAYER` / `ARENA_OWNER`; backend also defaults a null/unrecognised role to `PLAYER` instead of throwing NPE |
| 11 | **Login prefilled with a user that doesn't exist** (`user@arenafinder.com`; seed users are `player@arena.com` / `owner@arena.com`) | `arena-service/.../data.sql` | Prefill changed to `player@arena.com`, with a demo-account hint |
| 12 | **Slots hardcoded 07:00–22:00 regardless of arena hours; `calculateEndTime` wrapped past midnight** (end < start for late slots) | Old `MOCK_SLOTS`, `calculateEndTime` `% 24` | Slots are generated from each arena's real open/close times; a slot is only offered when the whole duration fits before closing |
| 13 | **Gateway set no `JWT_SECRET` in compose** — it fell back to the repo's placeholder secret while auth-service used a different literal, so tokens could not verify (and the gateway now fails fast on placeholder secrets) | Old `docker-compose.yml` (auth-service had a literal, gateway had nothing) | Both services now read `JWT_SECRET` from `${JWT_SECRET:-<dev default>}` in compose |
| 14 | **`SPRING_PROFILES_ACTIVE: docker` in compose, but no `application-docker.yml` exists anywhere** — a profile that configures nothing | No `application-docker.yml` in any service | Removed from compose (services read env vars directly) |

**What was verified by actually running/serving:** full Maven build +
48 unit tests (see §5); `node --check frontend/app.js`; the frontend
served over `python3 -m http.server` (index/app.js/style.css all HTTP
200); every `fetch` URL in the new `app.js` checked against the real
controller routes (`/auth/login`, `/auth/register`, `/arenas`,
`/bookings`, `/bookings/my`, `/bookings/{id}/cancel`, `/ai/chat`,
`/actuator/health`).

**What still needs Ajey's machine (Docker/Kafka/Postgres):** `docker
compose up` end-to-end (all services + DBs + Kafka + frontend on
:3000), a real login → search → book → my-bookings → cancel click-
through in a browser, the Kafka event arriving in the notification
service's log, and the AI chat with a real `GROQ_API_KEY`.

## 2. Backend bugs fixed

### Booking (correctness — the worst bugs)

- `booking-service/.../service/BookingService.java` — **double-booking:**
  overlap check only rejected an exact start-time match, so 10:00–12:00
  and 11:00–13:00 both succeeded. Now `existsOverlappingBooking()`
  (`existing.startTime < new.endTime AND existing.endTime > new.startTime`,
  `CONFIRMED` only) + `@Transactional(isolation = SERIALIZABLE)`.
- Same file — **price hardcoded to `0.0`**: now `pricePerHour × hours`,
  rounded to 2 decimals.
- Same file — **arena never verified**: booking arena #999999 worked.
  Now verified via `ArenaClient` (REST, never the arena DB); Arena
  Service down → 503, fail closed.
- Same file — **no date/time validation**: past dates, end ≤ start,
  malformed times accepted. Now `@FutureOrPresent` + `HH:mm` pattern
  on the DTO and end > start in the service.
- Same file — **cancelling an already-cancelled booking returned 200**:
  now 409 (`BookingAlreadyCancelledException`).
- Same file — used `jakarta.transaction.Transactional`; now Spring's
  `@Transactional`.
- `booking-service/.../repository/BookingRepository.java` — exact-start
  check replaced by the overlap JPQL query.
- `booking-service/.../service/ArenaClient.java` (new) — `RestArenaClient`
  (Spring `RestClient`, `${arena-service.url:http://localhost:8082}`);
  404 → empty, other failures → 503.
- `booking-service/.../service/BookingEventPublisher.java` (new) —
  `KafkaBookingEventPublisher`, topic `booking-events`, keyed by arena
  id, JSON `BOOKING_CREATED` event.
- `booking-service/.../exception/BookingException.java` — added
  `ArenaNotFoundException` (404), `BookingAlreadyCancelledException`
  (409), `ArenaServiceUnavailableException` (503); handler updated.
- `booking-service/.../dto/BookingDTOs.java` — `@FutureOrPresent` on
  date, `@Pattern HH:mm` on times.

### Auth / JWT

- `auth-service/.../service/JwtUtil.java` (rewritten) — secret bytes are
  now UTF-8 (was platform default charset); `requireStrongSecret()`
  rejects null/blank, < 32-byte, or well-known placeholder secrets
  (`local-dev-secret-must-be-at-least-32-characters-long`,
  `dev-secret-change-me-in-production`, `change-me`, `secret`) and
  expiry ≤ 0 — at startup, not at first login.
- `auth-service/.../service/AuthService.java` — removed login debug INFO
  logs (`=== LOGIN DEBUG ===`, email, email length) and the double
  `passwordEncoder.matches()` call; emails normalised to lowercase on
  login/register; null-safe `parseRole()` (missing/unrecognised → PLAYER);
  `validate()` catches `NumberFormatException` → 401 (was 500).
- `auth-service/.../controller/AuthController.java` — dead commented-out
  `/generate-hash` endpoint removed.
- `auth-service/.../dto/AuthDTOs.java` — `LoginResponse` now includes
  `userId`.

### Gateway

- `api-gateway/.../filter/JwtAuthFilter.java` (rewritten) — full
  `Authorization` header no longer logged (token leak); client-supplied
  `X-User-Id`/`X-User-Role` headers are removed before the gateway sets
  them from the verified token (the old append let a spoofed header
  reach downstream services); public routes matched exactly (the old
  `startsWith` made `/auth/login-evil` public); same strong-secret
  validation as `JwtUtil`; `GET /arenas/**` is public read-only
  discovery (see §1.1).
- `api-gateway/src/main/resources/application.yml` — added global CORS
  (dev-only, all origins — restrict before deployment).
- `api-gateway/pom.xml` — Lombok override `1.18.36` → `${lombok.version}`
  (parent pins `1.18.46`).

### Arena

- `arena-service/.../service/ArenaService.java` — `createArena` now
  takes a role and rejects non-`ARENA_OWNER` (any authenticated user
  could create arenas); `validateCoordinates()` (lat −90..90, lng
  −180..180) and `validateTimes()` (HH:mm, close after open);
  `getArenasNearby` validates coordinates/radius (0–500 km) and its sport
  filter now includes `BOTH` arenas for any sport filter;
  `updateArena` validates price/coordinates/times on partial updates.
- `arena-service/.../controller/ArenaController.java` — passes the
  `X-User-Role` header to `createArena`; sport query param is now
  case-insensitive in both branches.
- `arena-service/.../dto/ArenaDTOs.java` — fixed wrong validation
  messages (`"user must be over 100 words"` on a name field, etc.);
  proper ranges (`@DecimalMin/Max` on lat/lng, `@Min(1)` on price);
  `UpdateArenaRequest` now has validation (had none).
- `arena-service/.../exception/GlobalExceptionHandler.java` —
  `IllegalArgumentException` → 400 (bad sport enum, bad coordinates
  were 500s).

### AI service

- `ai-service/.../service/AiRecommendationService.java` (new) — all logic
  extracted from the controller (project rule 1): intent parsing
  (sport/city/max-price), real arena lookup via the Arena Service
  (3 s timeout, empty list on failure — never invented arenas), Groq
  call with the real arenas as context, local fallback built only from
  real arenas. Groq model configurable (`${GROQ_MODEL:llama-3.1-8b-instant}`;
  the old hardcoded `llama3-8b-8192` was retired).
- `ai-service/.../controller/AiController.java` (rewritten) — thin
  controller; `@NotBlank` on `ChatRequest.message` (old `@Valid` did
  nothing); `@CrossOrigin("*")` removed (CORS lives at the gateway);
  response now carries `fallback: true/false`.
- `ai-service/.../exception/GlobalExceptionHandler.java` (new).
- `ai-service/src/main/resources/application.yml` — Groq model +
  `arena-service.url` config.

### Notification service

- `notification-service/.../listener/BookingEventListener.java` (new) —
  `@KafkaListener` on `booking-events`, group `notification-service`.
- `notification-service/.../service/NotificationService.java` (new) —
  parses `BOOKING_CREATED` events, logs a structured confirmation;
  malformed payloads are skipped, never throw (poison-message safe).
  Real email is intentionally NOT wired (no SMTP credentials exist;
  see its README for how to add it).
- `notification-service/src/main/resources/application.yml` — Kafka
  consumer config added (old file had none: no bootstrap-servers,
  no group-id, no deserialisers).

## 3. Frontend rewritten

`frontend/app.js` — full rewrite (old 878-line file deleted); `frontend/index.html`
— role values, seed email, sport options, radius slider, model label,
backend banner, demo hint; `frontend/style.css` — small additions
(`.backend-banner`, `.user-greeting`, `.error-message`, `.btn-sm`,
`.demo-hint`, `.arena-img-placeholder`). Details and the token-storage
trade-off (localStorage vs httpOnly) in `frontend/README.md`.

## 4. Build / CI / config / docs fixed

- `.github/workflows/ci.yml` — single `mvn clean verify` (old file built
  everything twice: `clean install -DskipTests` then `mvn test`); removed
  the no-op `mvn spotbugs:check || true` job (no SpotBugs plugin
  configured anywhere — it always passed and taught nothing); added
  `node --check frontend/app.js`.
- `Dockerfile.template` — **deleted** (broken and unused: referenced
  `./mvnw`, which does not exist; builder image had no Maven).
- `docker-compose.yml` — DB passwords and `JWT_SECRET` via
  `${VAR:-dev-default}` (were hardcoded literals); gateway now gets the
  same `JWT_SECRET` as auth-service; `GROQ_API_KEY: ${GROQ_API_KEY:-}`
  (was `${GROQ_API_KEY}`, warning on every run); healthchecks added for
  all six Java services (actuator `/actuator/health`); `ai-service`
  and gateway `depends_on` now use `service_healthy`; `kafka-ui`
  pinned `latest` → `v0.7.2` (verified to exist on Docker Hub);
  removed the no-op `SPRING_PROFILES_ACTIVE: docker` (no
  `application-docker.yml` exists); **added a `frontend` service**
  (nginx:1.27-alpine serving `./frontend` on `:3000` — the frontend
  was not in compose at all).
- `.env.example` — replaced `ANTHROPIC_API_KEY` (code never used
  Anthropic) with `GROQ_API_KEY` + `GROQ_MODEL` + `JWT_SECRET` +
  the three DB passwords; documents the dev defaults.
- `README.md` (top level) — rewritten CLI-first: correct ports/endpoints,
  toolchain install steps including the VM proxy note and the Docker
  limitation, honest "what works / what is stubbed" section, how to run
  tests. Removed references to `arena-finder.code-workspace` and
  `.vscode/` files that **do not exist in the repo** (and are gitignored,
  so they cannot be committed as-is) and the VS Code Tasks/launch
  instructions that depended on them. Architecture diagram fixed
  (notification service port + Kafka).
- One `README.md` per service added (all six were missing) + `frontend/README.md`.
- `http-tests/*.http` — **not changed**, but noted in the top README:
  `auth.http` and `gateway.http` contain real-looking JWTs committed
  to the repo (treat as expired examples); `arena.http` test 6 expects
  401 for unauthenticated arena creation via the service port, which
  only holds through the gateway.

## 5. Tests added (48 total, all passing)

| File | Tests | Covers |
| --- | --- | --- |
| `auth-service/.../JwtUtilTest.java` (new) | 6 | round-trip claims, tampered token, expired token, short secret, placeholder secret, non-positive expiry |
| `auth-service/.../AuthServiceTest.java` (+4) | 9 | + null role → PLAYER, uppercase email normalised (login + register), non-numeric token subject → 401 |
| `arena-service/.../ArenaServiceTest.java` (new) | 10 | owner create, player create rejected, bad latitude, close-before-open, get-by-id 404, nearby includes BOTH, bad radius, non-owner update/delete |
| `booking-service/.../BookingServiceTest.java` (new) | 8 | overlap, exact duplicate, end ≤ start, unknown arena, price computation, pro-rata half hour, double-cancel 409, cross-user read |
| `api-gateway/.../JwtAuthFilterTest.java` (new) | 7 | no token → 401, public login, lookalike route protected, token injects headers from token (spoof replaced), tampered token → 401, GET /arenas public, POST /arenas protected |
| `notification-service/.../NotificationServiceTest.java` (new) | 3 | valid event → summary, non-booking event ignored, malformed JSON → null |
| `ai-service/.../AiRecommendationServiceTest.java` (new) | 5 | intent parsing (football/Varanasi/price, badminton/Mumbai, empty), fallback lists real arenas, fallback with none invents nothing |

Verification commands (run in this VM, Maven 3.9.9):

```bash
/opt/apache-maven-3.9.9/bin/mvn clean verify
# BUILD SUCCESS — Tests run: 48, Failures: 0, Errors: 0, Skipped: 0
#   JwtUtilTest 6, AuthServiceTest 9, ArenaServiceTest 10,
#   BookingServiceTest 8, JwtAuthFilterTest 7,
#   NotificationServiceTest 3, AiRecommendationServiceTest 5

node --check frontend/app.js   # OK
# python3 -m http.server 3000 --directory frontend → index/app.js/style.css all HTTP 200
```

## 7. Real turf data — AI cities + importer (2026-11-12)

Added after Ajey ran the app on his MacBook and found the AI
sounding "cached" and the turfs artificial — both true, and linked:
with no `GROQ_API_KEY` the AI always takes the local fallback
template, and the database only holds the 3 seed rows (Varanasi ×2,
Mumbai ×1), so the template can only ever list those three.

- `ai-service/.../AiRecommendationService.parseIntent()` now
  recognises **Lucknow, Pune and Bangalore** (including
  "Bengaluru" → `Bangalore`), alongside Varanasi/Mumbai. Before
  this, a Lucknow/Pune/Bangalore query fell through to an
  unfiltered arena list.
- `AiRecommendationServiceTest` gained 3 tests (Lucknow + price,
  Pune, Bengaluru → Bangalore) — 5 → 8 tests in that file, 48 → 51
  total. **Not re-run here: Java/Maven are not installed in this
  research VM, so run `mvn clean verify` on Ajey's machine to
  confirm.** The city-branch logic was checked by simulating the
  exact conditions (5/5 pass).
- `tools/turf-importer/` (new): `turfs-template.csv` (blank,
  header from the field list agreed 2026-11-11), `import_turfs.py`
  and `README.md`. The importer validates each row against the
  app's own rules (city exactly Lucknow/Pune/Bangalore, sport
  FOOTBALL/BADMINTON/BOTH, HH:mm with close after open, lat/lng
  ranges, price ≥ ₹1), writes `INSERT ... ON CONFLICT DO NOTHING`
  SQL in `data.sql` format, and saves the extra columns (phone,
  Maps link, surface, facilities, checked_on) to a sidecar CSV
  because the app does not store them yet. Tested with a synthetic
  CSV: 1 valid row imported, 2 correctly rejected (CRICKET sport,
  close-before-open).
- No real turf data was added — that still waits on Ajey's own
  research for Lucknow, Pune and Bangalore. To get live (non-
  fallback) AI replies as well, set a free Groq key in `.env`
  (`GROQ_API_KEY=...`) and restart just the ai-service.

## 6. Remaining known issues (by severity)

| Severity | Issue |
| --- | --- |
| **High** | `docker compose up` end-to-end **never verified** — Docker cannot start in this VM (no NET_ADMIN). Must be run on Ajey's machine; if it fails there, the compose healthchecks/depends_on changes are the first suspects. |
| **High** | CORS allows all origins (`allowedOrigins: *`) — dev-only. Restrict to the real frontend origin before any deployment. |
| **Medium** | JWT in `localStorage` (XSS-readable). Documented trade-off in `frontend/README.md`; httpOnly cookies need a backend change. |
| **Medium** | Deleting an arena does not check for existing bookings (orphaned bookings). |
| **Medium** | `SERIALIZABLE` booking conflicts surface as a 500, not a retried 409. Add a retry policy or translate the serialization failure. |
| **Medium** | Dev secrets in `docker-compose.yml` defaults (`JWT_SECRET` dev default, DB passwords) are published in the repo — fine for local dev, must be overridden via `.env` for anything real. |
| **Low** | `getArenasNearby` loads ALL arenas with `findAll()` and filters in memory (fine at seed scale, not at production scale). |
| **Low** | Notification "delivery" is a log line, not email (no SMTP credentials exist). |
| **Low** | `http-tests/*.http` still contain committed example JWTs; `arena.http` test 6's 401 expectation only holds through the gateway. |
| **Low** | AI intent parsing knows Varanasi, Mumbai, Lucknow, Pune and Bangalore (see §7); any other city falls through to an unfiltered arena list. |
| **Low** | Gateway has no rate limiting or fallbacks (noted in the original audit; unchanged). |
| **Low** | Services are directly reachable on their own ports in compose (they trust `X-User-Id` blindly); the gateway is the only guard. Do not expose service ports publicly. |

## 8. Real turf data merged into the seed (2026-11-12)

- `tools/turf-importer/turfs.sql` (generated from `turfs-draft.csv`, owner_id 1) has been appended to `arena-service/src/main/resources/data.sql`. `data.sql` now has 26 arenas: the 3 original demo seeds (Varanasi ×2, Mumbai ×1) plus 23 real ones — Lucknow 6, Pune 8, Bangalore 9.
- The 4 skipped rows (Lucknow Bash Arena, Turf Masters, Turf Kings, Legacy Sports Arena Narhe) have no lat/lng and were rejected by the importer; they are NOT in data.sql.
- Extra fields (phone, Maps link, surface, facilities, checked_on) are in `tools/turf-importer/turfs.sql.extra.csv`, not in the app — the app still has no columns for them.
- **Do not re-append the whole draft:** future batches must be generated from a CSV containing only NEW rows, otherwise the 23 will be inserted a second time (`ON CONFLICT DO NOTHING` does not protect against duplicates here, as there is no unique constraint on arena name).
- Not yet verified end-to-end: `docker compose up` on Ajey's machine is still the first live check — the seed now loads 26 rows instead of 3.

## 9. Playo-style turf detail page (2026-11-12)

- **Backend (arena-service):** `Arena` gained three OPTIONAL, nullable columns — `phone`, `surface`, `facilities` (semicolon-separated) — in the entity, `CreateArenaRequest`, `UpdateArenaRequest` and `ArenaResponse`, wired through `ArenaService.createArena` / `updateArena` / `mapToResponse`. Nullable so the 3 demo seeds (which have none of these) still load. `ArenaServiceTest` gained 3 tests (create with detail fields, create without them leaves nulls, owner update sets them) — 10 → 13 tests in that file, 51 → 54 total expected. **Not run here: Java/Maven are not installed in this VM, so run `mvn clean verify` on Ajey's machine to confirm.**
- **Seed data:** all 23 real turfs in `arena-service/src/main/resources/data.sql` now carry `phone`/`surface`/`facilities` from `tools/turf-importer/turfs.sql.extra.csv`, matched by venue name and verified row-by-row (14 with a phone, 9 without; all 23 surface "artificial turf", all 23 with facilities). The 3 demo seeds are unchanged (no new columns). No values were invented.
- **Frontend:** new Playo-style detail view — `<section id="arena-detail-section">` in `index.html`, `renderArenaDetail(arena)` / `openArenaDetail(arena)` in `app.js`, styles in `style.css` (same dark/glass theme, no redesign). In order: gradient hero labelled "No photos yet", name + city · address + sport badge + price/hour, Timing ("24 x 7" when 00:00–23:59), Location (full address + "Open in Google Maps" link from lat/lng, plus a tel: link when a phone exists), Sports Available (clicking the sport chip toggles the price chart — the app's single hourly rate, labelled as such), Amenities (chips from `facilities`, section omitted entirely when none), About (factual summary from real fields only), Book a slot (reuses the existing booking modal), Related venues (same city, up to 4, each opening its own detail view). Clicking a card's title or image opens the detail view; "Book a slot" still opens the booking modal directly; a Back button returns to Discover.
- **Honesty:** no rating section (no reviews exist — nothing fake like Playo's 3.9), no photos, no invented description/rules/history. No `innerHTML` introduced (the only occurrences in `app.js` are the two pre-existing comment mentions). All calls stay through the gateway.
- **Still missing:** photos, ratings/reviews, owner-editable detail fields in the UI (owners can only set phone/surface/facilities via the API, not via a form), and the 4 turfs without coordinates are still not in `data.sql`.

## 10. District-style landing page (2026-11-12)

- **Theme:** the Discover/landing page was restyled after District's venue listing page (clean white, black text, light-grey borders, pale mint-green active state, violet-purple search/location accents). The same light theme now covers the detail view, AI and bookings sections — nothing is left dark. No District branding, logos or text were copied.
- **Header:** sticky white bar, ~70px, thin grey bottom border — ARENA FINDER wordmark left, a location pill (current search city bold, "India" below; clicking it focuses the city field), centre nav (Discover active as a mint-green pill), right a violet search icon (focuses the city search) plus the auth area.
- **Title:** dynamic H1 in District form, updated on every search — "Football Turf Grounds in Lucknow", "Badminton Courts in Pune", "Sports Arenas" when no city/sport is chosen. Result count ("26 venues") sits under it. The old hero banner ("Find & Book Your Next Arena") is gone.
- **Filters:** a "Filters" pill opens a "Filter by" modal — Sort By (Price: Low to High, Price: High to Low, Name A–Z, implemented for real), Court Type checkboxes built from the `surface` values actually present in the loaded list, Dimension checkboxes built from the `<n>-a-side` formats actually present in the loaded arenas' `facilities`. Footer: Clear filters + black Apply Filters. No Distance sort (no user location) and no Rating sort (no ratings) — offering them would fake data.
- **Venue cards, District anatomy:** the whole card is one link to the detail view — (1) photo area ~3:2, gradient placeholder labelled "No photos yet" (no photos exist; no stock photo presented as the venue), (2) bold name, (3) grey line "City • area" (city + first part of the address — NOT a distance, we have no user location), (4) pale-grey sport-tag pills (sport + format tags like "6 vs 6" + "Box Cricket" parsed from facilities). Price, hours and the "Book a slot" button were removed from the card — they live on the detail page, as on District. Grid is 4 columns desktop, 16–20px gaps, responsive down to 1 column on mobile.
- **Kept working:** search by city/sport, quick sport chips, loading/error states, backend-down banner, login/register, booking modal, AI chat, bookings table, and the Playo-style detail view (click a card). No `innerHTML` added (the only 2 occurrences in `app.js` are the pre-existing comment mentions). All calls stay through the gateway.
- **Still missing, deliberately:** photos, ratings/reviews, distance (no user location), and owner-editable fields in the UI.
- **Not run here:** Java/Maven are not installed in this VM, so `mvn clean verify` was not re-run (frontend-only change, no backend code touched). Verify on Ajey's Mac with `docker compose up` and http://localhost:3000.

## 10b. Landing-page bugfix (2026-11-12, after first Mac run)
- `state.filters` was never initialised in `frontend/app.js`, so the very first `renderArenas` call crashed in `applyClientFilters` ("Cannot destructure property 'sort' of 'state.filters' as it is undefined") and no arenas loaded. Fixed by initialising `filters: { sort: '', surfaces: new Set(), dimensions: new Set() }` in `state`, plus a defensive fallback in `applyClientFilters`.

## 10c. Landing-page bugfix 2 (2026-11-12, after second Mac run)
- `parseFacilities()` and `sportLabel()` were called by the listing code but never defined, and the whole detail-view block (`renderArenaDetail` / `openArenaDetail`) was missing from `app.js` — lost in the District landing rebuild, which overwrote that section. The list therefore crashed with "parseFacilities is not defined" and clicking a card would have crashed too. All three functions were restored in `frontend/app.js` (facilities split on ';', sport labels, full Playo-style detail renderer using only real API fields, no innerHTML). Verified with `node --check` and a scan for unresolved helper calls (none remain).

## 11. Groq model retired — 404 model_not_found (2026-11-12)
- Diagnosis from Ajey's Mac logs: the key WAS reaching the container (`printenv` showed `gsk_Ti3w…`), but every Groq call failed with `404 Not Found from POST https://api.groq.com/openai/v1/chat/completions`. Verified against Groq's deprecation page: `llama-3.1-8b-instant` was retired on 2026-08-16 for free and developer tiers (enterprise only after that), and Groq names `openai/gpt-oss-20b` as its replacement. A 404 `model_not_found` is the retirement, not a bad key.
- Two bugs in the project made this worse: (1) `docker-compose.yml` never passed `GROQ_MODEL` into ai-service, so a `GROQ_MODEL` set in `.env` had no effect at all; (2) every default in the project still pointed at the retired model.
- Fix: model changed to `openai/gpt-oss-20b` in `docker-compose.yml` (now passed through: `GROQ_MODEL: ${GROQ_MODEL:-openai/gpt-oss-20b}`), `ai-service/src/main/resources/application.yml`, `AiRecommendationService.java` (`@Value` default), `.env.example`, and the model pill in `frontend/index.html`. No rebuild needed for the compose change — `docker compose up -d ai-service` recreates the container with the new env.

## 12. Case-insensitive city search, Lucknow default, Near me (2026-11-12)
- **Case-insensitive city search (backend).** `ArenaRepository.findByCity` / `findByCityAndSport` were case-sensitive, so typing "lucknow" in the search box returned nothing while "Lucknow" worked. Renamed to `findByCityIgnoreCase` / `findByCityAndSportIgnoreCase` (Spring Data derived queries) and `ArenaService.getArenasByCity` / `getArenasByCityAndSport` now trim the city param before lookup. Both `GET /arenas?city=` and `GET /arenas/city/{city}` go through the same service methods, so both are fixed; no controller change was needed.
- **Default city Varanasi → Lucknow (frontend).** `frontend/index.html`: header location pill and the search input's default value are now Lucknow; the two Varanasi AI quick-query suggestions and the chat input placeholder now use Lucknow examples. No other defaults changed.
- **"Near me" (frontend + backend).** New "Near me" button in the search panel and the header location pill now triggers it (it used to just focus the city field). Clicking it calls `navigator.geolocation.getCurrentPosition` (10s timeout); on success it calls the existing `GET /arenas/nearby` with the coordinates, radius 15 km and the currently selected sport. Permission denied / unavailable / timeout show a plain toast explaining the user must allow location, then fall back to the normal city search — never a crash, never a faked location. A code comment notes geolocation needs a secure context (localhost counts as one). Backend: `getArenasNearby` now sorts nearest-first and sets a new `distanceKm` field (1 decimal) on each nearby result only; `ArenaResponse.distanceKm` is `@JsonInclude(NON_NULL)`, so the plain `/arenas` list response is unchanged (field stays null and is omitted). Frontend shows the distance on each card ("2.3 km • Lucknow • area"), changes the listing title to "Turfs near you" and the pill to "Near you" while in near-me mode; a city/sport search or the "✕ Clear near me" chip exits the mode and restores the normal title. No innerHTML added; cards keep the existing District layout.
- **Tests.** `ArenaServiceTest` gained 5 tests (18 total in that file): city search matches "lucknow"/"LUCKNOW"/"Lucknow", city search trims whitespace, city+sport search is case-insensitive, nearby returns nearest-first with `distanceKm` set (0.0 / ~5.6 / ~16.7 km in the test), and the plain list leaves `distanceKm` null.
- **Verification.** `node --check frontend/app.js` OK; frontend served locally (index.html, app.js, style.css all HTTP 200); all 49 element IDs used in JS exist in index.html; no innerHTML (only a pre-existing comment mentions it); CSS braces balanced (345/345). The Near-me flow was also driven end-to-end in a Node DOM-stub harness against a fake `/arenas/nearby` response: cards rendered nearest-first with "0.0 km • Lucknow • Near Rd" style area lines, title "Turfs near you", pill "Near you", Clear chip shown, city search restored the normal title and hid the chip, and a simulated permission-denied produced the right toast and fell back to the city search. **Maven/Java are NOT installed in this VM, so the backend tests could not be run here — the 5 new tests (59 tests total across the project) must be confirmed with `mvn clean verify` on Ajey's Mac; they are written, not run.**

## 13. AI that acts — booking from chat (2026-11-12)

### A. AI that acts (booking from chat)

- **What changed, in one line.** The AI no longer only recommends arenas: a message that asks to book is now handled deterministically — parse date/time → find real arenas → check REAL slot availability → pick the cheapest free slot (or the named arena) → create a real booking when the user is logged in. The LLM is never asked to book anything, so it cannot invent a booking.
- **Booking-service: new availability endpoint.** There was no way to check a slot without trying to book it (the service only had POST /bookings, GET /{id}, GET /my, PUT /{id}/cancel). New `GET /bookings/availability?arenaId=&date=` returns the CONFIRMED bookings for that arena/day as plain `{startTime, endTime}` intervals (`BookingDTOs.BookedSlot`, `BookingRepository.findByArenaIdAndDateAndStatus`, `BookingService.getAvailability`). Cancelled bookings free their slot; no user data is returned, so the endpoint needs no `X-User-Id` header. The AI calls it service-to-service before booking.
- **AI service: booking-intent parsing** (`AiRecommendationService.parseBookingIntent`, pure and tested). Dates resolve against the CURRENT date at runtime, never hardcoded: today/tomorrow/day-after-tomorrow/yesterday, ISO (`2026-11-15`) and "14 November", bare weekday (next occurrence on/after today), "this \<day\>" (that weekday in the current Mon–Sun week — which may be in the past, and is then flagged as a past date rather than silently moved) and "next \<day\>" (same weekday one week later). Times: "6-8pm" → 18:00–20:00, "6pm-8", "6 to 8pm", single "7pm"/"7:30pm"/"19:00" (1 hour), bare "6-8" read as pm (turf bookings are overwhelmingly evening — and the reply always prints the 24-hour time so the assumption is visible). "morning" = first slot after opening, "afternoon" = from 12:00, "evening"/"tonight" = from 18:00, resolved per arena against its real open/close times; "tonight" also implies today. A bare hour with no meridiem ("tomorrow 7") is NOT guessed. End ≤ start, or a 1-hour slot crossing midnight (11pm), is invalid rather than silently fixed. Arena names are extracted by stripping the booking verb, date/time, price, sport, city and filler words ("book Athletes Turf tomorrow 7pm" → "athletes"; a "cheapest …" query yields no name).
- **Ambiguity: one clarifying question, never a guess.** If the day, time, or sport-and-city are missing, the AI sends ONE reply naming everything missing, with examples. A past date gets a plain "that date has already passed" reply suggesting tomorrow. A named arena that matches nothing gets "I couldn't find an arena called …" (the full arena list is searched before saying so, in case the city was mis-parsed).
- **Availability logic** (pure, tested): `isSlotFree` (inside opening hours + no overlap with booked intervals; adjacent slots are free), `resolveWordSlot`, `findNearestFreeSlot` (hour-aligned slots, closest to the requested start; ties prefer the later slot). If the requested slot is taken, the reply offers the nearest free slot at that arena and the exact words to book it. If the slot was taken between the check and the booking call (409), the AI re-checks once and offers the nearest free slot instead of claiming success.
- **Logged-in vs logged-out, honestly.** The frontend already sent the stored JWT on the AI call (`api()` adds `Authorization: Bearer …`); `AiController` now reads the `X-User-Id` header the gateway sets from the verified token and passes it to the service, which forwards it to the Booking Service — the user is always derived from the verified token, never from a client-supplied id. Logged in, the booking is REALLY created (this works with or without a Groq key — the local engine does the whole flow) and the reply confirms arena, date, time, total price and booking id; My Bookings refreshes after every chat reply. Logged out, the AI says so plainly, shows exactly what WOULD be booked, and points at the Login button / the detail page's "Book a slot" button — it never pretends to book. The frontend no longer blocks logged-out chat up front with a toast: the gateway 401 becomes that plain in-chat message. If availability cannot be checked (booking service down), nothing is booked and the reply says so. A local-engine reply is never labelled as Groq (fallback note now reads "Answered by the local engine, using real arena and booking data").
- **Wiring.** New `BookingClient` in ai-service (WebClient to the Booking Service; 409 → `SlotTakenException`, other failures → `BookingServiceUnavailableException`); `booking-service.url` added to `ai-service/src/main/resources/application.yml` (default `http://localhost:8083`) and `BOOKING_SERVICE_URL: http://booking-service:8083` + `depends_on booking-service` added to the ai-service block in `docker-compose.yml`. Groq model untouched (`openai/gpt-oss-20b`); auth/JWT untouched. The Groq system prompt now also tells the LLM never to claim a booking was made (defence in depth — booking intents never reach Groq anyway).
- **Frontend.** New quick-query suggestion "Book the cheapest football turf in Lucknow this Saturday 6–8pm" and the chat welcome bubble now mentions booking; no new element IDs, no innerHTML added.
- **Not in this workstream (deliberately untouched).** Box cricket stays a facilities tag and "cricket"/"box cricket" is NOT mapped to FOOTBALL here; BOTH-sport arenas are NOT specially included for a sport filter — a later workstream owns both.
- **Tests.** `AiRecommendationServiceTest` gained 14 tests (8 → 22 in that file): cheapest-Saturday 6–8pm, named arena tomorrow 7pm, badminton Pune tomorrow morning, relative weekdays (this Saturday / next Monday / bare Monday & Saturday / today), "this Monday" on a Thursday is the past Monday, yesterday + ISO + "14 November" dates, single times (7:30pm, 19:00, bare 6–8 as pm), end-before-start invalid, bare "book a turf" missing day+time+sport/city, search-only is not a booking, arena-name matching, slot-free overlap/adjacent/outside-hours, nearest-free-slot (tie prefers the later slot, free day, fully booked day), word slots against real opening hours. `BookingServiceTest` gained 2 tests (8 → 10): availability returns only CONFIRMED bookings for that arena/day, and empty when nothing is booked. Total across the project: 59 → 75 expected.
- **Verification.** `node --check frontend/app.js` OK; frontend served locally (index.html, app.js, style.css all HTTP 200); all 49 element IDs used in JS exist in index.html; no innerHTML (only the two pre-existing comment mentions). The Java parsing/availability logic was validated by re-running every new test case through a Node harness using the same regexes (35/35 pass, `/tmp/ai-booking-sim.mjs`) — that checks the logic, not the Java compilation. **Maven/Java are NOT installed in this VM, so the backend tests could not be run here — the 16 new tests (75 tests total across the project) must be confirmed with `mvn clean verify` on Ajey's Mac; they are written, not run.** Live end-to-end booking through chat also still needs `docker compose up` on his Mac (the AI → booking-service call runs inside the compose network).
- **Example conversation (logged in, Groq key absent — local engine).** User: "Book me the cheapest football turf in Lucknow this Saturday 6–8pm" (Thu 12 Nov 2026) → AI checks Lucknow football arenas, cheapest first, asks the Booking Service for Sat 14 Nov bookings, finds the cheapest free 18:00–20:00 slot, creates the booking, replies: "Booked! \<arena\> on Saturday 14 November 2026, 18:00–20:00 — ₹\<total\> (booking #\<id\>). You can see it under My Bookings." Logged out, the same message gets: "You're not logged in, so I can't book this for you yet. The cheapest free slot I found is \<arena\> on Saturday 14 November 2026, 18:00–20:00 — ₹\<total\>. Log in (top-right Login button) and ask me again — or open the arena's page and use the "Book a slot" button." If that slot is taken: "The 18:00–20:00 slot at \<arena\> is already booked on Saturday 14 November 2026. The nearest free slot there is 20:00–22:00 (₹\<total\>). Ask me to book \<arena\> on Saturday 14 November 2026 at 20:00 and I'll book it — or use the "Book a slot" button on its page."

### B. AI that knows context (session memory, group size, same as last time)

- **Session memory (per user, server-side).** `AiRecommendationService` keeps the last search intent (sport/city/max price/group size) and the last recommended arena list in an in-memory `ConcurrentHashMap`, keyed by `"user:<id>"` where the id is the one the gateway derived from the verified JWT — never anything the client sends, so one user's context can never leak into another user's chat. Logged-out callers never reach the service at all (the gateway 401s `/ai/**` without a token), so no anonymous session is stored or leaked. Follow-ups inherit whatever they do not say themselves: "what about Pune?" keeps the remembered sport, "any badminton there?" keeps the remembered city, a group size carries over until a new one is given. "Cheaper ones?" tightens the max price to just under the cheapest arena in the last list (₹500 shown → under ₹499), so it really shows cheaper options. A date/time is never inherited, and booking intents inherit sport/city only ("book the cheapest one" after a search books in the remembered city/sport; the date still comes from the message). A bare follow-up with no memory ("cheaper ones?" as the first message) gets a plain "I don't have a previous search to build on yet" reply, never a guess; a message that parses to a real intent ("what about Pune?" with no memory) is a fresh search. A fresh, complete message is not labelled a follow-up even when memory exists. Memory is best-effort and in-memory only: bounded at 1000 users (entries older than 30 minutes are evicted first), and a service restart forgets it. The remembered intent and the follow-up context line are included in the Groq system prompt, and the local fallback prints the same context line — both paths remember, not just one.
- **Group size.** `parseIntent` now parses "for 10 people" / "we are 8" / "group of 12" / "10 of us" / "8 players" into `SearchIntent.groupSize` (1–50; prices and times never parse as a group size). `ArenaSummary` gained the `facilities` string from the Arena Service response, and the ranking parses the real `<n>-a-side` formats out of it (`parseFormats`, `bestFormatForGroup`, `rankForGroup` — all pure, tested): arenas with a format big enough come first (smallest sufficient format, then cheapest), then arenas with no format info (cheapest first — they might fit, we do not know), then arenas whose formats are all too small. No arena is ever dropped for a group, and no capacity number is ever invented. The reply says which format was picked and why ("For 10 people I put the 11-a-side turfs first — Big Turf lists 11-a-side, which fits 10 players"); when no arena lists a format, or none lists one big enough, it says exactly that instead ("None of these arenas list a format … so I can't tell which one fits 10 people — I sorted by price instead"). Group ranking applies to recommendations; the booking path still picks the cheapest free slot (workstream A behaviour unchanged).
- **"Same as last time".** `BookingClient.getMyBookings` reuses the existing `GET /bookings/my` (X-User-Id from the verified JWT, as `createBooking` does) — no new endpoint was invented. `mostRecentBooking` picks the latest booking by date, ties broken by highest id. The reply recommends that arena with its real price and hours, plus up to 3 similar arenas in the same city/sport, and invites the user to book it again with a day and time. If the message is also a booking with a day and time ("book the same as last time on Saturday 6–8pm"), that arena is pinned as the named arena and flows through the normal booking path — availability is still checked for real and a taken slot still offers the nearest free one. Logged out → "You're not logged in, so I can't look up your last booking." No past booking → "I couldn't find a past booking for you." Arena gone (or the booking service down) → a plain reply saying so, never a made-up replacement; a cancelled last booking is named as cancelled. "Same as last time" never reaches Groq.
- **Box cricket stays a facilities tag, mapped to FOOTBALL.** `parseIntent` now maps "cricket" / "box cricket" to FOOTBALL — the turf is the bookable unit, and the backend has no CRICKET enum value (offering one would 500, see §1.5). `extractArenaName` also strips "cricket"/"box", so "book box cricket in Lucknow tomorrow 7pm" is a FOOTBALL booking, not a search for an arena called "box cricket".
- **BOTH-sport bug fixed.** `getArenasByCityAndSport` and `getArenasBySport` exact-matched the sport enum, so BOTH arenas never appeared in city+FOOTBALL or city+BADMINTON searches — only `getArenasNearby` handled BOTH. Now `getArenasBySport` queries `findBySportIn([sport, BOTH])` (new repository method) and `getArenasByCityAndSport` looks the city up with the existing case-insensitive finder and filters in memory (requested sport or BOTH). The two now-unused repository methods (`findBySport`, `findByCityAndSportIgnoreCase`) were removed. This also matters to the AI: its `/arenas?city=&sport=` lookups and the "same as last time" similar-arena search now return BOTH arenas too.
- **Frontend.** No `app.js` change was needed: chat already sends the stored JWT, memory is server-side, and the logged-out 401 is already handled as a plain in-chat message. `index.html` only: a new "🔁 Same as last time" quick-query button (no new element ID — the generic `data-query` wiring covers it) and the welcome bubble now mentions follow-ups ("cheaper ones?", "what about Pune?", "same as last time"). No innerHTML added.
- **Booking intents (workstream A) — regression check.** No A logic was changed except `parseIntent` gaining a fourth record field and the cricket/group-size branches, and `extractArenaName` gaining two strip words. Mental re-run over the A examples: "book me the cheapest football turf in Lucknow this Saturday 6–8pm" still parses to FOOTBALL/Lucknow/Sat 14 Nov 18:00–20:00 with no named arena and no group size; "book Athletes Turf tomorrow 7pm" still extracts "athletes"; "book a badminton court in Pune tomorrow morning" still parses BADMINTON/Pune/morning; the missing-pieces question, past-date reply, nearest-free-slot offer, logged-out reply and the 409 re-check are all untouched code paths. The Node harness also re-checked the A parse examples (3/3) alongside the new logic (40/40 total, `/tmp/ai-context-sim.mjs`).
- **Tests.** `AiRecommendationServiceTest` gained 17 tests (22 → 39 in that file): cricket→FOOTBALL (search + booking, badminton untouched), group-size parsing (5 phrasings) and the prices/times-are-not-a-group-size guard, format parsing (multi/null/none), best format (10→11, 6→6, 12→null), group ranking (fits/unknown/too-small order), group note (fits/unknown/too-small wording), local reply naming the picked format, "cheaper ones?" tightening to ₹499 with the ₹500 note, "what about Pune?"/"any badminton there?" inheritance, fresh complete message not labelled a follow-up, bare follow-up with no memory saying so plainly, "cheaper ones?" with memory but an empty list saying so, "same as last time" trigger true/false, most-recent-booking (latest date, id tiebreak, empty/null), booking inheriting sport/city but never the date. `ArenaServiceTest` gained 4 tests (18 → 22): city+FOOTBALL includes BOTH and excludes BADMINTON-only, city+BADMINTON includes BOTH, sport-only FOOTBALL includes BOTH, sport-only BOTH returns only BOTH; the old case-insensitivity test was re-pointed at the new city lookup. Total across the project: 75 → 96 expected.
- **Verification.** `node --check frontend/app.js` OK; frontend served locally (index.html, app.js, style.css all HTTP 200); all 49 element IDs used in JS exist in index.html; no innerHTML (only the two pre-existing comment mentions). The new pure Java logic was validated by re-running every new test case through a Node harness using the same regexes and branches (40/40 pass, `/tmp/ai-context-sim.mjs`) — that checks the logic, not the Java compilation. **Maven/Java are NOT installed in this VM, so the backend tests could not be run here — the 21 new tests (96 tests total across the project) must be confirmed with `mvn clean verify` on Ajey's Mac; they are written, not run.** Live end-to-end checks (a follow-up conversation, "same as last time" against a real past booking, BOTH arenas appearing in a Lucknow football search) still need `docker compose up` on his Mac.
- **Example conversations (logged in, Groq key absent — local engine).** (1) User: "Find a football turf in Lucknow under 800" → AI lists the Lucknow football arenas under ₹800 and remembers the search. User: "cheaper ones?" → "Cheaper than the ₹\<cheapest shown\> I showed you before" + only the arenas under that price. User: "what about Pune?" → "Same search as before — football in Pune" + the Pune football arenas. User: "any badminton there?" → "Same search as before — badminton in Pune". (2) User: "football turf for 10 people in Lucknow" → 11-a-side turfs first, reply: "For 10 people I put the 11-a-side turfs first — \<arena\> lists 11-a-side, which fits 10 players." If no arena lists a format: "None of these arenas list a format (like 6-a-side or 11-a-side), so I can't tell which one fits 10 people — I sorted by price instead." (3) User: "Same as last time" → "Last time you booked **\<arena\>** in Lucknow (football, ₹\<price\>/hr, open \<hours\>) on Saturday 14 November 2026, 18:00–20:00. Want me to book it again? Tell me a day and time." plus up to 3 similar Lucknow arenas. Logged out, the same message gets the gateway 401 as a plain in-chat "log in first" message. (4) First message "cheaper ones?" with no previous search → "I don't have a previous search to build on yet — tell me what you're looking for, for example 'football turf in Lucknow under 600'."

### C. Coverage (badminton research + box cricket decision)

- **Badminton research (not yet merged).** First batch of 8 real badminton venues researched 2026-11-12 (TapTurf listings + Places, same honesty rules as the football draft) and written to `tools/turf-importer/badminton-draft.csv` + `badminton-NOTES.md` — 2 Lucknow (C. L Verma Badminton Court ₹700, Oxygen Sports Arena ₹200 LDA fee), 3 Pune (Full On Sportz ₹800, Downtown Sports Arena ₹800, Players Sports Turf ₹650), 3 Bangalore (Smash & Sprint ₹1,100, Iblitz Sports Club ₹1,000 morning, DEE Sports ₹1,300). All 8 are importer-valid; 7 have Places-verified coordinates, only Oxygen Sports Arena has none. **Not merged into `data.sql`: the 6 BOTH rows store the TapTurf turf rate while badminton-specific rates are much lower on JustDial (e.g. Players ₹250–350 vs ₹650 stored) — prices need Ajey's confirmation before import.** Also flagged: Downtown hours conflict, DEE postcode/hours conflicts, Iblitz morning ₹1,000 vs afternoon ₹800. 6 existing football rows verifiably offer badminton and could flip to BOTH (Athletes, Lucknow Bash Arena, PrimePlay, Arya, Playon, Sportfit) — listed in badminton-NOTES.md, not duplicated in the draft file.
- **Box cricket: kept as a facilities tag, no CRICKET sport value.** No venue is cricket-only — box cricket is always played on the football turf at the football price/hours, so a CRICKET value would be a false category, and it would not fix the real gap (one price/hours per arena cannot represent per-sport rates). Implemented instead in workstream B: AI maps "cricket"/"box cricket" to FOOTBALL.
- **Missing pins: still 0 of 3 resolved** (Lucknow Bash Arena, Turf Masters, Legacy Sports Arena Narhe) — no Places record found; still need a hand pin from Google Maps. Turf Kings pin (26.79596, 80.87969, geocoder) still unverified by Places.

### D. Trust & polish (incl. ratings & photos)

- **Ratings & photos — source.** Everything here comes from `tools/turf-importer/turfs-enrichment.csv` (Google Places, 2026-11-12) and nothing else. Only **2 of 27** turfs have a Places rating: **Force Playing Fields 4.71 (78 reviews)** and **Forza Football 4.85 (67 reviews)**. Only **5 of 27** have a real, visually verified venue photo: Force, Forza, Impetus Sporting, Whitefield United Sports Arena, Playon Sports Arena. The other 25 ratings and 22 photos do not exist — they are shown as nothing, never as a 0, a placeholder score, or a stock photo. Non-Places ratings in the enrichment notes (TapTurf/Playo/Justdial, e.g. TapTurf 5.0s) were deliberately NOT used: they come from different scales and samples and cannot be mixed with Places averages.
- **Backend.** `Arena` gained three nullable columns — `rating` (Double), `reviewCount` (Integer), `photoUrl` (String, max 200) — wired through `ArenaResponse` (all three `@JsonInclude(NON_NULL)`, so they are omitted from the JSON entirely when absent), `CreateArenaRequest` / `UpdateArenaRequest` (rating validated 0–5, reviewCount ≥ 0) and `ArenaService.createArena` / `updateArena` / `mapToResponse`. Nullable so the 3 demo seeds and the 21 unrated turfs still load unchanged.
- **Seed data (`data.sql`).** 8 of the 23 real rows changed, matched by venue name, only where the enrichment file has a value: ratings for Force (4.71, 78) and Forza (4.85, 67) only; the 6 new phones where the CSV was blank (Athletes +917985079328, Force +919152000902, Turf Up +917066999666, Impetus +918788653984, Whitefield United +919364009290, Sportonix +916364307888); `photoUrl` for the 5 photo venues. The 2 phone conflicts were **not** overwritten: Infinity Arena keeps the CSV/TapTurf number +918268149625 (Places said +919889708524) and Forza keeps +919881066133 (Places said +917745834477). The INSERTs were edited AND idempotent `UPDATE … WHERE name = …` statements were appended at the end of `data.sql`: the INSERTs only fire on a fresh database (`spring.sql.init.mode: always` re-runs the file, but `ON CONFLICT DO NOTHING` skips existing rows), so the UPDATEs are what actually deliver the values to a database seeded earlier. All 23 INSERTs still have matching column/value counts (checked by script).
- **Photos are self-hosted, not hotlinked.** Each of the 5 CDN URLs was downloaded and verified as real image bytes (`file`: 1 PNG, 4 JPEG — the two `.webp` URLs actually served JPEG), converted/resized to JPEG (max 1600px wide) and saved under `frontend/images/turfs/<venue-slug>.jpg` (159–418 KB each). `data.sql` stores the local relative path (`images/turfs/forza-football.jpg`), so no Meta CDN token URL is ever served to users and a token expiring cannot break the page. If a download had failed or the bytes had not been an image, the photo would have stayed blank — no substitute photo was used (none failed).
- **Frontend rendering.** New `ratingText(arena)` in `app.js`: `"★ 4.7 (78 reviews)"` at one decimal, only when `rating != null`; the review count is appended only when present. Detail hero shows the real `<img>` when `photoUrl` exists, else the labelled gradient placeholder; detail header shows the rating line under the name only when it exists. Listing cards show the photo and the rating line when present, placeholder and nothing otherwise — verified for all four combinations (photo+rating: Force/Forza; photo only: Impetus/Whitefield/Playon; neither: the other 21 turfs and the 3 demo seeds). New CSS: `.arena-card-photo` / `.detail-hero-photo` (same 3:2 / 260px boxes, `object-fit: cover`), `.arena-card-rating` / `.detail-rating`. No new element IDs; no innerHTML added (still only the two pre-existing comment mentions). One display note: 4.85 renders as **4.8** at one decimal (the stored value is 4.85; `toFixed(1)` rounds the stored double down) — the exact Places average is what lives in the database.
- **Cancellation — honest surfacing only.** The app has **no per-arena cancellation data**, so no cancellation rules were invented and none are shown. What changed is that the booking's actual state is now unmistakable in My Bookings: the status is a visible chip using the existing `.status-tag` styles (`status-tag confirmed` green / `status-tag cancelled` red) instead of plain text, the Cancel button appears only on CONFIRMED bookings, it disables itself while the request is in flight (no double-cancel), and after cancelling `loadMyBookings()` re-renders the row as a CANCELLED chip with no Cancel button — no page reload. The AI booking confirmation now also names the booking's real status, taken from the Booking Service's own response (`CreatedBooking.status`, via a new testable `bookingConfirmationReply` helper; a null status is omitted, never printed as "null"): "Booked! \<arena\> on Saturday 14 November 2026, 18:00–20:00 — ₹900 (booking #42, status CONFIRMED). You can see it under My Bookings."
- **Still missing for real cancellation-policy support (none of this exists yet).** Per-arena cancellation policy field (free-cancellation cutoff, e.g. "up to 24h before"), a refund rule (full/partial/none), and a per-booking "cancellable until" timestamp. Until those exist, the app cannot say whether a booking is still cancellable for free — it can only show CONFIRMED vs CANCELLED and offer Cancel on confirmed bookings. Adding them needs an owner-supplied policy per arena plus a booking-service rule that enforces the cutoff; do not display a policy until an owner or the venue has actually stated one.
- **Filters — verified, no fix needed.** The Filters modal was re-tested by hand in a Node DOM-stub harness against the full 26-venue seed (`/tmp/d-harness.mjs`, 39/39 pass): sort price low→high / high→low / name A–Z all order correctly (cheapest overall is the demo City Badminton Hall at ₹300; cheapest real turf is Forza at ₹450); Court Type "artificial turf" shows exactly the 23 real turfs and excludes the 3 demo seeds (which have no surface); Dimension "6 vs 6" shows exactly the 11 turfs listing 6-a-side and excludes Turf Up and Arya Sports Complex (no `<n>-a-side` format in their facilities); "5 vs 5" shows 8; combined surface + dimension + sort works; a dimension no arena has ("11 vs 11") shows 0 venues with the empty state. Filter options are built from the loaded data: 1 Court Type, dimensions 5/6/7/8/9 vs N. BOTH-sport arenas are a server-side concern (fixed in §13 B) and the client filters do not interfere with them. No Rating sort was added: only 2 of 26 venues have a rating, so sorting by it would be meaningless — the modal still says so.
- **Polish fixes.** The two AI quick-query suggestions pointed at the demo seed ("Show me the cheapest arena in Mumbai", "What is Sports Arena Mumbai open timings?") — presenting a demo venue as if it were real. They now point at real venues: "Show me the cheapest arena in Pune" and "What is Forza Football open timings?". Checked and left as-is: the "24 x 7" rendering (it prints the exact hours in parentheses, `24 x 7 (00:00–23:59)`, so the 1-minute gap is visible, not hidden); the venue count (26 = 3 demo + 23 real, and the count follows the active filters); price display (`₹` + hourly rate, no invented fees). `frontend/README.md` updated: the "no rating / no photos" statements now say 2 ratings and 5 photos exist and where.
- **Deliberately NOT fixed here (data gaps, recorded honestly).** The 3 demo seeds (Champions Turf, City Badminton Hall, Sports Arena Mumbai) are still seeded and still appear as bookable venues in Discover — they have no phone, surface, facilities, rating or photo, and nothing marks them as demo in the listing. Removing them needs Ajey's call (they are also the only Varanasi/Mumbai venues, so the AI's Varanasi/Mumbai city parsing only ever returns them). Badminton rows are still not in `data.sql` — their prices still need Ajey's confirmation. The 3 missing pins (Lucknow Bash Arena, Turf Masters, Legacy Sports Arena Narhe) are still not in the app. Places hours/phone conflicts and the Impetus pin correction in the enrichment notes were not applied to the CSV — they need Ajey/coordinator confirmation first.
- **Tests.** `ArenaServiceTest` gained 4 tests (22 → 26 in that file): create with rating/reviewCount/photoUrl, create without them leaves nulls, owner update sets them, list maps them when present and null when absent. `AiRecommendationServiceTest` gained 2 tests (39 → 41): the booking confirmation contains "status CONFIRMED" and the booking id, and a null status is omitted rather than printed. Total across the project: 96 → 102 expected.
- **Verification.** `node --check frontend/app.js` OK; frontend served locally (index.html, app.js, style.css and all 5 local images HTTP 200, `image/jpeg`); all 51 element IDs used in JS exist in index.html; no innerHTML added; CSS braces balanced. The DOM-stub harness (`/tmp/d-harness.mjs`) drove the real `app.js` render/filter/booking code against the full 26-venue seed: 39/39 pass, including the cancel flow (click Cancel → row flips to a CANCELLED chip with no Cancel button, no reload). **Maven/Java are NOT installed in this VM, so the backend tests could not be run here — the 6 new tests (102 tests total across the project) must be confirmed with `mvn clean verify` on Ajey's Mac; they are written, not run.** Live end-to-end checks (photos/ratings rendering against the real stack, a real cancel flipping the chip) still need `docker compose up` on his Mac.

## 13b. Build requires JDK 21 — enforcer rule (2026-11-12)
- Ajey's Mac runs Java 25 by default (Homebrew). The project targets Java 21, but Maven tests also RUN on the Maven JDK, and Mockito's Byte Buddy (Spring Boot 3.2.3) cannot mock classes on Java 23+: `mvn verify` failed with "Mockito cannot mock JwtUtil / Java 25 is not supported by Byte Buddy". Not a code bug — a JDK mismatch. Fix: `maven-enforcer-plugin` in the parent pom now fails the build fast with a readable message unless the JDK is 21 (`[21,22)`). Fix on the machine: install Temurin 21 and set JAVA_HOME to it (see the enforcer message). Docker builds were unaffected — the images already use eclipse-temurin:21.

## 13c. AI test compilation fix (2026-11-12)
- `mvn verify` on Ajey's Mac failed in ai-service test compilation: `AiRecommendationServiceTest` lines 625/646 passed `LocalDate.of(2026, 11, 13)` as the 4th argument of `BookingClient.CreatedBooking`, whose record declares `String date` (it mirrors the Booking Service's JSON, where the date arrives as a string — production code does `LocalDate.parse(...)` where it needs a date, and `PastBooking` is declared the same way). Fixed the two test constructions to pass `"2026-11-13"`. The main code was correct; only the tests were wrong.

- Second AI test failure (same Mac run): `parseBookingIntent_bareBook_missingEverything` expected 3 missing pieces for "book a turf" but the code returns 2. The TEST was wrong, not the code: `parseIntent` deliberately maps "turf" to FOOTBALL (other tests rely on it), so sport is already known and only day + time are missing. Test corrected to expect 2, with an assertion locking in sport=FOOTBALL.

## Concurrency-safe booking + idempotency (2026-12-14)

Problem: booking creation is check-then-insert. Two concurrent
requests for overlapping slots could both pass the overlap check;
`SERIALIZABLE` isolation made PostgreSQL abort the loser as a 500.
And a client retrying after a network blip could create a duplicate
booking, because `POST /bookings` had no idempotency story.

Design:
- **Row lock per arena+day** (`booking_locks` table,
  `SELECT ... FOR UPDATE` via `BookingLockManager`): lock rows are
  created on demand in short transactions *before* the booking
  transaction (unique `lockKey` makes concurrent first-creation
  safe; doing it before avoids holding two pool connections), then
  locked in sorted order inside the transaction (no deadlocks), then
  overlap is re-checked against committed data. Loser gets a clean
  409. Works across instances because the lock is in the database;
  different arenas/days run in parallel. Trade-off: creates for the
  same arena+day serialise for the length of one short transaction —
  the right granularity, since that is exactly the contended
  resource. Lock rows are never deleted (tiny, bounded by
  arenas × days + keys used).
- **Idempotency-Key** (optional header): persisted on the booking
  with a SHA-256 payload fingerprint and a unique
  `(userId, idempotencyKey)` constraint. Same key + same payload →
  original booking returned; same key + different payload → 422;
  keys scoped per user; the key itself is also lock-serialised, so
  concurrent identical retries converge on one booking. Frontend
  keeps one key per attempt (reused on retry/double-click, fresh key
  when the slot changes); AI service sends a fresh UUID per call.
- Payments slice 1 is untouched: new bookings are still 15-minute
  PENDING holds, expired holds still free the slot (covered by a
  test), the sweeper needs no lock because expiry is time-based, not
  check-then-insert.

Proof (`BookingConcurrencyIdempotencyTest`, real JPA + H2, real
threads; production PostgreSQL honours the same `FOR UPDATE` +
unique-constraint semantics): 8 concurrent overlapping creates →
exactly 1 success, 7 clean 409s, 1 row; adjacent slots both succeed;
4 concurrent same-key retries → 1 booking, same id returned to all;
replay, 422 on key reuse with different payload, per-user key
scoping, expired-hold freeing. Booking-service 41 tests + ai-service
41 tests green in the VM (2026-12-14).

Interview explanation: "The overlap check alone has a race — two
requests can both see the slot free. I serialise creation per
arena+day with a database row lock, so the check and insert are
atomic across instances, and the loser gets a 409 instead of a 500.
Retries are handled with idempotency keys: the key and a payload
hash are stored with a unique constraint, so a retry returns the
original booking and key reuse with a different payload is rejected.
I proved it with a threaded integration test against a real
database, not mocks."

Resume bullets (plain words, only measured numbers):
- Made turf booking safe under concurrency: database row locking per
  arena+day so exactly one of 8 simultaneous overlapping requests
  succeeds and the rest get a clean 409, proven with a threaded
  integration test against a real database.
- Added idempotent booking creation (Idempotency-Key + payload hash +
  unique constraint) so client retries and double-clicks return the
  original booking instead of duplicating it; key reuse with a
  different payload is rejected.
- Replaced SERIALIZABLE-isolation aborts (500s) with lock-then-recheck
  in a Spring Boot microservice, keeping different arenas/days fully
  parallel and the 15-minute payment-hold flow intact.

## Redis cache + gateway rate limiting + observability (2026-12-14)

Third upgrade slice, aimed at scalability/fault tolerance: take the
public read path off Postgres, stop one client starving everyone
else, and make failures debuggable from logs/metrics.

### Arena search cache (arena-service, Spring Cache + Redis)
- Cache-aside on the list/search reads (`getAllArenas`, by city, by
  sport, by city+sport, by id) in one `arenas` cache with prefixed
  keys, 5-minute TTL (`ARENA_CACHE_TTL`), JSON values. Nearby search
  is deliberately not cached: lat/lng/radius make near-unique keys
  and results carry per-request distances.
- Create/update/delete evict the whole cache. Coarse, but correct:
  at seed-data scale, evict-all beats tracking which city/sport
  entries a write affects. Eviction is transaction-aware (deferred
  until commit) so a concurrent reader cannot repopulate stale data.
- Redis is an optimisation, never a dependency. A `CacheErrorHandler`
  logs + counts (`arena.cache.errors`) any Redis failure and falls
  through to Postgres; Lettuce timeouts are 500 ms; the Redis health
  indicator is disabled so a dead cache cannot mark the service
  DOWN; compose starts arena-service without waiting for Redis
  health; `SPRING_CACHE_TYPE=none` disables caching entirely.
  Cache hit/miss statistics feed `/actuator/metrics` (`cache.gets`).

### Rate limiting (api-gateway, token bucket)
- Per user (X-User-Id from the verified JWT) or per IP on public
  routes; defaults burst 100, refill 2/sec (sustained 120/min),
  configurable via `RATE_LIMIT_CAPACITY` /
  `RATE_LIMIT_REFILL_PER_SECOND`. Over limit: 429 + `Retry-After` +
  JSON body; rejections counted in
  `arena.gateway.rate_limit.rejected`. Health probes exempt.
- Honest limitation: buckets are in-memory = per gateway instance.
  Correct for one gateway; N gateways multiply the limit by N. The
  scale-out step is Redis-backed buckets (shared Lua script) behind
  the same filter contract.

### Observability (gateway + arena + booking)
- Actuator exposes only health/info/metrics (never env/beans/
  heapdump), health details hidden, liveness/readiness probes on.
  Gateway metrics still require a JWT; service metrics are not
  routed through the gateway at all.
- Correlation ID: gateway stamps/forwards `X-Request-Id`
  (validated — unvalidated headers are a log-injection vector),
  echoes it on the response, logs one completion line per request
  (method/path/status/duration). Arena/booking put it in the log
  MDC, so one ID greps across gateway + service logs.

Proof (VM, 2026-12-14; no live Redis — see limits): arena-service
37 tests (26 existing + 6 cache + 2 correlation + 3 full-context),
api-gateway 13 (7 JWT + 4 rate-limit + 2 correlation), booking 43
(41 existing + 2 correlation). The full-context test boots
arena-service with the Redis cache pointed at a dead port and
verifies search still serves from the DB, health/liveness/readiness
are UP, and metrics are exposed. Cache tests verify hit-avoids-DB,
case-insensitive city keys, eviction on create/update/delete, a
throwing cache falling through to the DB, and JSON round-trip.

Interview explanation: "Arena search is the public read-heavy path
and changes rarely, so I cache it in Redis with a 5-minute TTL and
evict on writes. The important part is failure behaviour: if Redis
dies, requests fall through to Postgres and health stays UP — the
cache can never take the site down. At the gateway I rate-limit per
user with a token bucket so one client can't starve others, and
every request carries a correlation ID from gateway to services so
logs line up. I proved the Redis-down path with a full-context test
pointed at a dead port."

Resume bullets (plain words, only measured numbers):
- Cached public arena search in Redis (Spring Cache, 5-min TTL,
  evict-on-write) with graceful degradation: a full-context test
  with Redis absent proves search still serves from Postgres and
  health probes stay UP.
- Added per-user/IP token-bucket rate limiting at the API gateway
  (429 + Retry-After, health probes exempt), with rejection metrics
  in Actuator.
- Wired end-to-end correlation IDs (gateway → services, log MDC)
  and locked Actuator down to health/info/metrics with
  liveness/readiness probes across services.

## Payments checkout + owner dashboard + refunds (slices 2–5, 2026-12-14)

Completes the payments/owner plan. Slice 1 created PENDING 15-min
holds + Razorpay orders; this adds the money actually moving and
the owner side.

> **REFUND POLICY — Ajey picked "12h rule then 50%" (2026-12-14).
> Interpretation implemented, please correct if wrong:**
> cancel **≥12 hours** before slot start → **full refund**;
> cancel **<12 hours** before slot start → **50% refund**;
> **after the slot starts → no refund and the booking cannot be
> cancelled** (409). Unpaid holds cancel free any time.

### Slice 2 — Checkout + verification + webhook
Payment flow:
```
POST /bookings                -> PENDING hold (15 min), UNPAID
POST /bookings/{id}/payments/order -> Razorpay order (idempotent)
Checkout.js (browser)         -> user pays (test mode)
POST /bookings/{id}/payments/verify -> server recomputes HMAC-SHA256
                                  (order_id|payment_id, key secret)
                               -> CONFIRMED + PAID, events published
POST /bookings/payments/webhook -> Razorpay server-to-server,
                                  X-Razorpay-Signature over raw body
                                  (webhook secret), reconciliation
```
- Confirmation happens ONLY on a verified signature. Amount and
  currency are re-checked server-side against the booking total;
  an expired hold can never confirm, even with a valid signature.
- Confirm is idempotent both ways: verify-after-webhook,
  webhook-after-verify and double-clicks return current state with
  no duplicate events. `payment.failed` marks the payment FAILED
  and keeps the hold until expiry so the user can retry (a retry
  creates a fresh order; the failed row stays as audit).
- Webhook route is public at the gateway (Razorpay has no JWT);
  security is the signature. The gateway also strips spoofed
  `X-User-Id`/`X-User-Role` on ALL public routes now, and
  `GET /arenas/mine` is explicitly NOT public.
- Frontend: booking submit opens Checkout immediately, My Bookings
  shows payment chip + "Pay now" + live hold countdown (mm:ss) for
  PENDING holds. Dismissing Checkout keeps the hold payable.
- Events: `PAYMENT_SUCCEEDED`, `PAYMENT_FAILED` (+ slice 5 below)
  on `booking-events`; notification-service logs summaries.

### Slice 3 — Owner arena management
- `GET /arenas/mine` (ARENA_OWNER only), `ownerId` in ArenaResponse.
- Create/update/delete enforce ownership (403 otherwise, as before);
  delete now refuses with 409 when future CONFIRMED bookings or live
  PENDING holds exist (asks booking-service
  `GET /bookings/arena/{id}`, fails closed with 503 if it is down —
  never orphan paid bookings). Cache eviction on write unchanged.
- **Seed trap fixed:** all 26 seeded arenas now belong to the owner
  account (id 2, `owner@arena.com`); before, 25/26 belonged to the
  player. `ON CONFLICT DO NOTHING` means existing local DBs need
  `docker compose down -v` ONCE, then `up`, to reseed.
- Frontend owner dashboard: stat cards, my-arenas table,
  add/edit/delete arena form (409 from the delete guard is shown).

### Slice 4 — Owner bookings + revenue
- `GET /bookings/owner?from=&to=` and `GET /bookings/owner/revenue`
  (default period: last 30 days). Ownership by construction: arena
  ids come from arena-service `/arenas/mine` for the caller, so
  another owner's bookings can never appear; a PLAYER gets empty.
- Revenue sums CONFIRMED + PAID only, total + per arena;
  PENDING/CANCELLED never count; refunded amount reported
  separately (refunded bookings are CANCELLED, already excluded —
  subtracting again would double-count).
- Frontend: date-range inputs, bookings table, revenue cards.

### Slice 5 — Cancellation + refunds (policy above)
- Cancel is idempotent: re-cancelling returns the cancelled booking,
  no second refund, no error.
- Paid cancel: gateway refund runs BEFORE any state change, so a
  refund failure leaves the booking CONFIRMED (never silently
  cancel a paid booking). Full → `REFUNDED`, half →
  `PARTIALLY_REFUNDED` (booking + payment), refund id/amount stored,
  `PAYMENT_REFUNDED` + `BOOKING_CANCELLED` events, slot freed.
- Frontend cancel button previews the exact refund
  ("Cancel · full refund ₹1000" / "Cancel · 50% refund ₹500") with a
  confirm dialog; the server recomputes and is the source of truth.
- Not built: owner-initiated cancel, separate refund endpoint
  (cancel is the only refund path — one path, no double refunds).

Proof (VM, 2026-12-14; gateway mocked, no live Razorpay/Postgres/
Redis — see limits): booking-service 66 tests (incl. 16 new
verify/webhook/refund + 7 owner/cancel), arena-service 41 (4 new
owner/delete-guard), api-gateway 16 (3 new webhook/mine/spoofing),
notification 4. Frontend `node --check` clean; no frontend test
harness exists.

Interview explanation: "A booking is a 15-minute hold first, so
payment is never decoration on a confirmed slot. Checkout returns
a signature, but I never trust the browser — the server recomputes
the HMAC and re-checks the amount before confirming, and a
signature-verified webhook reconciles the case where the browser
closed mid-payment. Both paths are idempotent. Refunds follow a
12-hour policy — full before, half inside — and the refund call
runs before any state change, so a gateway failure can't cancel a
paid booking. Owner views are scoped by construction: bookings are
only ever queried for arena ids the arena service says you own,
and deleting an arena with future bookings is refused, failing
closed if booking-service is down."

Resume bullets (plain words, only measured numbers):
- Built end-to-end Razorpay payments for a Spring Boot booking
  system: 15-minute holds, server-side HMAC signature verification,
  amount re-checks, and a signature-verified webhook for
  reconciliation — both confirm paths idempotent, proven by 16
  mocked-gateway tests.
- Added policy-based refunds (full ≥12h before slot, 50% inside
  12h, none after start) where a gateway failure leaves the booking
  confirmed instead of silently cancelling a paid slot.
- Built an owner dashboard (own arenas CRUD with a future-booking
  delete guard that fails closed, bookings + revenue scoped by
  ownership) across three microservices.

Live-test needs (Ajey's Mac): free Razorpay test keys
(`rzp_test_...`) in `.env` — booking-service refuses to start
without `RAZORPAY_KEY_ID`/`RAZORPAY_KEY_SECRET` (fail-fast, since
slice 1); `RAZORPAY_WEBHOOK_SECRET` only for webhook testing, which
also needs a public URL (ngrok/deployment — Razorpay cannot reach
localhost). `docker compose down -v` once for the seed fix. Test
payment: UPI `success@razorpay`.

## Bugfix (2026-12-14, live test): countdown reload loop + rate-limit defaults

Bug: during the first live Docker/Razorpay test, My Bookings showed
"Could not load bookings: rate_limited" and the gateway logged
~9000 GET /bookings/my per minute. The rate limiter was doing its
job; the frontend was hammering it.

Cause: `startHoldCountdown()` in frontend/app.js — when a PENDING
hold's countdown hit zero, tick() called loadMyBookings(), which
re-rendered and restarted the countdown, whose first tick saw the
same expired-but-still-PENDING hold at zero and reloaded again.
Infinite loop for as long as the server kept returning that hold
as PENDING.

Fix: expiry reloads at most once per (bookingId, holdExpiresAt)
(`state.holdExpiryReloadedFor` guard); the interval is cleared
before reload and never stacked across re-renders; a reload
triggered on first tick does not arm an interval on detached
nodes. `loadMyBookings()` also coalesces concurrent calls (one
in flight + at most one queued follow-up). Verified with a Node
harness extracting the real countdown code: expired hold =
exactly 1 reload across re-renders, distinct expiry = 1 more,
live hold ticks then reloads once at expiry, mixed live+expired
= 1 reload with interval armed for the live hold. `node --check`
clean. No frontend test harness in repo, harness was ad-hoc.

Rate-limit defaults raised so normal SPA use never trips them:
burst 100 -> 300, refill 2/sec -> 10/sec (600/min sustained) in
gateway application.yml, RateLimitFilter @Value defaults,
docker-compose defaults and .env.example. Env overrides
(RATE_LIMIT_CAPACITY / RATE_LIMIT_REFILL_PER_SECOND) unchanged —
note an explicit .env value still wins over the new defaults.
Gateway tests: 16/16 green (defaults are not asserted in tests;
filter logic unchanged).

## Frontend redesign — floodlit turf (2026-12-15)

Full visual redesign, frontend only (`frontend/index.html`, `style.css`,
copy touches in `app.js`, new `frontend/DESIGN.md` with the design plan).
Direction: a turf at night under sodium floodlights — pitch ink `#12291D`,
turf green `#1E6B45`, floodlight `#F6F3E7`, chalk `#E3DCC4`, sodium amber
`#E99B2F`, clay `#B8432B`, dusk `#22355C`; Anton display + Archivo body.
Memorable element: chalk centre-circle/halfway line across the hero band.
Arena cards are tickets with a dashed perforation; bookings/owner tables are
scorebook rows with stamped status tags; selected slot fills amber.
FontAwesome and emoji icons removed (inline SVG). All element IDs, API calls,
Razorpay flow, idempotency keys and the hold-countdown once-per-expiry guard
are unchanged. Responsive to mobile, visible focus, reduced-motion respected.

## Bugfix (2026-12-15): duplicate seeds, missing cancel button, AI policy answers

Three live bugs from Ajey's Docker test. No seed rows changed in
this pass (venue data integrates separately); `data.sql` gained
only the dedupe/index block at the top.

### 1. Same turf 3x in "All" — seeds re-inserted every restart

Cause: `data.sql` runs on every startup
(`spring.sql.init.mode=always`) and every seed INSERT ends in
`ON CONFLICT DO NOTHING`, but `arenas` had **no unique
constraint**, so nothing ever conflicted and each restart
re-inserted the whole seed set.

Fix, at the top of `arena-service/.../data.sql`, before any seed
INSERT, in order:

1. **Owner merge**: on a DB seeded before the slice-3 ownership
   fix, originals have `owner_id=1` and only the duplicate copies
   carry `owner_id=2`; a keeper whose duplicate belongs to the
   seed owner inherits it first (else dedupe would resurrect the
   empty owner dashboard). No-op on a freshly reseeded DB.
2. **Dedupe**: per `(lower(name), lower(city))` keep the lowest
   id (the original row), delete later copies. Bookings live in
   booking-service (own DB, `arena_id` a plain Long, no FK), so
   deleting duplicate arena rows breaks no foreign key — but a
   booking made by picking a duplicate copy would orphan (it
   shows as "Arena #<id>" in My Bookings; the booking itself is
   untouched), because repointing across databases is impossible
   in SQL. Keeping the original lowest id is the mitigation.
   The DELETE is written in the Postgres/H2 common subset
   (subquery, no `USING`) so the test executes it verbatim.
3. **Unique index** `arenas_name_city_unique_idx` on
   `(lower(name), lower(city))` (Postgres expression index;
   `data.sql` only runs against Postgres — H2 tests set
   `spring.sql.init.mode=never`). The seeds' bare
   `ON CONFLICT DO NOTHING` now actually conflicts, so reseeding
   is a no-op. Deliberately **not** a JPA
   `@Table(uniqueConstraints=...)`: `defer-datasource-initialization=true`
   means Hibernate DDL (`ddl-auto: update`) runs *before*
   `data.sql`, so an entity constraint would be attempted against
   a still-duplicated table and could fail startup before the
   dedupe runs — and it would be case-sensitive `(name, city)`,
   not the `lower()` semantics needed. Side effect, by design:
   the owner API can no longer create two arenas with the same
   name in the same city — that is now a 409 with a plain message
   (`DataIntegrityViolationException` handler in arena
   `GlobalExceptionHandler`), not a 500.

**Existing DB: no `docker compose down -v` needed for this fix.**
Next arena-service startup merges ownership, deletes the
duplicates, creates the index, and the seed INSERTs no-op.
(This supersedes the old slice-3 note in `data.sql` that said
`down -v` once for the ownership fix.)

Frontend defence in depth (`frontend/app.js`): `dedupeArenas()`
drops duplicates by id and by lower(name)+lower(city), keeping
the first copy; applied in `loadArenas`, `loadNearbyArenas`
(after the nearest-first sort, so the nearest copy wins) and
again in `renderArenas` so filter re-renders can never paint a
venue twice. `loadArenas` also coalesces concurrent calls like
`loadMyBookings` (one in flight + at most one queued follow-up
that re-reads the search inputs), so racing responses can no
longer land stale-last.

Tests: new `ArenaSeedIdempotencyTest` (2) — extracts the real
owner-merge UPDATE and dedupe DELETE from `data.sql` and runs
them verbatim on H2 (PostgreSQL mode): duplicates incl. a
case-variant collapse to the lowest id with owner merged, then
seed-style `ON CONFLICT DO NOTHING` inserts run twice insert
nothing. The expression index itself is Postgres-only syntax H2
cannot parse, so the test asserts its presence/position in
`data.sql` (before the first INSERT, with `lower(name)` /
`lower(city)`) and executes the plain-column equivalent to prove
the conflict no-op; case-insensitive uniqueness in production
rests on that index, not on the H2 run. Also added the missing
sport-only BADMINTON-includes-BOTH service test.

### 2. Confirmed booking had no cancel button

Cause: `cancelLabel()` returned `null` once the slot had
started, and `renderBookings` silently rendered nothing — which
read as "cancel is broken". Also `refundPreview` appended
`":00"` blindly, so an `HH:mm:ss` startTime became the invalid
`HH:mm:ss:00` (NaN date, wrong label).

Fix (`frontend/app.js`): `parseSlotStart()` normalises
`HH:mm`/`HH:mm:ss` (and single-digit hour) before parsing;
`cancelAction()` returns `{label, disabled}` for every
CONFIRMED/PENDING row — PENDING future: "Cancel hold";
CONFIRMED+PAID future: "Cancel · full/50% refund ₹X" (12h rule,
exactly-12h = full, mirroring the server); CONFIRMED unpaid:
"Cancel"; slot started (either status): a **disabled** "Slot
started — cannot cancel" button with an explanatory title,
never a missing control. Verified with a Node harness extracting
the real functions: 19/19 (boundaries at exactly 12h and exactly
slot start, `HH:mm:ss`, dedupe by id and name+city). Harness is
ad-hoc in `/tmp`, as with the loop fix — no frontend test runner
in repo. `node --check frontend/app.js` clean.

Note: the server still allows cancelling a PENDING or
legacy-unpaid CONFIRMED booking after slot start; the UI now
disables it per the stated policy. Paid bookings were already
refused server-side after start.

### 3. AI assistant: policy answers, ratings, ranking, alternatives

`ai-service/.../AiRecommendationService.java`:

- **Policy questions answered deterministically before Groq and
  before search/booking parsing** (`policyReply`, fallback=true,
  never labelled Groq): refund policy (full ≥12h, 50% <12h,
  cannot cancel/no refund after start), how to cancel (My
  Bookings Cancel button; the assistant cannot cancel from
  chat), the 15-minute PENDING hold (pay from My Bookings or
  the slot is released), how payment works (Razorpay checkout
  from "Pay now"), and how booking works. No refund settlement
  timeline is promised. Patterns are question-shaped so booking
  requests are not hijacked (tested).
- `ArenaSummary` now carries `rating`/`reviewCount` (Jackson by
  name from the Arena DTO; 8-arg constructor kept for existing
  callers). `formatLocalReply` shows "★ 4.85 (67 reviews)" only
  when a real rating exists — unrated arenas get no star line,
  never ★ 0. Rating is displayed exactly as stored in both the
  AI reply and the frontend card/detail (`ratingText` in
  `app.js`): one-decimal rounding made them disagree on 4.85
  (Java formatter 4.9 vs JS `toFixed` 4.8), so neither rounds.
  Card and detail already rendered `photoUrl`/`rating`/
  `reviewCount` correctly — verified, unchanged apart from the
  rounding.
- **Ranking**: "best rated" sorts rating desc → review count
  desc → price asc, unrated last, with a note naming the order
  (and admitting when none/some are unrated); "cheapest" sorts
  price asc with a "Ranked cheapest first" note. The note rides
  the context line, so Groq gets the ranked list and the note
  too.
- **Empty search** now answers locally (not via Groq with an
  empty list) plus the nearest real alternative from one
  unfiltered lookup: cities that have the requested sport
  (BOTH counts), sports present in the requested city, or the
  cheapest real price when a budget filtered everything out.
  Built only from real arenas; nothing suggested when the full
  list is empty/unreachable.
- Suggested prompts (`frontend/index.html`): added "Best rated
  arenas in Pune", "Refund & cancellation policy", "How the
  payment hold works"; badminton prompt already existed. All
  previous prompts kept.

### Tests (JDK 21, Maven 3.9.9)

- arena-service: **44/44** (ArenaServiceTest 31 incl. new
  BADMINTON-includes-BOTH, ArenaCacheTest 6, CorrelationId 2,
  Observability context 3, new SeedIdempotency 2)
- ai-service: **47/47** (41 existing + 6 new: refund rules,
  cancel/hold/payment, non-hijack, rating in reply, best-rated
  ranking, empty-search alternatives)
- booking-service: **66/66**, api-gateway: **16/16** (unchanged,
  run to confirm no regression)
- Frontend: `node --check` clean; extracted-logic harness 19/19.

Honest limits: the Postgres expression index and the dedupe
against Ajey's real duplicated DB are not executed here (no
Docker/Postgres in VM) — dedupe SQL is H2-verified verbatim and
the index is asserted textually; first live startup is the real
proof. AI policy/ranking logic is unit-tested as pure functions;
the `answer()` wiring (policy-first, empty-search extra lookup)
is compile- and review-verified, not integration-tested against
a live arena-service. Maven note: settings must live in
`/root/.m2/settings.xml` (Java `user.home` is `/root` even
though `$HOME` is `/home/hatch`) — regenerated from the current
proxy env, mode 600, after the rotated password broke downloads.

### Venue data (2026-12-15)
- 9 real badminton courts added (3 each Lucknow/Pune/Bangalore,
  Places records: address/coords/phone/hours; rating where
  returned). price_per_hour 400 is an unverified placeholder —
  no venue price was returned; owner can edit.
- Rating/review_count backfilled for 20 existing turfs (Places /
  web Google-rating snippets). Glory Multisports Turf left null
  (conflicting sources). No new cover photos: research returned
  only signed/expiring CDN URLs, which must not be hotlinked;
  existing 5 local photos remain, others show the designed
  no-photo card.

## AI assistant session memory + cover pictures (2026-12-15)

Screenshot bug: "book for 6 am morning 15 dec" → assistant asked
sport/city → "lucknow, football nxt gen" → assistant forgot the
date/time and re-asked → repeat → Groq raw-markdown table, no
booking → "Book" → local engine asked day/time again. Root
causes: memory held only sport/city/budget (date/time/arena were
explicitly never inherited), booking only triggered when "book"
was in the same message, and non-booking turns went to Groq with
no state, emitting markdown the chat renders literally.

Fix: server-side session slots (sport, city, budget, group,
arena id+name, date, start/end, time word, numbered choices,
awaiting-confirmation) keyed by gateway-verified user id +
frontend sessionStorage session id (sent as `sessionId` in
POST /ai/chat, optional for old clients; logged-out slots are
adopted on login). Slots merge across turns, new values win,
known slots are never re-asked. Complete multi-turn bookings
show an availability-checked summary; "book"/"yes"/"confirm"
creates the 15-min hold and the frontend jumps to My Bookings
to pay. One-shot complete bookings still book directly.
Numbered choices ("2") and arena-name picks are remembered.
Dates: "15dec", "15th Dec", "Dec15" parse; no-year dates resolve
to next occurrence; past date/time rejected keeping other slots.
Groq removed from the chat path — one deterministic voice owns
state/booking/policy; replies are plain text (numbered lists,
₹, no markdown/emoji, cleanReply guard), frontend bubble is
textContent + pre-wrap, model/local-engine labels removed.
Policy answers unchanged.

Cover pictures: real local photos exist for 5 venues (Force
Playing Fields, Impetus Sporting, Whitefield United, Forza
Football, Playon Sports Arena). Places/web research returned no
stable licence-clear real photo URLs for the other 27 seeded
venues (signed/expiring CDN only; e.g. NXT Gen Arena page has no
usable image URL), so they get designed generic illustrated
covers by sport — `generic-football-night.jpg` (46KB),
`generic-football-day.jpg` (49KB), `generic-badminton-court.jpg`
(61KB), all 1200x800 — via data.sql backfill
(`WHERE photo_url IS NULL`, real photos never overwritten) plus
a frontend `coverFor()` fallback for owner-created arenas.
Generic covers are illustrations, alt text says so; they do not
claim to be the venue. No card/detail hero is empty any more.

Tests: ai-service 53/53 (47 existing + compact dates, confirm/
choice parsing, cleanReply, screenshot-sequence multi-turn
ending in hold #99, numbered-choice booking, past-date
rejection). Frontend node --check clean.

## AI efficiency: cache, Hinglish/typos, evals + metrics (2026-12-15)

Cache + faster: arena list cached in ai-service per city+sport
(60s TTL, in-flight coalescing, failures not cached, budget
filtered on the cached list); booked-slot checks cached per
arena+day (10s, evicted on hold/slot-taken; booking-service
locking still authoritative). Chat sessions now also stored in
Redis (30 min TTL) with in-memory fallback — Redis down only
logs a warning, health indicator disabled. Deterministic-first
routing unchanged; Groq stays out of booking/policy.

Smarter understanding: Hinglish (kal/parso/aaj, subah/shaam,
"kal subah 6 baje", Hindi weekdays, chahiye, haan/pakka/book
kar do, refund milega, sabse sasta, hum 10 log), budgets
(under 800 / 800 tak / max 1k / 1.5k se kam), city/sport
synonyms (lko, blr, bombay, footbal), fuzzy arena names
(edit distance + token overlap; nxtgen -> NXT Gen, primeply ->
PrimePlay). Ambiguous matches show numbered choices and never
guess-book (fixed a one-shot path that booked the cheapest of
two close matches). Suggested prompt added: "Kal subah 6 baje
Lucknow mein football turf book kar do".

Evals + metrics: ai-evals.jsonl 50 flows / 70 turns (search,
booking, multi-turn, policy, Hinglish, typos, ambiguous, past
date, logged-out) run in mvn test/CI, asserting replies,
booking calls and no markdown/emoji. Measured in VM with mocked
downstream: 50/50 pass, avg reply ~8 ms/turn (local mocked
latency, not production). Micrometer meters: chat requests by
intent, reply latency timer, fallbacks by reason, booking
intents vs holds created (conversion), cache hits/misses,
Redis session hits/errors — see ai-service/README.md for how to
read /actuator/metrics. Kaggle evaluated, nothing downloaded or
copied: no clearly-licensed dataset matches Hinglish turf
booking (MultiWOZ/BANKING77/CLINC150 domain-mismatched, Hinglish
sets are hate-speech/stopwords); documented as future options.

Tests: ai-service 58/58 (53 existing + eval set, arena-cache
single-HTTP, metrics, Redis session round-trip + fallback,
Hinglish/fuzzy units). Frontend node --check clean. No live
Redis/arena/booking proof in VM (no Docker); Mac rebuild is the
live check.

Resume bullets (plain words):
- Made the booking chat assistant understand Hinglish and typos
  (for example "kal subah 6 baje" and misspelled arena names),
  asking with numbered choices instead of guessing when unsure.
- Cached arena and availability lookups and moved chat memory to
  Redis with a safe fallback, so repeat questions answer faster
  and conversations survive restarts.
- Built a 50-conversation test set that runs in CI on every
  change, plus live counters for chat volume, reply speed,
  failures and how many chats end in a booking.

## Load test + security hardening (2026-12-15)

Security audit fixes:
- CORS wildcard removed: explicit `CORS_ALLOWED_ORIGINS`
  (default localhost:3000/127.0.0.1:3000), credentials enabled,
  only needed headers incl. Idempotency-Key/X-CSRF-Protection.
- JWT moved from localStorage to httpOnly `af_token` cookie
  (SameSite=Lax, Secure configurable via AUTH_COOKIE_SECURE,
  logout clears it, old localStorage token deleted on load).
  Bearer header still works for API clients/load tests.
  Cookie-authenticated mutations require X-CSRF-Protection: 1.
- Gateway security headers on every response (nosniff, frame
  deny, no-referrer, deny-all API CSP, permissions policy);
  SPA CSP meta allows only self, Google Fonts and Razorpay
  Checkout/frame/connect.
- Log leakage fixed: gateway/service DEBUG defaults -> INFO,
  Spring Cloud Gateway observation header filters -> WARN
  (their DEBUG dumped Authorization), token length/user debug
  logs removed, Hibernate SQL logging off by default.
- Auth brute-force bucket: login/register per IP burst 10,
  refill 10/min, separate from general bucket.
- Compose: DB/Kafka/Redis/Kafka-UI and internal service ports
  bind 127.0.0.1 only; gateway 8080 + frontend 3000 published.
  (Downstream X-User-Id trust requires gateway-only entry.)
- Validation tightened: email/password/role, arena address/
  city/price/photo URL, booking arenaId positive, AI message
  and session id size/charset. Audit found no innerHTML use
  (textContent throughout) and only parameterised JPQL.
- Actuator verified: health/info/metrics only, details never
  (auth health details also set to never).

Load test: `tools/load-test.mjs` (Node 18+, no installs) —
search reads, concurrent same-slot booking (exactly one
winner), idempotent retries, AI chat, rate-limit 429 phase;
prints throughput/error rate/p50/p95/p99, books ~60 days out,
never pays, cancels its holds. Validated in VM against a mock
stack only; real numbers come from Ajey's Mac run — none are
claimed here. OWASP dependency-check was attempted in VM and
timed out downloading vulnerability data (no report produced);
Spring Boot 3.2.3 is old and an upgrade is deferred, not hidden.

Tests: gateway 20/20, auth 16/16, arena 44/44, booking 66/66,
ai 58/58, notification 4/4; node --check clean.

Resume bullets (plain words):
- Hardened a microservices booking app: moved login tokens to
  httpOnly cookies with CSRF protection, restricted CORS to
  named origins, added security headers, and stopped debug
  logs from leaking credentials.
- Added a stricter rate limit on login/register and bound
  internal service/database ports to localhost so the gateway
  is the only public entry point.
- Built a no-dependency load test proving search, same-slot
  booking races, idempotent retries, chat and rate limiting
  under concurrent HTTP load with p50/p95/p99 reporting.

## 2026-12-15 — AI date parsing, confirm modal, free hosting plan

- AI date parsing: "tmrw", "tommorw", "tommorow", "tmr", "2moro"
  and near-miss spellings of tomorrow/today now parse as dates,
  never as arena names. Bare day-of-month ("16", "16th",
  "tommorw 16") resolves while a date is still missing. The
  "couldn't find an arena called X" reply only fires for
  plausible name attempts, not date/time/sport/city words.
  Eval set grew 50 -> 58 flows with the exact screenshot
  messages ("turf tmrw 4 am", "tommorw 15" variants).
- Native browser confirm() replaced everywhere (cancel/refund,
  delete arena) with a styled in-app modal: "Keep booking" /
  "Cancel and refund ₹X", Esc and backdrop dismiss, focus moves
  to the safe button and returns afterwards.
- HOSTING.md: free-hosting plan checked 15 Dec 2026. Primary:
  Oracle Cloud Always Free A1 VM (now 2 OCPU/12 GB) running the
  compose stack behind Caddy — docker-compose.prod.yml +
  Caddyfile added, frontend uses same-origin API off localhost.
  Render/Neon/Upstash/Aiven and Railway/Fly/Koyeb assessed with
  sources; Upstash Kafka discontinued Mar 2025, Aiven free
  Kafka is the managed fallback.
- Bonus fix found by the new eval: findNearestFreeSlot looped
  forever for a 23:59 close (LocalTime wraps past midnight);
  now minute arithmetic.
