# Badminton draft — 8 venues (DRAFT, do NOT import as-is)

Researched 2026-11-12. File: `badminton-draft.csv` — same columns as
`turfs-template.csv`. 2 Lucknow, 3 Pune, 3 Bangalore. This is the app's
first badminton coverage: the 27 football rows in `turfs-draft.csv`
contain no badminton-only venue.

## What is verified, and what is not

- **Names, areas and that these are real venues with bookable
  badminton:** yes — each row is backed by a TapTurf listing page
  and/or a Places place record (name + address matched, coords from
  that record). 7 of 8 rows have Places-verified lat/lng.
- **Prices:** TapTurf-listed only (Oct 2026 rates), NOT
  owner-verified. TapTurf itself says "confirm the rate with the
  turf". One row (Oxygen Sports Arena) is an LDA fee, not a TapTurf
  rate — see its note.
- **The single-price problem (read before importing):** the app
  stores ONE `price_per_hour` per arena, but every `BOTH` venue
  below is a multi-sport complex whose badminton court rate and
  turf rate differ. TapTurf publishes ONE rate table per venue
  (the turf rate); JustDial separately lists badminton-court rates
  that are much lower (Players ₹250–350/hr vs TapTurf ₹650;
  Full On Sportz ₹300/hr vs TapTurf ₹800; Smash & Sprint
  ₹170–900/session vs TapTurf ₹1,100). The draft stores the TapTurf
  venue rate, following the football draft's rule, and flags the
  conflict per venue. Before importing, Ajey / the coordinator must
  decide whether the stored price should be the turf rate or the
  badminton rate — or the app needs per-sport pricing first (see
  "Box cricket decision" below, same structural issue).
- **Hours:** filled from TapTurf, corroborated by Places where
  available. Conflicts are flagged per venue, not silently resolved.
- **Coordinates:** only from Places place records (name + address
  matched). One row (Oxygen Sports Arena) is blank — no place
  record exists for the arena itself. Get its pin from Google Maps
  by hand.
- **Sport:** 2 × `BADMINTON` (badminton-only venues), 6 × `BOTH`
  (verifiable bookable football turf AND badminton courts at the
  same venue — evidence per venue below). No row is `FOOTBALL`.
- **Google Maps links:** blank on all rows — no verified Maps URL
  was captured for any venue. Do not invent one; add from Maps
  when the pin is confirmed.

## Per-venue notes

### Lucknow
1. **C. L Verma Badminton Court (Srivastava Sports Club), Ashiyana — ₹700/hr, 05:00–22:00.**
   `BADMINTON`. Daily walk-in ₹700 for 1 hour, from the club's own
   site (srivastavasportsclub.in); monthly memberships also listed
   (₹3,000 solo / ₹3,500 monthly) — the draft uses the walk-in
   hourly rate because the app stores a per-hour price. Coords
   26.7955532, 80.90485882 (place_id 1236376390811496, category
   Badminton Court, address "SSC Badminton Court 16", Lucknow
   226012; hours 05:00–22:00 and phone +918172911113 confirmed by
   the same record). Address in the CSV adds the area from the
   club's own materials / local coverage: Gautam Buddh Shanti
   Upwan Park-2, Ashiyana. Surface: wooden flooring. Flag: the
   club's site lists membership slots as morning 6–9 AM and evening
   5–10 PM, while Places hours are 5 AM–10 PM — the draft uses
   Places hours; confirm walk-in availability outside the slot
   windows with the club. The club's swimming pool is at a
   different site (Dr. RML NLU), so it is NOT listed in facilities.
   Sources: https://srivastavasportsclub.in/ and
   https://www.lucknowwants.com/new-in-town/srivastava-sports-club-new-destination-for-badminton-lovers
