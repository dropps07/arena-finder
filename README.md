# Arena Finder

A turf-booking platform for Lucknow, Pune and Bangalore that treats the hard parts as the product: it cannot double-book a slot, payments confirm only after server-side signature verification, and an AI assistant that understands Hinglish books through the same hold-and-pay flow as the UI.

![Java 21](https://img.shields.io/badge/Java-21-orange)

**Status:** actively developed portfolio project, December 2026. Payments run in Razorpay **test mode** (no real money), there is no live demo yet, and there is no licence file yet — so default copyright applies; ask before reusing code. It runs locally with Docker Compose, and [HOSTING.md](HOSTING.md) documents a genuinely-free deployment path (Oracle Cloud Always Free VM + Caddy).

Try it:

```bash
git clone https://github.com/dropps07/arena-finder.git
cd arena-finder
cp .env.example .env   # add Razorpay test keys + a JWT_SECRET, see Getting started
docker compose up -d --build
# open http://localhost:3000 — seed logins: player@arena.com / owner@arena.com, password123
```

## Screenshots

## Landing Page
<img width="1470" height="797" alt="Screenshot 2026-12-15 at 2 06 32 AM" src="https://github.com/user-attachments/assets/512fdcc0-b2e2-4178-bb5b-4b954816e8ba" />


## Turf Detail Page
<img width="711" height="661" alt="Screenshot 2026-12-15 at 2 07 14 AM" src="https://github.com/user-attachments/assets/8382ec43-51b7-42b0-b086-26b76458fd7b" />

## Bookings 
<img width="1101" height="739" alt="Screenshot 2026-12-15 at 2 08 02 AM" src="https://github.com/user-attachments/assets/e4a5aedc-dec7-4e0b-894e-f58b8e3ea1cb" />

## Ai Chat
<img width="1004" height="670" alt="Screenshot 2026-12-15 at 2 07 40 AM" src="https://github.com/user-attachments/assets/99249966-d32e-489e-b6e6-0f4e4f67e1d7" />

## Why this exists

Booking apps are a common portfolio project; most stop at CRUD and a search box. Arena Finder is built around the failure modes a real booking system has to survive, each one proven rather than asserted:

- **Two people, one slot.** A per-arena/day database row lock serialises overlapping attempts. Load-tested: 20 concurrent same-slot bookings → exactly 1 winner, 19 clean `409`s.
- **Retries.** `Idempotency-Key` support with a payload fingerprint: same key + same payload returns the original booking, same key + different payload returns `422`. Ten concurrent retries produced one booking id.
- **Payments that lie.** The server confirms only after HMAC signature verification, re-checks amount and currency, never confirms an expired hold, and reconciles via webhook when the browser closes mid-payment. Refunds follow a stated policy (full ≥12h before the slot, 50% inside 12h, none after start) and run before the booking state changes.
- **An assistant that must not hallucinate a booking.** Booking and policy turns never reach an LLM. A deterministic engine parses Hinglish and typos ("kal subah 6 baje", "tmrw", "800 tak"), remembers slots across turns in Redis, asks instead of guessing on ambiguous names, and is covered by a 58-flow eval set in CI.
- **Abuse.** Gateway token-bucket rate limiting (a 99,474-request/10s burst was absorbed with `429`s, downstream unaffected), httpOnly cookie auth with a CSRF check, explicit CORS origins, security headers, and internal ports bound to localhost.

What it deliberately is not: a production booking business. Prices are researched, not owner-verified; payments are test-mode; notifications are logged, not emailed. If you need to run a real venue today, use an established platform such as Playo. If you want to read, run, and stress a booking system whose guarantees are tested, this is that.

## Key features

- **35 real venues** — football turfs and 9 badminton courts across Lucknow, Pune and Bangalore, researched by hand (address, coordinates, hours, phone), Google ratings for 20. See [Data](#data--where-the-venues-come-from) for what is and is not verified.
- **Search** — case-insensitive city, sport and max-price filters, sorting, and "Near me" (browser geolocation, venues within 15 km, nearest first; denied location falls back to city search and never fakes a position).
- **Booking + payments** — 15-minute payment holds that release automatically, Razorpay Checkout, webhook reconciliation, policy-based refunds previewed in the UI before you confirm.
- **Owner dashboard** — owners manage their venues (ownership checks, delete blocked while future bookings exist), see bookings, and track revenue over a date range.
- **AI assistant** — multi-turn slot memory, Hinglish/typo tolerance, fuzzy arena matching, numbered choices when ambiguous, deterministic policy answers, Actuator metrics for intent/fallback/conversion/latency.
- **Hardened gateway** — rate limiting with `Retry-After`, correlation IDs, cookie auth, brute-force limit on login/register.

## Getting started

### Prerequisites

| Tool | Why |
|---|---|
| Docker + Docker Compose | Runs the whole stack (6 services, gateway, 3 Postgres, Kafka, Redis) |
| Java 21 (Temurin) + Maven 3.9+ | Only for running tests or a single service outside Docker; the build enforcer fails fast on other JDKs |
| Razorpay test account (free) | Booking service refuses to start without test keys; no KYC or bank account needed for test mode |
| Node 18+ (optional) | Load test script, frontend syntax check |

### Setup and first run

```bash
git clone https://github.com/dropps07/arena-finder.git
cd arena-finder
cp .env.example .env
```

In `.env`, set at minimum `RAZORPAY_KEY_ID` / `RAZORPAY_KEY_SECRET` (Test Mode keys, `rzp_test_…`, from the Razorpay dashboard) and `JWT_SECRET` (`openssl rand -hex 32`). Then:

```bash
docker compose up -d --build
```

- App: http://localhost:3000
- API (via gateway, the only API port you need): http://localhost:8080
- Kafka UI: http://localhost:8090

Seed accounts: `player@arena.com` / `password123` and `owner@arena.com` / `password123` — the owner owns all seeded venues, so the owner dashboard has data immediately. Verify the stack is up with `curl http://localhost:8080/actuator/health/readiness`.

> [!NOTE]
> The first build is slow: each service image downloads its own Maven dependencies. Re-running reuses cached layers. Test payments: UPI `success@razorpay`, or card `4111 1111 1111 1111` with any future expiry/CVV.

## Technology stack

| Layer | Tech |
|---|---|
| Language | Java 21 (enforced by the build) |
| Backend | Spring Boot 3.2.3 microservices, Spring Cloud Gateway |
| Data | PostgreSQL 16, one database per service, JPA/Hibernate |
| Cache / sessions | Redis (arena search cache, AI session state, graceful fallback) |
| Messaging | Kafka (booking/payment events → notification service) |
| Payments | Razorpay test mode: Checkout.js, server-side verification, webhooks |
| AI | Deterministic intent/slot engine; Groq (`openai/gpt-oss-20b`) phrases search replies only, never booking/policy |
| Frontend | Plain HTML/CSS/JavaScript, no build step |
| Infra | Docker Compose, Maven, Actuator metrics, GitHub Actions CI |

## Architecture

```mermaid
flowchart LR
    Browser -->|localhost:3000| FE[Frontend<br/>nginx, static]
    FE -->|localhost:8080| GW[API Gateway<br/>auth · rate limit · tracing]
    GW --> AUTH[auth-service :8081]
    GW --> ARENA[arena-service :8082]
    GW --> BOOK[booking-service :8083]
    GW --> AI[ai-service :8085]
    AUTH --> AUTHDB[(auth Postgres)]
    ARENA --> ARENADB[(arena Postgres)]
    ARENA <--> REDIS[(Redis)]
    BOOK --> BOOKDB[(booking Postgres)]
    BOOK -->|Razorpay API| RZP[Razorpay test mode]
    BOOK -->|booking/payment events| KAFKA[Kafka]
    KAFKA --> NOTIF[notification-service :8084]
    AI <--> REDIS
    AI -->|availability / holds| BOOK
    AI -->|search| ARENA
```

The browser only talks to the gateway. Downstream services trust gateway-set `X-User-Id`/`X-User-Role` headers (spoofed copies are stripped on public routes), which is why their ports bind to `127.0.0.1` in Compose. No service queries another service's database; cross-service reads go through REST.

**Booking + payment flow:** `POST /bookings` takes the row lock, re-checks overlap, and creates a `PENDING` hold (15 min) → `POST /bookings/{id}/payments/order` creates a Razorpay order → Checkout collects payment → `POST /bookings/{id}/payments/verify` checks the HMAC signature and confirms → `POST /bookings/payments/webhook` reconciles anything that finished after the tab closed → `PUT /bookings/{id}/cancel` refunds per policy, then frees the slot. Every step is idempotent where a retry could hurt.

**AI flow:** parse intent and slots (including Hinglish and typos) → merge into Redis session state → check real availability → show a confirmation summary → create the hold only when the user confirms. Ambiguous names get numbered choices, never a guess.

## Testing and load test

```bash
mvn test                          # all modules, 222 tests
mvn test -pl booking-service -am  # one service
node --check frontend/app.js
node tools/load-test.mjs --users 20 --duration 10          # against the running stack
node tools/load-test.mjs --users 20 --duration 10 --rps 200
```

| Module | Tests |
|---|---|
| booking-service | 66 |
| ai-service | 58 (incl. the 58-flow chat eval set) |
| arena-service | 44 |
| api-gateway | 20 |
| auth-service | 16 |
| notification-service | 4 |

Coverage includes the concurrency proof (8 overlapping creates → 1 success, 7×`409`, 1 row), idempotent replay/`422`, payment verification/webhook/refund paths, seed idempotency, cookie auth + CSRF, and rate limiting. CI runs the full suite, a frontend syntax check, and Docker image builds on every push.

Measured on local Docker (Mac, 15 Dec 2026), quoted from the load script's own summary: arena search **500 ok in 10s at 50 rps, p50 3.5 ms, p95 8.0 ms, 0 errors**; same-slot race ×20 **exactly 1 winner**; idempotent retries ×10 **1 booking id**; AI chat ×20 **p50 52 ms**; rate limiter engaged within a 500–1000 request burst. These are laptop numbers, not production claims.

## API reference

All requests go through the gateway at `:8080`. Auth is an httpOnly cookie set at login (bearer tokens also accepted); cookie-authenticated mutations must send `X-CSRF-Protection: 1`.

| Method & path | Auth | What it does |
|---|---|---|
| `POST /auth/register` · `POST /auth/login` · `POST /auth/logout` | — / — / logged in | Register (`PLAYER`/`ARENA_OWNER`), log in (sets cookie), log out |
| `GET /arenas` · `GET /arenas/nearby` · `GET /arenas/city/{city}` · `GET /arenas/{id}` | — | Search (`?city=&sport=&maxPrice=`), within 15 km, by city, one venue |
| `GET /arenas/mine` · `POST /arenas` · `PUT /arenas/{id}` · `DELETE /arenas/{id}` | Owner | Your venues; create/edit/delete, ownership-checked |
| `GET /bookings/availability?arenaId=&date=` | — | Booked slots for a venue on a date |
| `POST /bookings` | Logged in | Create a 15-minute hold (supports `Idempotency-Key`) |
| `GET /bookings/my` · `PUT /bookings/{id}/cancel` | Logged in | Your bookings; cancel with policy refund |
| `POST /bookings/{id}/payments/order` · `POST /bookings/{id}/payments/verify` | Logged in | Razorpay order; verify signature and confirm |
| `GET /bookings/payments/config` · `POST /bookings/payments/webhook` | — / Razorpay | Publishable key id; HMAC-verified reconciliation |
| `GET /bookings/owner` · `GET /bookings/owner/revenue?from=&to=` | Owner | Bookings and revenue across your venues |
| `POST /ai/chat` | Optional | Chat; books when logged in |

Example — ask the assistant (no login needed to search):

```bash
curl -s http://localhost:8080/ai/chat -H 'Content-Type: application/json' \
  -d '{"message":"kal subah 6 baje Lucknow mein football turf","sessionId":"demo-1"}'
```

`http-tests/` contains REST Client files for the VS Code extension.

## Configuration

`.env.example` is the committed template; never commit `.env` (gitignored).

| Variable | Required | Description |
|---|---|---|
| `RAZORPAY_KEY_ID` / `RAZORPAY_KEY_SECRET` | **Yes** | Razorpay test-mode keys; booking service fails fast without them |
| `RAZORPAY_WEBHOOK_SECRET` | No | Enables webhook reconciliation (needs a public URL; Razorpay cannot reach localhost) |
| `JWT_SECRET` | Yes in production | ≥32 chars, shared by auth-service and gateway |
| `GROQ_API_KEY` / `GROQ_MODEL` | No | Optional Groq phrasing for search answers; default model `openai/gpt-oss-20b` |
| `AUTH_DB_PASSWORD` / `ARENA_DB_PASSWORD` / `BOOKING_DB_PASSWORD` | No | Postgres passwords (dev defaults in Compose) |
| `CORS_ALLOWED_ORIGINS` | No | Exact frontend origins, comma-separated, no wildcard |
| `AUTH_COOKIE_SECURE` | No | `true` behind HTTPS |
| `RATE_LIMIT_CAPACITY` / `RATE_LIMIT_REFILL_PER_SECOND` | No | Gateway bucket (default burst 300, refill 10/s) |
| `AUTH_RATE_LIMIT_CAPACITY` / `AUTH_RATE_LIMIT_REFILL_PER_SECOND` | No | Login/register bucket (default burst 10, refill 10/min) |
| `ARENA_CACHE_TTL` / `SPRING_CACHE_TYPE` | No | Arena cache TTL (default 5 min); `none` disables caching |

## Project structure and development

```
arena-finder/
├── pom.xml                    ← parent POM (Java 21 enforcer)
├── docker-compose.yml         ← full local stack
├── docker-compose.prod.yml    ← production overrides (see HOSTING.md)
├── Caddyfile                  ← HTTPS reverse proxy for deployment
├── HOSTING.md                 ← free-hosting plan, step by step
├── CHANGES.md                 ← build log: what broke, what fixed it, what's open
├── frontend/                  ← index.html, app.js, style.css, images/turfs/
├── tools/load-test.mjs        ← paced load test with hard assertions
├── tools/turf-importer/       ← researched venue data + importer
├── auth-service/  arena-service/  booking-service/
├── notification-service/  ai-service/  api-gateway/
│   └── each has its own README.md and Dockerfile
└── http-tests/                ← API tests for the VS Code REST Client
```

Conventions the codebase follows: no logic in controllers (service layer only); DTOs only, never JPA entities in responses; never query another service's database; every service has tests and its own README. Work happens on `main` with feature-scoped commits; CI must be green. [CHANGES.md](CHANGES.md) is the detailed build log.

## Data — where the venues come from

Researched by hand, not scraped, and labelled by confidence:

- **Football prices** are TapTurf-listed rates from October 2026, **not owner-verified** — confirm with the venue.
- **Badminton courts** (9, from Google Places records) carry a **₹400/hr placeholder price**; no venue price was available. Treat badminton prices as unverified.
- **Ratings** are Google ratings for 20 venues; venues without a trustworthy rating show none.
- **Photos:** 5 venues have real self-hosted photos; the rest use generic illustrated covers, never presented as the actual venue, and nothing is hotlinked.

Seed data is idempotent: a unique index on (name, city) means restarts never duplicate venues. The importer lives in `tools/turf-importer/`.

## Known limitations

- **Test-mode payments only** — going live needs Razorpay KYC and live keys.
- **Notifications are logged, not emailed** — the Kafka consumer works; no SMTP yet.
- **Unverified data** — badminton placeholder prices, listed (not owner-verified) football prices, mostly generic covers.
- **No live demo yet** — [HOSTING.md](HOSTING.md) is the deployment path.
- **Dev secret defaults** in Compose for local use; set real values anywhere else.
- **Spring Boot 3.2.3 is old** — upgrade deferred, not hidden; full dependency scan still pending.
- **Anyone can self-register as `ARENA_OWNER`** — fine for a demo, needs onboarding/approval in production.
- **No licence file yet** — default copyright applies.

## Roadmap

- Deploy the live demo (Oracle Always Free + Caddy)
- Email notifications via the existing Kafka pipeline
- Owner onboarding: claim a venue, verify prices/hours/photos
- Real badminton prices, more real photos
- Spring Boot upgrade + dependency scanning in CI
- Waitlist / slot alerts for fully-booked venues
