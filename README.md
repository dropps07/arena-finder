# Arena Finder

A microservices platform to discover, search, and book nearby sports turfs — with an AI-powered natural language search.

Built with: Java 21 · Spring Boot 3.2 · PostgreSQL · Kafka · Docker · Spring Cloud Gateway

> **Hardening pass (2026-11-11):** this repo was audited and fixed so it is
> SWE-intern worthy. See [CHANGES.md](CHANGES.md) for everything that was
> broken, what was fixed, and what is still known-broken. The short version:
> the app did not work end-to-end (the frontend showed fake data, login and
> booking failed against the real API), double-bookings were possible, the
> notification service did nothing, and there was one test in the whole repo.
> All of that is fixed or honestly documented now.

---

## Architecture

```
Browser (frontend, :3000) / Postman
        │
        ▼
 [ API Gateway :8080 ]  ← single entry point, JWT validation + CORS here
        │
   ┌────┼───────┬──────────────┐
   ▼    ▼       ▼              ▼
 Auth  Arena  Booking          AI
 8081  8082   8083           8085
              │  │
              │  └─── Kafka topic "booking-events" ──► Notification :8084
              │
         (REST call: Booking verifies the arena + price with Arena)
```

## Services

| Service | Port | Responsibility | README |
|---|---|---|---|
| api-gateway | 8080 | Routes all requests, validates JWTs, CORS | [api-gateway/README.md](api-gateway/README.md) |
| auth-service | 8081 | Login, register, JWT generation | [auth-service/README.md](auth-service/README.md) |
| arena-service | 8082 | Arena CRUD, geo search | [arena-service/README.md](arena-service/README.md) |
| booking-service | 8083 | Slot booking, overlap checks, pricing | [booking-service/README.md](booking-service/README.md) |
| notification-service | 8084 | Kafka consumer for booking events | [notification-service/README.md](notification-service/README.md) |
| ai-service | 8085 | Natural language → structured arena search | [ai-service/README.md](ai-service/README.md) |
| frontend | 3000 | Plain HTML/CSS/JS app (no build step) | [frontend/README.md](frontend/README.md) |

---

## Setup

### Prerequisites

