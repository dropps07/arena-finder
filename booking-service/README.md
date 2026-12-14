# Booking Service — `:8083`

Slot bookings. The service with the most correctness fixes in the
hardening pass (see CHANGES.md).

## Endpoints (user id comes from the `X-User-Id` header the gateway sets)

| Method | Path | Notes |
| --- | --- | --- |
| POST | `/bookings` | Body `{arenaId, date, startTime, endTime}`. `date` must be today or later, times `HH:mm`, end after start. Optional `Idempotency-Key` header (see below) |
| GET | `/bookings/{id}` | Owner only |
| GET | `/bookings/my` | All bookings for the caller |
| PUT | `/bookings/{id}/cancel` | Owner only; idempotent. Paid: refund per 12h policy (see CHANGES.md) |
| POST | `/bookings/{id}/payments/order` | Razorpay order for a PENDING hold (idempotent) |
| POST | `/bookings/{id}/payments/verify` | HMAC-verified confirm; idempotent replay |
| POST | `/bookings/payments/webhook` | Public at gateway; webhook-signature verified |
| GET | `/bookings/owner?from=&to=` | Bookings on caller's own arenas (ARENA_OWNER) |
| GET | `/bookings/owner/revenue?from=&to=` | Revenue, CONFIRMED+PAID only, per arena |
| GET | `/bookings/arena/{arenaId}` | Internal counts for arena delete guard |

## Booking rules, in order

1. Times must be valid, end after start.
2. The arena must exist — verified through the **Arena Service REST
   API** (`ArenaClient`, `GET /arenas/{id}`), never its database.
   If the Arena Service is down, booking fails closed with 503
   instead of booking blind. The old code never checked the arena.
3. **No overlapping `CONFIRMED` booking** for the same arena and day
   (`existing.startTime < new.endTime AND existing.endTime >
   new.startTime`). The old code only rejected an exact start-time
   match, so 10:00–12:00 and 11:00–13:00 both succeeded.
4. Price = arena `pricePerHour` × hours, rounded to 2 decimals. The
   old code hardcoded `totalPrice` to `0.0`.
5. A `BOOKING_CREATED` event is published to Kafka topic
   `booking-events` after the save. The old code published nothing.

Concurrency + idempotency: the overlap check is a read-then-write, so
two concurrent requests could both pass it. `createBooking` now takes
a **database row lock** (`booking_locks`, `SELECT ... FOR UPDATE`)
keyed by arena+day before re-checking overlap inside the transaction:
exactly one concurrent overlapping create wins, the rest wait briefly
and get a clean **409** (the old `SERIALIZABLE` approach aborted the
second writer as a 500). The lock is in the database, so it works
across service instances; different arenas/days never block each
other. Clients may send an **`Idempotency-Key`** header (fresh UUID
per attempt, reused only to retry that attempt): same key + same
payload returns the original booking, same key + different payload is
**422**, keys are scoped per user, and a unique
`(userId, idempotencyKey)` constraint is the backstop. The header is
optional — omitting it keeps the old behaviour. Frontend and the AI
service both send keys. Proven by
`BookingConcurrencyIdempotencyTest` (real DB, real threads: 8-way
overlap race → 1 win / 7×409; 4 concurrent same-key retries → 1
booking).

## Config

| Variable | Default |
| --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5435/booking_db` |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | `booking_user` / `booking_pass` |
| `ARENA_SERVICE_URL` | `http://localhost:8082` |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` |

## Run / test

```bash
mvn test -pl booking-service -am
mvn spring-boot:run -pl booking-service
```

Payments: holds confirm only on verified Razorpay signature
(synchronous verify + webhook reconciliation, both idempotent);
refunds follow the 12h policy (full ≥12h, 50% <12h, none after
start) and run before any state change. Needs `RAZORPAY_KEY_ID` /
`RAZORPAY_KEY_SECRET` (test mode) or the service refuses to start;
`RAZORPAY_WEBHOOK_SECRET` optional (webhooks need a public URL).
See CHANGES.md slices 2–5.

Tests: `BookingServiceTest` — overlap, exact duplicate,
end ≤ start, unknown arena, price computation, pro-rata half hour,
double-cancel, cross-user read. All mocks, no database/Kafka.
