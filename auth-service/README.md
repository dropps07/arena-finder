# Auth Service — `:8081`

Users, passwords, and JWTs. The strongest service in the repo; the
hardening pass mostly removed debug logging and made its failure
modes return 401 instead of 500.

## What it does

- `POST /auth/register` — create a user (BCrypt-hashed password),
  returns a JWT (auto-login). Body: `{name, email, password, role?}`.
  `role` is `PLAYER` or `ARENA_OWNER`; missing, null, or unrecognised
  values default to `PLAYER` (an explicit JSON null used to throw a
  `NullPointerException` → 500). Emails are normalised to lowercase.
- `POST /auth/login` — body `{email, password}`. Returns a flat
  `LoginResponse`: `{userId, token, email, name, role, expiresIn}`.
  Wrong email and wrong password return the **same** error on purpose
  (no user enumeration).
- `GET /auth/validate` — `Authorization: Bearer <token>` header,
  returns `{valid, userId, email, role}`. Used by the gateway.

## Config

| Variable | Default | Notes |
| --- | --- | --- |
| `JWT_SECRET` | *(none — fails fast)* | ≥ 32 chars. Placeholder values from the old repo are rejected. `openssl rand -hex 32` |
| `JWT_EXPIRATION_MS` | `86400000` (24 h) | Must be > 0 |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5433/auth_db` | |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | `auth_user` / `auth_pass` | |

## Rules this service follows

- Never store a raw password; never log one (the old `login` logged
  the password-match boolean and the email at INFO level).
- Never return the `User` entity — DTOs only.
- `JwtUtil` validates the secret at startup (length + known
  placeholders) and signs with UTF-8 bytes, so a token signed on one
  machine verifies on another.

## Run / test

```bash
# from the repo root
mvn test -pl auth-service -am
mvn spring-boot:run -pl auth-service
```

Tests: `AuthServiceTest` (9 tests), `JwtUtilTest` (6 tests) — Mockito,
no database. Seed users live in `arena-service/.../data.sql`, not
here: `player@arena.com` / `password123` and
`owner@arena.com` / `password123`.