2. **Oxygen Sports Arena (branded "O2 Sports"), Lohia Park, Gomti Nagar — ₹200/hr, 06:00–20:00.**
   `BADMINTON`. Public LDA facility at Gate No. 3, Dr. Ram Manohar
   Lohia Park. Badminton ₹200/hr is the LDA user fee announced by
   LDA horticulture officer S K Bharti — charged "per team", not
   per court, so the stored ₹200 is a per-team hourly fee; flag
   this before importing. Hours 06:00–20:00 ("most facilities will
   operate from 6 am to 8 pm"). Lat/lng BLANK — no place record
   for the arena itself turned up in two search rounds (only Lohia
   Park itself). No phone found. Also offers box cricket (₹600/hr),
   pickleball, lawn tennis and a skate park; filed as `BADMINTON`
   because badminton is the priced, bookable activity evidenced
   here — if the coordinator wants the box-cricket side
   represented, see "Box cricket decision" below (answer: keep it
   a facilities tag). Flag: public facility, may not fit the
   commercial-turf booking flow; confirm with LDA whether slots
   are bookable in advance.
   Source: https://bharathorizon.com/technology/gadgets/lda-sets-user-fees-for-oxygen-sports-arena-in-lucknow.html
   (LDA fees, May 2026; corroborated by Times of India, "Lohia
   Park to get city's 1st open-air skating zone").

### Pune
3. **Full On Sportz, Undri — ₹800/hr (range ₹800–1,000), 05:00–23:00.**
   `BOTH`. "Mainly a badminton venue with synthetic-mat courts and
   a coaching academy", and it also lists a football and box
   cricket turf (TapTurf); 3 badminton courts, 6-a-side football
   (reviews). Coords 18.46455258, 73.9232807 (place_id
   735489467520863, address "Ababil Sports Plaza, Nyati Estate Rd,
   Behind Corinthian Club", Pune 411060; hours 05:00–23:00 and
   phone +917498551233 confirmed by the same record). Price is the
   TapTurf morning rate (₹800; evening/night ₹1,000). Flag:
   JustDial lists a badminton court at ₹300/hr for the same venue
   — unreconciled with TapTurf's ₹800; confirm with the venue
   which rate a badminton booking pays.
   Source: https://www.tapturf.in/turf/full-on-sportz-undri
4. **Downtown Sports Arena, Bibwewadi — ₹800/hr flat, 06:00–23:59.**
   `BOTH`. Football + box cricket turf "big enough for 9-a-side"
   plus indoor badminton courts (TapTurf; venue's own site lists
   Badminton Courts and Box Cricket + Football Grounds). Coords
   18.4675009, 73.87483481 (place_id 584250274081720, address
   "behind Vardhman lawns, near gangadham", Pune 411037; hours
   06:00–00:00 and phone +919067240007 confirmed by the same
   record; a second source gives 18.4672745, 73.8745718, ~30 m
   away — same pin either way). Price ₹800 flat (TapTurf weekday;
   weekend column blank). Flag: hours conflict — TapTurf and
   Places say 6 AM–12 AM, but the venue's own site
   (downtownsportsarena.in) says Mon–Fri 6 AM–11 PM, Sat 7 AM–
   10 PM, Sun 7 AM–9 PM, and elsewhere on the same site "Everyday
   6 AM–10 PM". Draft uses TapTurf 06:00–23:59 (12 AM rendered as
   23:59 per the importer's same-day close rule); confirm with
   the venue.
   Sources: https://www.tapturf.in/turf/downtown-sports-arena-bibwewadi
   and https://www.downtownsportsarena.in/
5. **Players Sports Turf (listed on Google Maps as Players Sports Academy), Vadgaon Sheri — ₹650/hr (range ₹650–2,300), 00:00–23:59.**
   `BOTH`. Indoor badminton courts with a coaching academy plus a
   box cricket / football turf (TapTurf); Playo lists it as
   bookable. Coords 18.54497084, 73.91515956 (place_id
   1761443527959691, address "Behind Bramha Suncity, Behind Nyati
   Meadows Soc Galande Patil Estate, Vadgaonsheri, Pune 14", Pune
   411014; phone +917373919393 confirmed by the same record).
   Hours 24h (TapTurf "Open 24 hours"; Places hours 00:00–None).
   Price: TapTurf weekday table has NO morning rate ("–"),
   afternoon ₹650, evening/night ₹1,000, weekend ₹1,100; header
   range ₹650–₹2,300. Draft uses ₹650 (afternoon lowest, same
   precedent as NXT Gen Arena in the football draft). Flag:
   JustDial lists a badminton synthetic court at ₹250/hr
   (holiday) / ₹350/hr (Mon–Fri) for the same venue — far below
   the TapTurf rate; confirm which rate a badminton booking pays.
   Source: https://www.tapturf.in/turf/players-sports-turf-vadgaon-sheri

### Bangalore
6. **Smash & Sprint, VGP Layout, Kudlu — ₹1,100/hr flat, 06:00–23:00.**
   `BOTH`. "One football ground and 5 indoor badminton courts"
   (TapTurf); the venue describes itself as serving "all your
   Badminton & Football needs". Coords 12.88979186, 77.6525391
   (place_id 1506392699804695, category Badminton Court, address
   "1st Cross Rd", Bengaluru 560068; hours 06:00–23:00 and phone
   +919945559955 confirmed by the same record). Price ₹1,100 flat
   all day (TapTurf). Flag: JustDial lists badminton synthetic PVC
   courts at ₹170–₹900/session for the same venue — unreconciled
   with TapTurf's ₹1,100/hr; confirm with the venue.
   Source: https://www.tapturf.in/turf/smash-sprint-vgp-layout
7. **Iblitz Sports Club, Mahadevapura — ₹1,000/hr in the draft (range ₹800–1,000), 06:00–23:00.**
   `BOTH`. "Swimming pool, 7 badminton courts (some wooden), a
   cricket turf, football and snooker" (TapTurf); badminton academy
   on site. Coords 12.98940557, 77.71890687 (place_id
   960275888156923, address "Iblitz sports club", Bengaluru
   560048; hours 06:00–23:00 and phone +919901111217 confirmed by
   the same record). Price: TapTurf morning ₹1,000, afternoon
   ₹800, evening/night ₹1,000. Draft uses the morning rate
   ₹1,000 per the football draft's morning/lowest rule — flag:
   the lowest rate is the afternoon ₹800, so confirm whether the
   stored single price should be ₹1,000 or ₹800. Flag: a second
   Places record (place_id 446582868485001, 71/2 Panathur Main Rd)
   is marked permanently closed — that is a different/old branch,
   not this Mahadevapura/Basavanna Nagar venue; do not use its
   coords.
   Source: https://www.tapturf.in/turf/iblitz-sports-club-mahadevapura
8. **DEE Sports Hongasandra — ₹1,300/hr flat, 06:30–22:30.**
   `BOTH`. Box cricket and football turf, plus badminton (red-mat
   courts per venue reviews), swimming, table tennis, squash and
   snooker (TapTurf; Playo lists badminton as bookable). Coords
   12.89741577, 77.62193428 (place_id 786438139200040, address
   "104/1, 4th main, Devarachikkanahalli Main Rd", Bengaluru
   560114; hours 06:30–22:30 and phone +919900775253 confirmed by
   the same record; Playo's embedded map gives 12.897381,
   77.621996, ~7 m away — same pin). Price ₹1,300 flat all day
   (TapTurf). Flags: postcode conflict — TapTurf and Places say
   560114, Playo and JustDial say 560068 (draft uses 560114);
   hours conflict — TapTurf/Places say 06:30–22:30, JustDial says
   05:30–22:30 (draft uses 06:30). Playo lists a different phone
   (9901805906); draft keeps the TapTurf/Places number
   +919900775253.
   Source: https://www.tapturf.in/turf/dee-sports-hongasandra

## Gaps in this batch

- Lat/lng blank on 1 of 8 rows (Oxygen Sports Arena). Google Maps
  links blank on all 8 rows — add from Maps when pins are
  confirmed.
- No badminton price is owner-verified, and for all 6 `BOTH`
  rows the stored price is the TapTurf venue (turf) rate, not a
  verified badminton-court rate — see "The single-price problem"
  above. Confirm each price with the venue before importing.
- Lucknow has only 2 rows and only 1 with coords; no
  badminton-only commercial venue beyond Srivastava Sports Club
  turned up on TapTurf (Lucknow's TapTurf badminton listings are
  turf venues listing badminton as an extra). A targeted search of
  badminton academies (e.g. BBD UP Badminton Academy, KD Singh
  Babu Stadium) would need pay-and-play hourly rates, which those
  venues do not publish — left out rather than guessed.
- No HSR / Koramangala / Hebbal / Sarjapur (Bangalore) badminton
  venue with a verifiable price turned up in this round.

## Existing football rows that could become BOTH (coordinator's call — NOT in this file)

These `turfs-draft.csv` rows verifiably offer bookable badminton
as well as football, so their `sport` could be flipped
`FOOTBALL` → `BOTH` when the coordinator edits that file. Do not
duplicate them here.

- Athletes Sports Arena, Lucknow — TapTurf lists badminton,
  pickleball, table tennis alongside football/box cricket.
- Lucknow Bash Arena, Atif Vihar — TapTurf and Playo list
  badminton (Playo has it under Badminton venues).
- PrimePlay, Gomti Nagar — TapTurf notes badminton on site.
- Arya Sports Complex, Wagholi, Pune — TapTurf lists badminton
  and pickleball alongside football/futsal.
- Playon Sports Arena, Electronic City, Bangalore — TapTurf page
  also lists badminton.
- Sportfit, Whitefield, Bangalore — badminton 24/7, football/box
  cricket 05:00–22:30 (venue's own site). Flag: if this row ever
  becomes `BOTH`, one open/close pair cannot represent badminton
  (24/7) and football (05:00–22:30) — same single-hours problem
  as the single-price problem.

## Box cricket decision — KEEP as a facilities tag, do NOT add a CRICKET sport value

### What was inspected

- `arena-service/src/main/java/com/arenafinder/arena/model/Arena.java`
  — `Sport` enum is `FOOTBALL, BADMINTON, BOTH` (lines 55–59),
  stored as `EnumType.STRING`. `BOTH` means football + badminton.
- `ArenaRepository.java` — `findBySport`, `findByCityAndSportIgnoreCase`
  (exact enum match), `existsBySport`.
- `ArenaService.java` — `getArenasBySport` and
  `getArenasByCityAndSport` exact-match the enum; only
  `getArenasNearby` has special `BOTH`-matches-any-sport handling
  (lines 105–110).
- `ArenaController.java` — `Arena.Sport.valueOf(sport.toUpperCase())`
  on the `sport` query param.
- `ArenaDTOs.java` — create/update/response DTOs all carry
  `Arena.Sport`.
- `ai-service/.../AiRecommendationService.java` — `parseIntent`
  maps football/soccer/turf → `FOOTBALL`, badminton/court/shuttle
  → `BADMINTON`. No cricket handling; "turf" already maps to
  `FOOTBALL`.
- `frontend/index.html` — sport `<select>` offers only Football /
  Badminton; `frontend/app.js` — `sportLabel()` handles
  `FOOTBALL` / `BADMINTON` / `BOTH`; card tags parse facilities
  and add a "Box Cricket" tag (`app.js:507`).
- `tools/turf-importer/import_turfs.py` — `SPORTS =
  {"FOOTBALL", "BADMINTON", "BOTH"}`.
- Data: all 27 football turfs and all 6 `BOTH` rows in this draft
  offer box cricket — always on the same turf, at the same price
  and hours as football. No venue anywhere in the research is
  cricket-only, and no venue publishes a separate cricket price
  or cricket hours.

### Decision

Keep box cricket as a facilities tag. Do not add `CRICKET` to the
enum.

### Reasoning

1. There is no bookable cricket-only product in the data. Box
   cricket is played on the football turf, at the football price,
   in football hours. A `CRICKET` enum value would imply a
   distinct bookable sport with its own price/hours, which no
   venue supports — it would be a false category, and every one
   of the 33 venues would then need a judgement call
   (FOOTBALL vs CRICKET vs a new three-way BOTH?) that the data
   cannot answer.
2. Adding a fourth value does not fix the real structural gap
   this research exposed: one `price_per_hour` and one
   open/close pair per arena cannot represent per-sport rates
   and hours (badminton ₹250–350/hr vs turf ₹650–1,000/hr at the
   same venue; Sportfit badminton 24/7 vs football 05:00–22:30).
   A `CRICKET` value multiplies that problem instead of solving
   it. Per-sport pricing/hours is the change that would matter,
   and it is a bigger redesign (see below), not a one-enum
   addition.
3. The facilities tag already works: `app.js:507` renders a
   "Box Cricket" tag on cards from the facilities string, and
   every football row already carries the `box cricket` token.
   What is missing is only discoverability for a user who types
   "box cricket" — a search-intent fix, not a data-model fix.
4. Revisit if and only if a cricket-only venue with its own
   price/hours appears, or per-sport pricing is built. Then the
   honest change is `CRICKET` plus a sports-set model (replacing
   the single enum), not a fourth enum value bolted onto a
   single-price arena.

### Implementation plan (smallest honest change — coordinator to implement; no code edited here)

1. **AI intent (`ai-service/.../AiRecommendationService.java`,
   `parseIntent`)**: treat cricket as the turf product — if the
   message contains "cricket" or "box cricket", set sport
   `FOOTBALL` (the turf is the bookable unit). Place the check
   with the existing football branch ("turf" already maps to
   `FOOTBALL`), so "box cricket turf in pune under 800" resolves
   to FOOTBALL / Pune / 800. Do NOT map cricket to a new sport
   value (there are no such rows, so it would return zero
   results). Tests: add cases to
   `AiRecommendationServiceTest` — "box cricket in pune",
   "cricket turf lucknow under 1000", and a regression case that
   "badminton court" still resolves to `BADMINTON`.
2. **Frontend (optional, low priority)**: the "Box Cricket" tag
   already renders on cards. Optionally add a "Box cricket"
   quick-filter chip that filters the loaded list client-side on
   `facilities` containing "box cricket" (same pattern as the
   existing sport chips, `app.js:970`). No backend change needed
   for this. If added, `node --check frontend/app.js`.
3. **Importer (`tools/turf-importer/import_turfs.py`)**: no change.
   Keep the convention that box cricket is the lowercase
   facilities token `box cricket`, semicolon-separated — already
   the convention in `turfs-draft.csv` and in this file.
4. **Data**: no change. No `data.sql` rewrite, no re-import.
5. **Explicitly NOT doing**: no enum change, no DB migration, no
   DTO/controller/repository change, no new `CRICKET` value
   anywhere, no frontend sport-select option for cricket.

### Related pre-existing bug found while inspecting (not box-cricket, but blocks these BOTH rows)

`getArenasByCityAndSport` / `getArenasBySport` exact-match the
enum, so a `BOTH` arena does NOT appear in a city + `FOOTBALL`
(or city + `BADMINTON`) search — only `getArenasNearby` has the
`BOTH`-matches-anything handling. Once the 6 `BOTH` rows in this
draft are imported, "football in Pune" would silently miss Full
On Sportz, Downtown and Players Sports Turf. Fix alongside the
intent change: make `getArenasByCityAndSport` and
`getArenasBySport` include `BOTH` arenas for any sport filter
(same logic as `getArenasNearby` lines 105–110), with tests in
`ArenaServiceTest`. This is a backend-only fix, no enum change.

## How to finish it

1. For each row, confirm price (turf rate vs badminton rate —
   see "The single-price problem"), hours and lat/lng with the
   venue (call / Google Maps) and correct the row. Delete any row
   you cannot confirm — do not import a guess.
2. Fill the blank `latitude` / `longitude` on Oxygen Sports Arena
   (Google Maps pin by hand) and the blank `google_maps_link` on
   all rows.
3. Copy the finished rows into a new CSV (or rename this file)
   and run:
   ```bash
   cd tools/turf-importer
   python3 import_turfs.py badminton.csv --owner-id 1 --out badminton.sql
   ```
   Rows still missing a required field will be skipped with a
   reason. Do NOT re-append `turfs.sql` — generate a fresh SQL
   file from this file only.
4. Append `badminton.sql` to
   `arena-service/src/main/resources/data.sql` and restart the
   arena-service (`docker compose up -d`).

## What this draft does not do

- It does not add any venue to the app — nothing was imported.
- It does not change the sport enum, any code, or `turfs-draft.csv`.
- It covers badminton only, 2–3 venues per city. More badminton
  venues per city (and HSR / Koramangala / Hebbal / Sarjapur in
  Bangalore) are still open.

---

## Task (c) — the 3 football turfs still missing coordinates

Checked again 2026-11-12. **No verified pin was found for any of
the three** — no matching place record surfaced, so lat/lng stay
blank in `turfs-draft.csv`. New address/phone/price details found
along the way (for the coordinator's file, not edited here):

- **Lucknow Bash Arena, Atif Vihar** — fuller address now known:
  near City Law College Rd, Atif Vihar, Lucknow, Uttar Pradesh
  226028 (TapTurf: "BBD University, near, City Law College Rd,
  Atif Vihar"); the venue's own Instagram gives phone
  +917518002467 and address "Atif Vihar Colony, near city law
  college, Tiwari Ganj". Flag: Instagram advertises ₹799/hr (and
  ₹1,399/2 hrs) vs TapTurf ₹700/hr — price conflict to confirm.
  Also lists badminton (Playo has it under Badminton venues), so
  it is a candidate to flip to `BOTH` — see above.
- **Turf Masters, LDA Colony** — address confirmed: 552, Hind
  Nagar, Sector C1, LDA Colony, Lucknow 226012 (Playo). Hours
  conflict already flagged stands (TapTurf 05:00–23:30 vs Playo
  6 AM–12 AM). New: the venue's own Instagram price list
  (Aug 2026) says Mon–Fri ₹800/hr before 5 PM / ₹1,000 after
  5 PM, Sat–Sun ₹1,000 / ₹1,100 — conflicts with TapTurf's
  ₹900–1,350 range in the draft. Confirm price with the venue.
- **Legacy Sports Arena, Narhe, Pune** — still no place record.
  Fullest address now known from the venue's own visiting card:
  Sr.No. 45/1, opp. Pokale Mankar Society, near Paranjape
  Abhiruchi Parisar, Manaji Nagar, Narhe, Pune 411041; phone
  +919730522675 (matches the draft). The venue opened 19 Apr
  2026 and also offers pickleball. Needs a Google Maps pin by
  hand — the street address above is the best lead for it.