| Tool | Why | Install |
|---|---|---|
| Java 21 (Temurin) | Runs Spring Boot | [adoptium.net](https://adoptium.net) |
| Maven 3.9+ | Builds the project | [maven.apache.org](https://maven.apache.org/install.html) |
| Docker + Docker Compose | Runs DBs, Kafka, and the whole stack | [docker.com](https://www.docker.com/products/docker-desktop) |
| Node 18+ | Only for `node --check frontend/app.js` | [nodejs.org](https://nodejs.org) |

Verify installs:

```bash
java -version    # openjdk 21
mvn -version     # Apache Maven 3.9.x
docker version   # shows Client and Server
```

> **This VM's toolchain (for reference):** Java 21.0.13 and Maven 3.8.7 were
> installed with `apt-get install -y openjdk-21-jdk maven`, and Maven 3.9.9
> was installed from the Apache archive to `/opt/apache-maven-3.9.9`
> (symlinked as `mvn399`). Maven 3.8.7 cannot download through this VM's
> egress proxy (persistent `407 Proxy Authentication Required`); Maven
> 3.9.9 works. The proxy settings live in `/root/.m2/settings.xml`
> (generated from the VM's own `HTTPS_PROXY` env var — note the proxy
> password rotates, so regenerate that file if downloads start failing
> with 407 again). The project also ships `.mvn/maven.config` with
> `-Djava.net.preferIPv6Addresses=true`, which the proxy requires.
> Docker **cannot run** in this VM: `dockerd` fails with
> `Failed to create bridge docker0 via netlink: operation not permitted`
> (no NET_ADMIN capability), so `docker compose up` was never verified
> here — run it on your own machine.

### Environment variables

```bash
cp .env.example .env
# then edit .env with your values (optional — compose has dev defaults)
```

The only secret that matters is `JWT_SECRET` (≥ 32 chars, same value for
auth-service and the gateway). Generate one with `openssl rand -hex 32`.
`GROQ_API_KEY` is optional — without it the AI answers with its local
engine.

### Run the whole stack (Docker)

```bash
docker compose up --build
```

- Frontend: http://localhost:3000
- Gateway (the only API port you need): http://localhost:8080
- Kafka UI: http://localhost:8090
- Postgres: auth 5433, arena 5434, booking 5435

Demo account (seed data): `player@arena.com` / `password123`
(owner: `owner@arena.com` / `password123`).

### Run the frontend only (no Docker)

```bash
cd frontend && python3 -m http.server 3000
# open http://localhost:3000 — it talks to the gateway at localhost:8080
```

### Run one service locally (needs its Postgres running)

```bash
mvn spring-boot:run -pl auth-service
```

---

## Testing

```bash
mvn clean verify            # build + all unit tests, every module
mvn test -pl booking-service -am   # one service
node --check frontend/app.js       # frontend syntax check
```

All tests are unit tests (Mockito, no database/Kafka), so they run
anywhere Maven works. Current coverage: 48 tests across 7 test classes
— every Service class has at least one test (the repo's own rule 4).

## Testing APIs

Files in `http-tests/` work with the VS Code REST Client extension or
any HTTP client. Two caveats, fixed in the hardening pass notes in
CHANGES.md: `auth.http` and `gateway.http` contain real-looking JWTs
committed to the repo (treat them as expired examples, never reuse),
and `arena.http` test 6 expects a 401 for unauthenticated arena
creation via the service port — that only holds through the gateway.

Swagger UI (once a service is running):

- http://localhost:8081/swagger-ui.html — Auth
- http://localhost:8082/swagger-ui.html — Arena
- http://localhost:8083/swagger-ui.html — Booking

---

## Project structure

```
arena-finder/
├── pom.xml                       ← parent POM
├── docker-compose.yml
├── .env.example
├── CHANGES.md                    ← hardening pass: audit, fixes, tests, known issues
├── http-tests/                   ← API tests (no Postman)
├── frontend/                     ← index.html, app.js, style.css (+ README.md)
├── auth-service/  arena-service/  booking-service/
├── notification-service/  ai-service/  api-gateway/
│   └── each has its own README.md and Dockerfile
└── .mvn/maven.config             ← JVM flag the VM's egress proxy needs
```

No `.code-workspace` or `.vscode/` files ship with this repo (the old
README told you to open them — they did not exist, and `.gitignore`
ignored them). Open the folder itself in your editor; run things from
the command line as above.

## Rules (apply to every phase)

1. No logic in controllers — only in the Service layer
2. Never return JPA entities from endpoints — always use DTOs
3. Never query another service's database directly — use its REST API
4. Every Service class method needs at least one unit test
5. Every service has its own `README.md`

## What works / what is stubbed

Honest status after the hardening pass (details in CHANGES.md):

- **Works:** register/login/JWT, arena CRUD + search + nearby, booking
  with overlap check + real pricing, gateway auth + CORS, AI chat with
  Groq or the local engine, Kafka booking events → notification log,
  frontend end-to-end flows (list/search/book/my bookings/AI).
- **Stubbed / limited:** notifications are logged, not emailed (no SMTP
  credentials exist); deleting an arena does not check for bookings;
  `SERIALIZABLE` booking conflicts surface as a 500 instead of a
  retried 409; the frontend stores the JWT in localStorage (documented
  trade-off in `frontend/README.md`); CORS allows all origins (dev
  only — restrict before deployment).
- **Not verified in this VM:** `docker compose up` end-to-end (Docker
  cannot start here — see Setup note above). Unit tests + frontend
  syntax/serving were verified; the full stack run needs your machine.
