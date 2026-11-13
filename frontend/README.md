# Frontend — plain HTML / CSS / JS

The user-facing app. **Rewritten from scratch** during the
SWE-intern hardening pass — the old `app.js` (878 lines) is gone.
Why, in full:

## What was wrong with the old frontend

| # | Problem | Evidence |
| --- | --- | --- |
| 1 | List/search called `GET /arenas` with **no token** → gateway 401 → the catch block set `isDemoMode = true` and showed fake arenas. On a fresh load the app always showed fake data, even with the backend running | `checkBackendAvailability()` / `loadArenas()` had no `Authorization` header |
| 2 | Login read `data.user` — the API returns a **flat** response (`{userId, token, email, name, role, expiresIn}`) — so `state.currentUser` became `undefined` and the user looked logged out after a "successful" login | `handleAuthSuccess(data.user, data.token)` |
| 3 | Booking sent `bookingDate`; the API expects `date`. Jackson ignored the unknown field, `date` was null, `@NotNull` failed → **400 on every real booking** | `CreateBookingRequest.date` |
| 4 | Booking history rendered `bk.bookingDate` and `bk.arenaName` — neither exists in `BookingResponse` — so every row showed `undefined` / "Premium Arena" | `BookingResponse` has `date`, no arena name |
| 5 | Search offered BASKETBALL / TENNIS / SWIMMING; the `Sport` enum only has `FOOTBALL`, `BADMINTON`, `BOTH` → 500 from `valueOf` | `Arena.Sport` |
| 6 | The radius slider was collected but never used; `/arenas/nearby` was never called | `search-radius` value read nowhere |
| 7 | AI chat posted without a token → 401 → silent fallback to a hardcoded local reply, so the AI "worked" only as a fake | `sendChatMessage()` had no auth header |
| 8 | Demo mode masked everything: any fetch failure (including 401) meant "backend offline", with a mock login (`mock-jwt-token`, fake user id 99) and fake localStorage bookings | `isDemoMode`, `MOCK_SLOTS`, `MOCK_ARENAS` |
| 9 | No CORS on the gateway, so a browser frontend was blocked outright | gateway had no CORS config |
| 10 | Register sent roles `ROLE_USER` / `ROLE_OWNER`; the backend only recognises `PLAYER` / `ARENA_OWNER` — owners silently became players | `RegisterRequest.role` |
| 11 | Login was prefilled with `user@arenafinder.com`, a user that does not exist in the seed data (seed users are `player@arena.com` and `owner@arena.com`) | `arena-service/.../data.sql` |
| 12 | Arena names were injected via `innerHTML` (XSS surface); slots were hardcoded 07:00–22:00 regardless of an arena's hours; `calculateEndTime` wrapped past midnight, producing end < start | `renderArenas`, `MOCK_SLOTS`, `calculateEndTime` |

## What the rewrite does

- **Gateway only.** Every call goes to `http://localhost:8080`
  (override: set `window.ARENA_FINDER_API` before `app.js` loads).
  The JWT is sent on every protected call; a 401 clears the session
  and asks the user to log in again.
- **Real field names everywhere:** `date` (not `bookingDate`), flat
  login response, `PLAYER` / `ARENA_OWNER` roles, only `FOOTBALL` /
  `BADMINTON` in the sport filter.
- **No demo mode, no mock data.** If the backend is down, a red
  banner says so (checked against `/actuator/health` on load) and
  the arenas area shows the actual error. `GET /arenas` is public at
  the gateway, so browsing works logged out.
- **Slots come from the arena's real open/close times**, 1-hour
  steps, and a slot is only offered when the whole chosen duration
  fits before closing. No midnight wrap.
- **Booking history** looks the arena name up by id from the arenas
  already loaded, and shows a Cancel button for `CONFIRMED`
  bookings.
- **AI chat** sends the token, and shows a "local engine" note when
  the response has `fallback: true`.
- **No `innerHTML` anywhere** — user-controlled strings are rendered
  with `textContent` / `createElement` only.

## Token storage — localStorage vs httpOnly cookies

The JWT is stored in `localStorage` (`af_token`). This is a
deliberate trade-off, not an oversight: an httpOnly cookie would be
safer (JavaScript, including any XSS payload, cannot read it), but
this API is stateless JWT auth with no cookie/session endpoints, so
the backend would have to change to support cookies. The mitigation
is the no-`innerHTML` rule above. If cookie auth is added later, only
`saveSession` / `clearSession` need to change.

## Run it

```bash
# from the frontend/ directory (no build step, no npm)
python3 -m http.server 3000
# then open http://localhost:3000
```

Or with Docker Compose from the repo root: the `frontend` service
serves this directory with nginx on `http://localhost:3000`.

Demo account (seed data): `player@arena.com` / `password123`.

## Smoke check

```bash
node --check app.js          # syntax — must pass
# then, with the backend running, open the page and confirm:
#  arenas list, search by city/sport, login, book a slot,
#  "My Bookings" shows it, cancel works, AI chat answers.
```

## Arena detail page (Playo-style)

Clicking an arena card's title or image opens a dedicated detail view
(`#arena-detail-section`, rendered by `renderArenaDetail()` in
`app.js`): hero banner, name + area + price, Timing ("24 x 7" for
00:00–23:59 venues), Location with an "Open in Google Maps" link
built from the arena's lat/lng, Sports Available (click the sport
chip to toggle its price chart — the arena's single hourly rate),
Amenities chips (only when the arena has `facilities`; the section is
omitted otherwise), a factual About summary built only from real
fields, a Book a slot button (reuses the booking modal), and Related
venues from the same city. A rating line ("★ 4.7 (78 reviews)") is
shown only for the 2 turfs with a real Google Places rating (Force
Playing Fields, Forza Football — §13 D); everywhere else there is
deliberately no rating, because showing one would be invented. The
hero shows the venue's real self-hosted photo where one exists
(5 turfs); otherwise it is the gradient placeholder, labelled
"No photos yet". The "Book a slot" button on a card still opens the
booking modal directly.

## District-style landing page (2026-11-12)

The Discover page now follows District's venue listing layout: white
page, sticky white header with a location pill and mint-green active
nav, a dynamic H1 ("Football Turf Grounds in Lucknow"), a "Filters"
pill opening a "Filter by" modal (real sorts: price low→high,
high→low, name A–Z; Court Type and Dimension checkboxes built from
the surfaces and format tags actually present in the loaded arenas),
and a 4-column grid of cards that are each one link to the detail
view — photo area (real photo where one exists, labelled placeholder
otherwise), bold name, "City • area" grey line, rating line only
where a real rating exists, pale-grey sport-tag pills. No price,
hours or Book button on the card; no distance. No Distance sort
(no user location) and no Rating sort (only 2 of 26 venues have a
rating, so sorting by it would be meaningless).
