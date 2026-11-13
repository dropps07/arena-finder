# Booking Service — `:8083`

Slot bookings. The service with the most correctness fixes in the
hardening pass (see CHANGES.md).

## Endpoints (user id comes from the `X-User-Id` header the gateway sets)

| Method | Path | Notes |
| --- | --- | --- |
| POST | `/bookings` | Body `{arenaId, date, startTime, endTime}`. `date` must be today or later, times `HH:mm`, end after start |
| GET | `/bookings/{id}` | Owner only |
| GET | `/bookings/my` | All bookings for the caller |
| PUT | `/bookings/{id}/cancel` | Owner only; cancelling twice is a 409, not a 200 |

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

Concurrency: the overlap check is a read-then-write, so `createBooking`
runs at `SERIALIZABLE` isolation — PostgreSQL rejects the second
concurrent writer. (That surfaces as a 500 today; a retry policy is a
known follow-up — see CHANGES.md.)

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

Tests: `BookingServiceTest` (8 tests) — overlap, exact duplicate,
end ≤ start, unknown arena, price computation, pro-rata half hour,
double-cancel, cross-user read. All mocks, no database/Kafka.
