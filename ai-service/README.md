# AI Service — `:8085`

Natural-language arena search. All logic lives in
`AiRecommendationService`; the controller is thin (the old code had
everything — Groq call, rule engine, hardcoded arenas — in
`AiController`, breaking the project's own "no logic in controllers"
rule).

## Endpoint

`POST /ai/chat` — JWT required (via the gateway). Body `{message}`.
`message` is `@NotBlank` (the old DTO had no validation, so `@Valid`
did nothing). Response `{response, fallback}`: `fallback: true` means
the reply came from the local engine, not the LLM.

## How it answers

1. **Parse intent** — keyword/regex rules: sport (`football`/`soccer`/
   `turf` → `FOOTBALL`, `badminton`/`court`/`shuttle` → `BADMINTON`),
   city (`Varanasi`, `Mumbai`/`Andheri`), max price (`under|below|less
   than|max <number>`).
2. **Ask the Arena Service** (`GET /arenas?city=&sport=`, 3 s timeout)
   for real arenas matching the intent, then apply the price filter.
   If the Arena Service is unreachable, the lookup returns an empty
   list — the reply says so instead of inventing arenas.
3. **Groq** (if `GROQ_API_KEY` is set): chat completion with the real
   arenas as the only context. If Groq fails, the local engine answers.
4. **Local engine** (no key, or Groq failed): a reply built only from
   the real arenas found. With no arenas it says it could not find
   one and suggests another sport/city — it never invents an arena,
   price, or timing. The old fallback returned three hardcoded arenas
   whatever the database contained.

## Config

| Variable | Default | Notes |
| --- | --- | --- |
| `GROQ_API_KEY` | *(empty)* | Optional. Free tier: https://console.groq.com |
| `GROQ_MODEL` | `llama-3.1-8b-instant` | The old hardcoded `llama3-8b-8192` was retired |
| `ARENA_SERVICE_URL` | `http://localhost:8082` | |

No `@CrossOrigin("*")` on the controller anymore — browsers reach
this service only through the gateway, where CORS is configured.

## Run / test

```bash
mvn test -pl ai-service -am
mvn spring-boot:run -pl ai-service
```

Tests: `AiRecommendationServiceTest` (5 tests) — intent parsing and
the local fallback reply. Pure functions, no Groq, no network.
