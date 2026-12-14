# Arena Service — `:8082`

Arenas (sports turfs): create, list, search, update, delete.

## Endpoints

| Method | Path | Auth | Notes |
| --- | --- | --- | --- |
| GET | `/arenas` | public | Optional `?sport=` and `?city=` filters. Sport is case-insensitive; an invalid value is a 400, not a 500 |
| GET | `/arenas/nearby?lat=&lng=&radiusKm=&sport=` | public | Haversine filter over all arenas (fine at seed-data scale). Radius 0–500 km; lat −90..90, lng −180..180 |
| GET | `/arenas/{id}` | public | 404 when missing |
| GET | `/arenas/city/{city}` | public | |
| POST | `/arenas` | JWT + `ARENA_OWNER` | Body: `CreateArenaRequest` (validated — see below) |
| PUT | `/arenas/{id}` | JWT, owner only | Partial update; same validation as create |
| GET | `/arenas/mine` | JWT + `ARENA_OWNER` | Caller's own arenas (not public, unlike other GETs) |
| DELETE | `/arenas/{id}` | JWT, owner only | 409 if future bookings exist; fails closed (503) if booking-service is down |

`Sport` is `FOOTBALL | BADMINTON | BOTH`. A `BOTH` arena matches any
sport filter. The old nearby filter compared the sport name exactly,
so `BOTH` arenas never appeared in a `FOOTBALL` or `BADMINTON` search.

## Validation (create + update)

- `name` ≤ 100 chars, `address`/`city` required
- `openTime`/`closeTime` must be `HH:mm` and close must be after open
- `latitude` −90..90, `longitude` −180..180
- `pricePerHour` ≥ 1

Invalid input returns 400 with a field-level message. The old DTO
messages were wrong (`"user must be over 100 words"` on a name field)
and `UpdateArenaRequest` had no validation at all.

## Config

| Variable | Default |
| --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5434/arena_db` |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | `arena_user` / `arena_pass` |

Seed data: `src/main/resources/data.sql` — 26 arenas, ALL owned by
the owner account (id 2, `owner@arena.com` / `password123`; player
is `player@arena.com`). Existing local DBs need
`docker compose down -v` once to pick up the seed-ownership fix.
Config: `BOOKING_SERVICE_URL` (default `http://localhost:8083`) for
the delete guard.

## Run / test

```bash
mvn test -pl arena-service -am
mvn spring-boot:run -pl arena-service
```

Tests: `ArenaServiceTest` (10 tests) — role enforcement, coordinate/
time validation, nearby `BOTH` inclusion, owner-only update/delete.

## Cache + observability

List/search reads are cached in Redis (Spring Cache, 5-min TTL,
`ARENA_CACHE_TTL`); create/update/delete evict. Nearby is not cached.
Redis is optional: if it is down, requests fall through to Postgres
and health stays UP (`SPRING_CACHE_TYPE=none` disables caching;
`REDIS_HOST`/`REDIS_PORT` default `localhost:6379`). Actuator:
health (liveness/readiness) + info + metrics only. `X-Request-Id`
from the gateway is echoed and put in the log MDC.
