# Notification Service — `:8084`

Listens for booking events on Kafka and turns them into
notifications.

## What it actually does today

`BookingEventListener` consumes topic `booking-events` (group
`notification-service`) and `NotificationService.handleBookingCreated`
parses the `BOOKING_CREATED` JSON and logs a structured confirmation
(`Booking #42 confirmed — arena 1, user 5, 2026-12-20 10:00–12:00,
1000.00 INR`).

That log line **is** the notification for now. The old service had no
listener, no mail code, and no Kafka/mail config at all, despite the
README claiming "Phase 6 — Kafka + Notifications" was done.

## What it does NOT do (honest scope)

Real email is **not** wired up. `spring-boot-starter-mail` is on the
classpath and a `JavaMailSender` is auto-configured when
`spring.mail.*` properties are set, but there are no SMTP credentials
in this repo and inventing them would be worse than logging. To add
email: set `SMTP_HOST` / `SMTP_USERNAME` / `SMTP_PASSWORD` and inject
`JavaMailSender` in `NotificationService`.

Malformed payloads are logged and skipped — a poison message never
kills the consumer loop.

## Config

| Variable | Default |
| --- | --- |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` |
| `SMTP_HOST` / `SMTP_USERNAME` / `SMTP_PASSWORD` | *(unset — email off)* |

## Run / test

```bash
mvn test -pl notification-service -am
mvn spring-boot:run -pl notification-service
```

Tests: `NotificationServiceTest` (3 tests) — valid event, non-booking
event ignored, malformed JSON returns null instead of throwing.
