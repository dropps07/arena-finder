# API Gateway — `:8080`

The single entry point. Every browser/Postman/frontend request goes
here; the individual services are not meant to be called directly
(they trust the `X-User-Id` / `X-User-Role` headers the gateway sets,
so exposing them publicly would let anyone impersonate any user).

## Routes

| Path | Service |
| --- | --- |
| `/auth/**` | auth-service `:8081` |
| `/arenas/**` | arena-service `:8082` |
| `/bookings/**` | booking-service `:8083` |
| `/ai/**` | ai-service `:8085` |

## Auth filter (`JwtAuthFilter`)

- **Public (no token):** `POST /auth/login`, `POST /auth/register`,
  `GET /actuator/health`, and **read-only arena discovery**
  (`GET /arenas/**`). Browsing arenas before login is the normal
  product flow — and making it public is what lets the frontend show
  real arenas on a fresh load instead of fake data. `POST`/`PUT`/
  `DELETE /arenas` still need a token.
- Public routes are matched **exactly** (the old `startsWith` also
  made `/auth/login-evil` public).
- A valid `Bearer` token is verified (HS256, UTF-8 secret bytes) and
  the gateway sets `X-User-Id` and `X-User-Role` from the token —
  after **removing** any client-supplied values first. The old code
  appended a second header, so a spoofed client header could reach
  downstream services.
- The full token is never logged (the old code logged the whole
  `Authorization` header at DEBUG).
- Invalid/missing token → 401.

## Config

| Variable | Default | Notes |
| --- | --- | --- |
| `JWT_SECRET` | *(none — fails fast)* | **Must match auth-service's value exactly.** ≥ 32 chars; the repo's old placeholder secrets are rejected at startup |
| `AUTH_SERVICE_URL` / `ARENA_SERVICE_URL` / `BOOKING_SERVICE_URL` / `AI_SERVICE_URL` | `http://localhost:8081` etc. | Service-to-service URLs (in Docker: `http://<service-name>:<port>`) |

## CORS

`spring.cloud.gateway.globalcors` allows only the origins in
`CORS_ALLOWED_ORIGINS` (default `http://localhost:3000` and
`http://127.0.0.1:3000`), with credentials for the httpOnly auth
cookie. Set it to the real frontend origin(s) before deployment.
Without any CORS config (the old state), browsers blocked every
frontend `fetch` call outright.

## Run / test

```bash
mvn test -pl api-gateway -am
mvn spring-boot:run -pl api-gateway
```

Tests: `JwtAuthFilterTest` (7 tests) — no token → 401, public login
passes, lookalike route is protected, valid token injects headers
from the token (spoofed client headers are replaced), tampered token
→ 401, `GET /arenas` public, `POST /arenas` protected.

## Rate limiting + correlation ID

Filter order: correlation ID (-2) → JWT auth (-1) → rate limit (0).
Rate limiting is a token bucket per user (from the verified token)
or per IP on public routes: burst 300, refill 10/sec by default
(`RATE_LIMIT_CAPACITY`, `RATE_LIMIT_REFILL_PER_SECOND`). Over limit
→ 429 + `Retry-After`; health probes exempt. Buckets are in-memory
(per gateway instance — Redis-backed buckets are the scale-out
step). Every request gets an `X-Request-Id` (validated, forwarded
downstream, echoed on the response) and a completion log line.
Actuator health probes are public; metrics still need a JWT.
