# AI Service

Deterministic chat assistant for Arena Finder (Groq is no longer in
the chat path — one local engine owns state, booking and policy
answers, so replies are plain text, never markdown). It parses
sport/city/budget/group/date/time slots across turns, checks real
availability, shows a confirmation summary, and creates the same
15-minute payment hold as the booking button.

## Understanding

- English + Hinglish: `kal` (tomorrow), `parso` (day after),
  `aaj` (today), `subah`/`dopahar`/`shaam`/`raat`, `6 baje`,
  `kal subah 6 baje`, Hindi weekdays (`shanivar` = Saturday),
  `chahiye`, `haan`/`pakka`/`book kar do` to confirm,
  `refund milega`, `sabse sasta`, `hum 10 log`.
  Note: `kal` can mean yesterday or tomorrow in Hindi; in a booking
  chat it means tomorrow, and the summary always prints the
  resolved date before any hold is created.
- Budgets: `under 800`, `800 tak`, `800 ke andar`, `max 1k`,
  `1.5k se kam`, `Rs 800`.
- Typos/fuzzy arena names: edit-distance + token-overlap scoring
  (`nxtgen` -> NXT Gen Arena, `primeply` -> PrimePlay). Close or
  equal matches are never guessed — the reply lists numbered
  choices. City/sport synonyms: `lko`, `blr`, `bombay`, `banaras`,
  `footbal`, `badmintan`.

## Caching + session memory

- Arena list cached per city+sport for 60s (`AI_ARENA_CACHE_TTL`),
  in-flight requests coalesced; budget filtering happens on the
  cached list. Failures are not cached.
- Booked-slot checks cached per arena+day for 10s
  (`AI_AVAILABILITY_CACHE_TTL`), evicted on hold creation and on
  slot-taken. Booking-service locking stays authoritative, so a
  stale "free" can only produce the handled slot-taken reply.
- Chat sessions (slots, choices, awaiting-confirmation) live in
  memory and, when Redis is reachable, in Redis
  (`arena:ai:session:<key>`, 30 min TTL, `AI_SESSION_TTL`) so they
  survive restarts and work across instances. Redis is optional:
  any Redis failure logs a warning and the chat continues from
  memory. The Redis health indicator is disabled so a dead Redis
  cannot mark this service DOWN.

## Metrics (Actuator / Micrometer)

Exposed: `/actuator/health`, `/actuator/info`, `/actuator/metrics`.
Read one meter at `/actuator/metrics/<name>`:

| Meter | Meaning |
|---|---|
| `arena.ai.chat.requests` (tag `intent`: policy/confirm/choice/same_as_last/booking/search/unknown) | chat turns by intent |
| `arena.ai.chat.latency` (timer, tag `intent`) | reply latency; `COUNT`, `TOTAL_TIME`, `MAX` in the JSON |
| `arena.ai.chat.fallbacks` (tag `reason`: no_context/empty_search/arena_lookup_error/slot_taken) | turns that could not complete as asked |
| `arena.ai.booking.intents` | booking intents (incl. confirmations) |
| `arena.ai.booking.holds_created` | holds actually created via chat |
| `arena.ai.arena_cache.hits` / `.misses` | arena-list cache |
| `arena.ai.availability_cache.hits` / `.misses` | booked-slot cache |
| `arena.ai.session.redis_hits` / `.redis_errors` | session store health |

Derived: fallback rate = `arena.ai.chat.fallbacks` COUNT /
`arena.ai.chat.requests` COUNT. Booking conversion =
`arena.ai.booking.holds_created` / `arena.ai.booking.intents`.
Example: `curl localhost:8085/actuator/metrics/arena.ai.chat.latency`
(through the gateway the service port differs; metrics are for
operators, not end users).

## Evals

`src/test/resources/ai-evals.jsonl` — 50 domain chat flows
(search, one-shot + multi-turn booking, policy, Hinglish, typos,
ambiguous picks, past dates, logged-out, empty results), run by
`AiEvalTest` in `mvn test` / CI with mocked arena/booking
services. Each flow asserts reply content, booking calls
(arena/date/time) and plain-text replies (no markdown/emoji).
The test prints `AI_EVAL flows=50 turns=70 pass=50 avgReplyMs=...`
(mocked-downstream local latency, not production).

## Kaggle datasets — evaluated, not used (2026-12-15)

Searched for intent-classification, Hinglish/code-mixed and
task-oriented booking datasets. None matched Hinglish sports-turf
booking closely enough to augment the eval set responsibly, and
nothing was downloaded (Kaggle downloads need auth) or copied in:

- MultiWOZ 2.2 (Kaggle mirror: kaggle.com/datasets/taejinwoo/multiwoz-22)
  ~10k task-oriented dialogues with booking subdomains
  (hotel/restaurant/train), dialogue state + slots. Licence
  reporting is inconsistent across mirrors (Apache 2.0 / MIT /
  CC BY 4.0) — verify before any reuse. Future use: dialogue-state
  design reference, not eval data.
- BANKING77 (kaggle.com/datasets/ahtashamulhaque/banking77-reproducibility-snapshot)
  10,003 train / 3,080 test, 77 banking intents, CC BY 4.0.
  English banking — domain-mismatched; only useful to benchmark a
  generic intent classifier.
- CLINC150 — 150 intents, 10 domains, out-of-scope examples,
  licence reported CC BY 3.0/4.0 depending on source. Generic
  English assistant queries; possible future out-of-scope
  benchmark after licence verification.
- Code-Mixed Hinglish Hate Speech (kaggle.com/datasets/sharduldhekane/code-mixed-hinglish-hate-speech-detection-dataset,
  MIT, synthetic) and stop_hinglish (MIT, 5.96 kB stopwords) —
  Hinglish text but wrong task; stopword removal would delete
  booking words (`kal`, `tak`, `chahiye`).
- ATIS (GPL 2, flights), CoSQL (Apache 2.0, SQL dialogue),
  ScamShield Hinglish smishing (CC BY-NC 4.0) — domain and/or
  licence mismatched.

Best future data: anonymised real Arena Finder chat logs (with
consent) labelled for intent/slots, plus reviewed synthetic
Hinglish variants. Until then the 50-flow domain eval set above
is the measure.
