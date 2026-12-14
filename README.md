# Arena Finder

Find, compare and book real football turfs in Lucknow, Pune and Bangalore — with an AI assistant that understands plain English and books for you.

> **No live demo.** Arena Finder is 9 services — 6 microservices, 3 Postgres databases, plus Kafka — and keeping all of them always-on isn't free on any host's free tier, so there is no deployed version. It runs locally with Docker (see [Local development](#local-development))

## Screenshots

## Landing Page
<img width="1470" height="797" alt="Screenshot 2026-12-15 at 2 06 32 AM" src="https://github.com/user-attachments/assets/512fdcc0-b2e2-4178-bb5b-4b954816e8ba" />


## Turf Detail Page
<img width="711" height="661" alt="Screenshot 2026-12-15 at 2 07 14 AM" src="https://github.com/user-attachments/assets/8382ec43-51b7-42b0-b086-26b76458fd7b" />

## Bookings 
<img width="1101" height="739" alt="Screenshot 2026-12-15 at 2 08 02 AM" src="https://github.com/user-attachments/assets/e4a5aedc-dec7-4e0b-894e-f58b8e3ea1cb" />

## Ai Chat
<img width="1004" height="670" alt="Screenshot 2026-12-15 at 2 07 40 AM" src="https://github.com/user-attachments/assets/99249966-d32e-489e-b6e6-0f4e4f67e1d7" />


## Features

- **Real turf data** — 23 real football turfs across Lucknow (6), Pune (8) and Bangalore (9), with listed prices, hours, phone numbers, surfaces and facilities. No demo data in the listing — what you see is what was researched (see [Data](#data--where-the-turfs-come-from)).
- **Search that forgives you** — city search is case-insensitive (`lucknow` works), with sport and max-price filters and sorting by price or name.
- **Near me** — one click uses browser geolocation to show turfs within 15 km, nearest first, with the distance on each card. Denied or unavailable location falls back to city search — it never fakes a location.
- **Turf detail pages** — Playo-style: photos where available, timings (including `24 x 7`), location with a Google Maps link, a price chart, amenity chips, and related venues in the same city. No ratings are shown unless real reviews exist.
- **Booking that can't double-book** — an overlap check plus serializable transactions reject conflicting slots; booking a taken slot offers the nearest free one instead.
- **AI that acts, not just answers** — ask in plain English ("book me the cheapest football turf in Lucknow this Saturday 6–8pm") and it checks real availability and books the slot when you're logged in. Logged out, it describes what it *would* book and points you to login — it never fakes a confirmation.
- **AI that remembers** — follow-ups work across a session ("cheaper ones?", "what about Pune?"), group size is understood ("for 10 people" ranks the right format first), and "same as last time" pulls your most recent booking.
- **Photos & ratings, only when real** — 5 turfs have real, self-hosted photos; 2 have real ratings from Google Places (Force 4.7 from 78 reviews, Forza 4.9 from 67). Everything else honestly shows "No photos yet" instead of a stock image.

## Tech stack

| Layer | Tech |
|---|---|
| Language | Java 21 (enforced — the build fails fast on any other JDK) |
| Backend | Spring Boot 3.2 microservices, Spring Cloud Gateway |
| Data | PostgreSQL 16 (one database per service), JPA/Hibernate |
| Messaging | Kafka (booking events → notification service) |
| AI | Groq (`openai/gpt-oss-20b`), with a local templated engine when no API key is set |
| Frontend | Plain HTML/CSS/JavaScript — no build step, no framework |
| Infra | Docker Compose, Maven |

## How it works

### AI booking — from words to a booking

1. **Parse** — a local intent parser (no AI call) pulls sport, city, max price, date, time and group size out of the message. Relative dates ("this Saturday", "tomorrow") resolve against the current date; "turf" on its own means football, and "cricket" maps to football too, since every venue here also hosts box cricket.
2. **Check** — the AI service asks the booking service for real availability (`GET /bookings/availability`) for the chosen arena and date.
3. **Book** — if the slot is free and the user is logged in (the gateway verifies the JWT and passes the user id along), it creates the booking and confirms the arena, date, time, price and booking id. If the slot is taken, it offers the nearest free slot. If the user is logged out, it says so plainly and describes what it would have booked.
4. **Remember** — the parsed intent (city, sport, budget, group size — never dates) is kept in per-user session memory for 30 minutes, so follow-up messages inherit context.

Booking intents never reach Groq — the local engine runs the whole flow deterministically. Groq is only used to phrase ordinary search answers.

### Search & nearby

- `GET /arenas?city=lucknow&sport=FOOTBALL&maxPrice=1000` — city matching is case-insensitive and trims whitespace.
- `GET /arenas/nearby?lat=..&lng=..` — turfs within 15 km, sorted nearest-first, each with a `distanceKm` field.
- Arenas with sport `BOTH` appear under either sport filter.

### Booking & availability

- Booking stores start/end times and checks for overlap against `CONFIRMED` bookings only, under serializable isolation.
- Cancelling is allowed on `CONFIRMED` bookings only; a second cancel returns 409.
- Every confirmed booking publishes a `booking-events` Kafka message, which the notification service currently logs (no email yet — see [Known limitations](#known-limitations)).

## Data — where the turfs come from

The 23 real turfs were researched by hand, not scraped:

- **Prices** are the venues' TapTurf-listed rates from October 2026 (lowest/morning rate where rates vary by time of day). They are **not owner-verified** — TapTurf itself says to confirm with the venue.
- **Coordinates, hours and phones** were checked against Google Places records (name + address match required; area-level guesses were rejected).
- **Photos** are real venue photos, downloaded and self-hosted in `frontend/images/turfs/` — nothing is hotlinked.
- **Ratings** come from Places where a record exists at all (only 2 of 23 have one).

The importer lives in `tools/turf-importer/` (`import_turfs.py` + `turfs-template.csv`): it validates rows against the app's own rules (city must be exactly `Lucknow`/`Pune`/`Bangalore`, sport one of `FOOTBALL`/`BADMINTON`/`BOTH`, close after open) and writes the SQL. Three venues still have no pin (Lucknow Bash Arena, Turf Masters, Legacy Sports Arena Narhe) — they are not in the app yet because a wrong pin is worse than a missing one.

Also in the repo: a researched badminton draft (`tools/turf-importer/badminton-draft.csv`, 8 venues) that is **not merged** — its prices still need confirming, since most rows currently store the football rate while badminton rates are much lower.

## Local development

### Prerequisites

| Tool | Why |
|---|---|
| Java 21 (Temurin) | Spring Boot 3.2 + the build enforcer, which fails fast on any other JDK (Java 25 breaks Mockito's Byte Buddy) |
| Maven 3.9+ | Builds the project |
| Docker + Docker Compose | Runs the databases, Kafka, and the whole stack |
| Node 18+ (optional) | Only for `node --check frontend/app.js` |

```bash
java -version    # openjdk 21
mvn -version     # Apache Maven 3.9.x
docker version   # shows Client and Server
```

### Setup

```bash
git clone https://github.com/dropps07/arena-finder.git
cd arena-finder
cp .env.example .env
```

Fill in `.env` (see [Environment variables](#environment-variables)). Compose ships with dev-only defaults, so the stack starts with no `.env` at all — but set a real `JWT_SECRET` before anything resembling real use.

### Run the whole stack

```bash
docker compose up -d --build
```

- App: http://localhost:3000
- API (via gateway — the only API port you need): http://localhost:8080
- Kafka UI: http://localhost:8090
- Postgres: auth `5433`, arena `5434`, booking `5435`

Seed accounts (from `data.sql`): `player@arena.com` / `password123` and `owner@arena.com` / `password123`.

> First build is slow: each service image downloads its own Maven dependencies (no shared cache). If a build fails mid-download, just re-run it — finished layers are cached.

### Run one service locally

```bash
mvn spring-boot:run -pl auth-service -am   # needs its Postgres running
```

### Run the frontend only

```bash
cd frontend && python3 -m http.server 3000
# open http://localhost:3000 — it talks to the gateway at localhost:8080
```

## Testing

```bash
mvn verify                    # build + all unit tests, every module
mvn test -pl booking-service -am   # one service
node --check frontend/app.js       # frontend syntax check
```

102 unit tests (Mockito, no database or Kafka needed), covering every service class. The frontend is checked with `node --check` plus DOM-stub harnesses for filters and the AI chat flow — there is no browser test suite yet.

## API reference

All requests go through the gateway at `:8080`. `GET /arenas` is public; everything else needs a `Bearer` token from login.

| Method & path | Auth | What it does |
|---|---|---|
| `POST /auth/register` | — | Register as `PLAYER` or `ARENA_OWNER` |
| `POST /auth/login` | — | Returns a JWT |
| `GET /arenas` | — | List arenas; `?city=&sport=&maxPrice=` filters |
| `GET /arenas/nearby?lat=&lng=&sport=` | — | Turfs within 15 km, nearest first |
| `GET /arenas/city/{city}` | — | Arenas in a city (case-insensitive) |
| `GET /arenas/{id}` | — | One arena, with phone / surface / facilities / rating |
| `POST /arenas` | Owner | Create an arena |
| `GET /bookings/availability?arenaId=&date=` | — | Free slots for an arena on a date |
| `POST /bookings` | Logged in | Book a slot |
| `GET /bookings/my` | Logged in | Your bookings, newest first |
| `DELETE /bookings/{id}` | Logged in | Cancel a `CONFIRMED` booking |
| `POST /ai/chat` | Optional | Ask in plain English; books when logged in |

Files in `http-tests/` work with the VS Code REST Client extension. Note: they contain example JWTs — treat them as expired samples, never reuse them.

## Project structure

```
arena-finder/
├── pom.xml                    ← parent POM (Java 21 enforcer lives here)
├── docker-compose.yml
├── .env.example
├── CHANGES.md                 ← full build log: what was broken, fixed, and what's still open
├── http-tests/                ← API tests (no Postman)
├── frontend/                  ← index.html, app.js, style.css, images/turfs/
├── tools/turf-importer/       ← CSV template, importer, researched turf data
├── auth-service/  arena-service/  booking-service/
├── notification-service/  ai-service/  api-gateway/
│   └── each has its own README.md and Dockerfile
└── .mvn/maven.config
```

Rules the codebase follows: no logic in controllers (service layer only); never return JPA entities (DTOs only); never query another service's database (use its REST API); every service class has at least one unit test; every service has its own README.

## Environment variables

| Variable | Required | Default | Description |
|---|---|---|---|
| `JWT_SECRET` | Yes in production | dev-only default in compose | JWT signing secret, ≥ 32 chars, same value for auth-service and the gateway. Generate with `openssl rand -hex 32` |
| `GROQ_API_KEY` | No | — | Groq API key (free tier at console.groq.com). Without it, the AI answers with its local engine |
| `GROQ_MODEL` | No | `openai/gpt-oss-20b` | Groq model for AI answers. `llama-3.1-8b-instant` was retired by Groq in Aug 2026 — do not set it |
| `AUTH_DB_PASSWORD` / `ARENA_DB_PASSWORD` / `BOOKING_DB_PASSWORD` | No | dev-only defaults | Postgres passwords per service |

Never commit `.env` — it is gitignored. `.env.example` is the committed template.

## Known limitations

Honest status — see `CHANGES.md` for the full list:

- **Notifications are logged, not emailed.** The Kafka consumer works; there is no SMTP wired up.
- **No payments.** Booking reserves a slot; nothing charges for it.
- **No cancellation policy.** No per-arena policy, cutoff window or refund rule exists yet.
- **Dev defaults are published.** `docker-compose.yml` contains dev-only secrets as fallbacks, fine locally, 
- **JWT lives in `localStorage`.** A documented trade-off.
- **CORS allows all origins.** Development only.
- **Data gaps:** Some turfs still need hand placed pins, prices are listed rates, not owner-verified.

## Roadmap

- Owner onboarding — let venue owners claim and maintain their own prices, hours, photos and slots (the `ARENA_OWNER` role already exists for this)
- Merge the badminton draft once prices are confirmed; add the 3 missing pins
- Payments and a real cancellation policy
- Email notifications via the existing Kafka pipeline
- Remove the dev-only secret defaults from `docker-compose.yml`
