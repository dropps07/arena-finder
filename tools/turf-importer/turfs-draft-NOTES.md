# Turf draft — 9 real venues (DRAFT, do NOT import as-is)

Researched 2026-11-12 from TapTurf listings (rates as of Oct 2026).
File: `turfs-draft.csv` — same columns as `turfs-template.csv`.

## What is verified, and what is not

- **Names, areas and that these are real commercial turfs:** yes — each
  appears on TapTurf as an active football / box-cricket venue.
- **Prices:** TapTurf-listed only, NOT owner-verified. TapTurf itself
  says "confirm the rate with the turf". Where a venue lists different
  rates by time of day, the draft uses the morning / lowest rate and
  the full range is in the notes below. The app stores ONE price per
  hour, so pick one rate per turf before importing.
- **Hours:** only filled in where TapTurf stated them. Blank means
  "not found in the source" — do not guess; check the turf.
- **Coordinates:** only filled in where geocoding matched the venue
  address at FULL_ADDRESS level. Blank means the geocoder only found
  the area, not the venue — get lat/lng from Google Maps for those.
  Two coordinates are street-level approximations, flagged below.
- **Sport:** all `FOOTBALL`. Every venue also offers box cricket, which
  the app cannot represent (only FOOTBALL / BADMINTON / BOTH), so
  football is the fitting choice. No badminton-only venue is in this
  draft — that still needs a separate search.

## Per-venue notes

### Lucknow
1. **Lucknow Bash Arena, Atif Vihar — ₹700/hr, open 24h.**
   TapTurf: ₹700 all day, artificial turf, 6-a-side / 8-a-side.
   No street address or coordinates found — lat/lng blank.
   Source: https://www.tapturf.in/turf/lucknow-bash-arena-atif-vihar
2. **Athletes Sports Arena, Nirala Nagar — ₹1,400/hr (range ₹1,400–1,500), 06:00–24:00.**
   TapTurf: artificial turf, 6-a-side. Geocoder matched the name to
   "Sector B, Janki Puram" instead of Nirala Nagar — conflicting
   addresses, so lat/lng left blank. Confirm which is right.
   Source: https://www.tapturf.in/turf/athletes-sports-arena-nirala-nagar
3. **Glory Multisports Turf, Takrohi Rd, Indira Nagar — ₹900/hr (range ₹900–1,100).**
   Hours not stated in the source — blank. Coordinates 26.90417,
   81.01931 are a FULL_ADDRESS geocode match, but the geocoder's
   street is Baba Hospital Road, not Takrohi Rd — check on Maps.
   Source: https://www.tapturf.in/turf/glory-multisports-turf-indira-nagar

### Pune
4. **Force Playing Fields, Model Colony, Shivajinagar — ₹1,300/hr (listed range ₹1,200–2,400 across turf sizes).**
   Address: Gokhale Path, near Om Supermarket. Hours not stated —
   blank. Geocoder only found Model Colony, so lat/lng blank.
   Source: https://www.tapturf.in/turf/force-playing-fields-model-colony-pune
5. **Turf Up - Kharadi, Ubale Nagar, Kharadi — ₹1,000/hr (range ₹1,000–1,300), open 24h.**
   Behind Podar International School, near EON IT Park. No geocode
   result at all — lat/lng blank.
   Source: https://www.tapturf.in/turf/turf-up-kharadi
6. **Impetus Sporting, Wakad — ₹1,000/hr, 06:00–23:00.**
   Datta Mandir Road, 8-a-side, artificial turf. Coordinates
   18.60323, 73.76471 are STREET-level (Datta Mandir Rd), not the
   venue itself — confirm the pin.
   Source: https://www.tapturf.in/turf/impetus-sporting-wakad

### Bangalore
7. **Whitefield United Sports Arena, Doddanekkundi — ₹1,450/hr (range ₹1,450–5,000 across turf sizes).**
   Alpine Eco Rd, opposite Alpine Eco Apartments. Hours not stated —
   blank. Coordinates 12.97183, 77.70087 are a FULL_ADDRESS match
   (relevance 97).
   Source: https://www.tapturf.in/turf/whitefield-united-sports-arena-doddanekkundi
8. **Sportonix Sports Arena, Whitefield — ₹1,200/hr (listed range ₹700–1,700), 06:00–22:00.**
   Opp. Bharath petrol bunk, ITPL Main Road, Channasandra. Geocoder
   only found Whitefield district — lat/lng blank.
   Source: https://www.tapturf.in/turf/sportonix-sports-arena-whitefield
9. **Sportfit, Whitefield — ₹1,600/hr.**
   Immadihalli Main Rd, Hagadur. Hours not stated — blank.
   Coordinates 12.96788, 77.75714 are a FULL_ADDRESS match
   (relevance 99).
   Source: https://www.tapturf.in/turf/sportfit-whitefield

## How to finish it

1. For each row, confirm price, hours and lat/lng with the turf
   (call / Google Maps) and correct the row. Delete any row you
   cannot confirm — do not import a guess.
2. Fill every blank `latitude`, `longitude`, `open_time`,
   `close_time` (and `price_per_hour` if a range needs choosing).
   Note: the importer needs close_time after open_time on the same
   day, so a venue open past midnight is entered as e.g.
   `06:00`–`23:59`, as done for the 24-hour venues above.
3. Copy the finished rows into `turfs-template.csv` (or rename this
   file) and run:
   ```bash
   cd tools/turf-importer
   python3 import_turfs.py turfs.csv --owner-id 1 --out turfs.sql
   ```
   Rows still missing a required field will be skipped with a reason.
4. Append `turfs.sql` to `arena-service/src/main/resources/data.sql`
   and restart the arena-service (`docker compose up -d`).

## What this draft does not do

- It does not add any venue to the app — nothing was imported.
- It does not set the Groq key — the AI will still use its local
  fallback template until `GROQ_API_KEY` is set in `.env`.
- It covers football only, 3 venues per city. Badminton venues and
  more football venues per city are still open.

---

## Added 2026-11-12 — 18 more venues (rows 10–27, 9 per city total)

All TapTurf-listed, Oct 2026 rates, NOT owner-verified. Ajey confirmed the first 9 draft prices correct on 2026-11-12; these 18 still need his price confirmation. Nothing imported.

### Lucknow (rows 10–15)
10. **Turf Masters, LDA Colony — ₹900/hr (range ₹900–1,350), 05:00–23:30.** Lat/lng blank — geocoder only matched the area. Also on Playo (6 AM–12 AM). Source: https://www.tapturf.in/turf/turf-masters-lda-colony
11. **Victory Vault Turf, Gomti Nagar Ext. — ₹850/hr (range ₹850–1,000), 24h.** Coords 26.84014, 81.03064 — FULL_ADDRESS match. Source: https://www.tapturf.in/turf/victory-vault-turf-gomti-nagar
12. **PrimePlay, Gomti Nagar — ₹800/hr flat (Google listing on same page shows ₹800–1,000), 24h.** Coords 26.83296, 81.00858 — FULL_ADDRESS match. TapTurf notes badminton on site — if that is a bookable court, this could be `BOTH` in the app, otherwise `FOOTBALL`. Source: https://www.tapturf.in/turf/primeplay-gomti-nagar
13. **NXT Gen Arena, Jankipuram — ₹700/hr in the draft (afternoon lowest; morning ₹800, evening/night ₹1,000), 05:00–23:59.** Lat/lng blank — street-level geocode only (Jankipuram Garden Rd). Flag: confirm whether the stored single price should be ₹700 or ₹800. Source: https://www.tapturf.in/turf/nxt-gen-arena-jankipuram
14. **Infinity Arena by Mr. Ten, Gomti Nagar — ₹1,200/hr flat, 24h.** Lat/lng blank — Plus Code V288+WMQ on the listing, get the pin from Maps. Source: https://www.tapturf.in/turf/infinity-arena-by-mr-ten-gomti-nagar
15. **Turf Kings – A Sports Lounge, Krishna Nagar — ₹1,200/hr flat, 24h.** Lat/lng blank — street-level geocode only. Source: https://www.tapturf.in/turf/turf-kings-a-sports-lounge-krishna-nagar

### Pune (rows 16–21)
16. **Forza Football, Anand Nagar — ₹450/hr flat, 06:00–22:30.** Lat/lng blank. 2 turfs, 4.5 (1,394 reviews). Source: https://www.tapturf.in/turf/forza-football-pune
17. **Phoenix Arena, Kondhwa — ₹600/hr lowest (range ₹600–1,300), 06:00–23:00.** Lat/lng blank. Source: https://www.tapturf.in/turf/phoenix-arena-kondhwa
18. **Kurukshetra Multi Sports Arena, Kothrud — ₹500/hr lowest (range ₹500–1,200), 24h.** Lat/lng blank. Source: https://www.tapturf.in/turf/kurukshetra-multi-sports-arena-kothrud
19. **Legacy Sports Arena, Narhe — ₹400/hr lowest (range ₹400–1,000), 06:00–23:00.** Lat/lng blank. Newer venue, only 15 reviews. Source: https://www.tapturf.in/turf/legacy-sports-arena-narhe
20. **Arena 55, Ambegaon Budruk — ₹600/hr lowest (range ₹600–1,400), 24h.** Lat/lng blank. Source: https://www.tapturf.in/turf/arena-55-ambegaon-budruk
21. **Arya Sports Complex, Wagholi — ₹600/hr lowest (range ₹600–800), 24h.** Lat/lng blank. Also offers badminton/pickleball — filed as FOOTBALL (primary listing is football/futsal). Source: https://www.tapturf.in/turf/arya-sports-complex-wagholi
- Spare verified alternate (not in the CSV): Athletes Arena Turf & Sports Academy, Kondhwa Budruk — ₹600/hr lowest (range ₹600–1,300), 24h, phone +919371003838. Source: https://www.tapturf.in/turf/athletes-arena-turf-sports-academy-kondhwa-budruk

### Bangalore (rows 22–27)
22. **Tackle Jayanagar — ₹1,200/hr lowest (range ₹1,200–3,000), 06:00–22:00.** Coords 12.94651, 77.59202 — FULL_ADDRESS match. No phone on the listing. Source: https://www.tapturf.in/turf/tackle-jayanagar-hombegowda-nagara
23. **Playon Sports Arena, Electronic City Phase II — ₹800/hr flat, 05:00–23:00.** Coords 12.85169, 77.67008 — FULL_ADDRESS match. Page also lists badminton. Source: https://www.tapturf.in/turf/playon-sports-arena-electronic-city-phase-ii
24. **Bangalore Football Turf, Kalyan Nagar — ₹1,400/hr lowest (range ₹1,400–3,200), 05:30–23:00.** Coords 13.02778, 77.6328 — STREET-level only, confirm the pin. Source: https://www.tapturf.in/turf/bangalore-football-turf-kalyan-nagar
25. **Home Turf, Rajarajeshwari Nagar — ₹600/hr lowest (range ₹600–1,000), 16:00–22:00 as listed.** Flag: the page lists morning prices even though opening is 16:00 — confirm hours with the turf. Coords 12.91207, 77.51361 — STREET-level only. Source: https://www.tapturf.in/turf/home-turf-rajarajeshwari-nagar
26. **Dribble Den, Begur — ₹1,300/hr flat (range ₹1,300–2,500), 05:00–23:30.** Coords 12.85989, 77.60861 — STREET-level only; geocoder postcode (560076) differs from TapTurf's (560114), confirm the pin. Source: https://www.tapturf.in/turf/dribble-den-begur
27. **Legacy Sports Turf, Electronic City — ₹1,600/hr in the draft (rate table; weekend ₹1,800).** Flag: page header says "from ₹950/hr" and summary range ₹950–1,800, but ₹950 does not appear in the rate table — confirm the lower rate with the turf before importing. Lat/lng blank. Source: https://www.tapturf.in/turf/legacy-sports-turf-doddanagamangala-village

### Gaps in this batch
- Lat/lng still blank on 9 of the 18 new rows; 3 more are street-level approximations. Get pins from Google Maps before importing.
- Hours are now filled for all 18 new rows (unlike the first 9), except where flagged above.
- Still no badminton-only venue in the draft, and no HSR / Koramangala / Hebbal / Sarjapur (Bangalore) venue with a verifiable price turned up — worth a separate targeted search if Ajey wants those areas.
- All 18 also offer box cricket, which the app cannot represent.

---

## Fill-in 2026-11-12 — coordinates and hours (Places-verified)

15 rows updated. Coordinates below come from Places place records (name + address matched), not from area geocoding. Hours come from Places where available, otherwise TapTurf / the venue's own site as noted. All 27 rows now have hours; 23 of 27 have lat/lng.

### Lucknow
- **Athletes Sports Arena** — 26.87765917, 80.93367515 (place_id 1164402588523705). Nirala Nagar confirmed by TapTurf ("B-111, Bans Mandi, Nirala Nagar") and the venue's own Instagram — the earlier Janki Puram geocode match was wrong, do not use it. Hours 06:00–23:59 already in the draft, confirmed.
- **NXT Gen Arena** — 26.92275999, 80.95863718 (place_id 1008645304661222). Hours 05:00–23:59 already in the draft, confirmed.
- **Infinity Arena by Mr. Ten** — 26.86743994, 81.0166861 (place_id 1182213870331923). Near-miss rejected: "Mr. Ten" (26.867759, 81.015338) is a Chinese restaurant at the same complex, not the turf.
- **Glory Multisports Turf** — hours 06:00–23:59 (TapTurf Mon–Sun 6 AM–12 AM, corroborated by Playo "6 AM–12 AM"; 12 AM rendered as 23:59 per the importer's same-day close rule). Coords unchanged.
- Still blank: **Lucknow Bash Arena, Turf Masters, Turf Kings** — no matching place record found in three search rounds each. Need a Google Maps pin lookup by hand. Flag: Turf Masters hours conflict between sources (TapTurf 05:00–23:30 vs Playo 6 AM–12 AM) — not confirmed.

### Pune
- **Force Playing Fields** — 18.53264339, 73.83618528 (place_id 529285562305542); hours 06:00–23:30 (was blank).
- **Turf Up - Kharadi** — 18.56086348, 73.96043609 (place_id 1282576706226096).
- **Forza Football** — 18.47428903, 73.81009464 (place_id 3309489196045525). Flag: Places phone is +917745834477, TapTurf says +919881066133 — the 77458 number also appears on Forza's own Instagram for the Sun City venue, so the pin is accepted; the draft keeps the TapTurf number.
- **Phoenix Arena** — 18.44972631, 73.88597053 (place_id 1053460586580272).
- **Kurukshetra Multi Sports Arena** — 18.50246884, 73.79177951 (place_id 369390482928231). Flag: Places postcode 411052, draft says 411058 — address/phone otherwise match exactly; postcode worth a check.
- **Arena 55** — 18.44700026, 73.83768699 (place_id 1294088014946611).
- **Arya Sports Complex** — 18.57776568, 73.98596366 (place_id 631357172382427). Weakest match: Places gives no street address (city Haveli, postcode 412207), but postcode and phone match, so the pin is accepted.
- Still blank: **Legacy Sports Arena, Narhe** — no place record surfaced at all (only TapTurf/Playo listings and social posts). Known from those sources: Sr.No. 45/1, opp. Pokale Mankar Society, near Paranjape Abhiruchi Parisar / Manaji Nagar, Narhe, Pune 411041. Needs a Google Maps pin by hand.

### Bangalore
- **Sportonix Sports Arena** — 12.98317278, 77.774433 (place_id 483111820483595). Hours 06:00–22:00 confirmed.
- **Legacy Sports Turf** — 12.8645889, 77.6684889 (place_id 1252932036707966). Hours stay 00:00–23:59 from TapTurf (24h); Places hours incomplete.
- **Whitefield United Sports Arena** — hours 00:00–23:59 (TapTurf "Open 24 hours", Justdial "Open 24 Hrs"). Coords unchanged (12.97183, 77.70087) — place record 12.97257983, 77.70113297, ~85 m away, a venue pin either way.
- **Sportfit** — hours 05:00–22:30 (football, from the venue's own site sportfitblr.in: "Badminton: 24/7 · Football/Box Cricket: 5 AM–10:30 PM"). TapTurf's "Open 24 hours" appears to be the badminton hours conflated with football; Justdial says 7 AM–11 PM, which conflicts with both. Flag: if this row ever becomes `BOTH`, one open/close pair cannot represent badminton (24/7) and football (05:00–22:30). Coords unchanged (12.96788, 77.75714) — place record essentially identical.
- Still unverified (street-level coords, no matching place record): **Bangalore Football Turf** (13.02778, 77.6328), **Home Turf** (12.91207, 77.51361), **Dribble Den** (12.85989, 77.60861) — need a Google Maps pin check by hand. Flag: Khelomore/Yappe say Bangalore Football Turf closes 23:30, TapTurf says 23:00 — draft keeps 23:00, confirm.

---

## Merged into the stack 2026-11-12
- `turfs.sql` generated (23 valid, 4 skipped: Lucknow Bash Arena, Turf Masters, Turf Kings, Legacy Sports Arena Narhe — no lat/lng) and appended to `arena-service/src/main/resources/data.sql`. That file now holds 26 arenas: 3 demo seeds + 23 real.
- Do NOT re-append this file. Future additions: make a new CSV with only the new rows, generate a new SQL file from it, and append that.

## Fill-in 2026-11-12 — Turf Kings pin found
- **Turf Kings - A Sports Lounge, Krishna Nagar** — 26.79596, 80.87969. Geocoder exact name match, FULL_ADDRESS, relevance 100; reverse geocode returns the same venue name and address (Krishna Nagar Talkotora Marg, Indra Lok Colony-Block K, Lucknow 226023). Filled into turfs-draft.csv — 24 of 27 now complete. NOT yet added to data.sql (the 23 already merged must not be re-appended — add Turf Kings as a single row only, when Ajey confirms).
- Still blank: Lucknow Bash Arena, Turf Masters, Legacy Sports Arena Narhe — geocoder found only sub-district/street-level matches, not venue-level. Need hand pins from Google Maps.

---

## Enrichment 2026-11-12 — Places (ratings, hours, phones, photos)

Source: Places (`browser.search` → numeric `place_id` → `/opt/hatch/bin/places details <id> --summary`, plus full details with `--num-gallery-media 5` for photos). All 27 venues attempted. Prices untouched (TapTurf Oct 2026, Ajey-confirmed; Places does not supply prices). No scraping of Google Maps / Playo / Hudle. Full per-venue rows in `turfs-enrichment.csv` (same folder), columns: `name,city,rating_avg,rating_count,hours_places,phone_places,place_id,photo_url,photo_source,notes`.

Why a separate file: `import_turfs.py` only carries the fixed `EXTRA` columns (`phone, google_maps_link, surface, facilities, checked_on`) into the sidecar — any extra columns added to `turfs-draft.csv` would be silently dropped on import, not break validation. So enrichment lives in `turfs-enrichment.csv`; `turfs-draft.csv` was NOT edited in this pass.

### Coverage (Places only)
- Place record found (name + address/area match): **16 of 27**. New this pass: Impetus Sporting (833188214242797), Whitefield United (2893046130997607), Victory Vault Turf (1942482913371762), Playon Sports Arena (596647038727496).
- No Places record: **11 of 27** — Lucknow Bash Arena, Glory Multisports Turf, Sportfit, Turf Masters, PrimePlay, Turf Kings, Legacy Sports Arena (Narhe), Tackle Jayanagar, Bangalore Football Turf, Home Turf, Dribble Den. (Non-Places ratings/phones for these are in the CSV `notes` column, labelled as such — do NOT treat them as Places data.)
- Places rating (non-null): **2 of 27** — Force Playing Fields 4.71 (78 reviews), Forza Football 4.85 (67). Every other Places record returns rating null — Places simply has no rating for them; blank means unknown, not zero.
- Places hours **agree** with the CSV for 8: Athletes 06:00–00:00, NXT Gen 05:00–00:00, Force 06:00–23:30, Phoenix 06:00–23:00, Forza 06:00–22:30, Sportonix 06:00–22:00, Impetus 06:00–23:00, Playon 05:00–23:00. (Places "00:00" close = midnight; CSV renders it 23:59 per the importer rule.)
- Places hours **incomplete** (open time only, close null — does not contradict the CSV) for 8: Turf Up, Infinity, Kurukshetra, Arena 55, Arya, Legacy Sports Turf, Victory Vault, Whitefield United. No Places record contradicts any CSV hours.
- Places phone: all 16 records have one. **New vs CSV (CSV phone blank): 6** — Athletes +917985079328, Force +919152000902, Turf Up +917066999666, Impetus +918788653984, Whitefield United +919364009290, Sportonix +916364307888. **Matches CSV: 8** — NXT Gen, Phoenix, Kurukshetra, Arena 55, Arya, Playon, Legacy Sports Turf, Victory Vault. **Conflicts (do NOT overwrite CSV without checking): 2** — Infinity (Places +919889708524 vs CSV/TapTurf +918268149625), Forza (Places +917745834477 vs CSV/TapTurf +919881066133; Places number corroborated by Forza's own Instagram for the Sun City venue — known flag).

### Missing pins — still 3 blank, Turf Kings unconfirmed
- **Lucknow Bash Arena, Turf Masters, Legacy Sports Arena (Narhe): 0 of 3 resolved.** Two search rounds each on 2026-11-12 returned no Places record (only TapTurf/Playo/Instagram listings and social posts). Coordinates stay blank in `turfs-draft.csv`; still need a Google Maps pin by hand. New detail for Bash Arena: venue's own Instagram gives WhatsApp 7518002467 and address "Atif Vihar Colony, near City Law College, Tiwariganj" (also a second number 9918768865 on a tournament poster — unconfirmed which is the booking number).
- **Turf Kings – A Sports Lounge: pin NOT confirmed by Places.** No Places record exists (2 search rounds); the CSV pin 26.79596, 80.87969 (geocoder, exact-name FULL_ADDRESS match) stands but is unverified by Places. Do not treat it as Places-confirmed.

### Other flags from this pass
- **Impetus Sporting:** Places pin 18.601781, 73.763094 is ~230 m from the CSV pin 18.60323, 73.76471 (CSV pin was street-level). Suggested venue-level correction — NOT applied to the CSV; needs Ajey/coordinator confirm.
- **Turf Up - Kharadi:** Places address lists city "Haveli", postcode 412207, but street address ("behind Podar International School") and coords match the draft venue; flag for check.
- **Dribble Den (no Places record):** venue's own site dribbleden.com says hours Mon–Sun 6:00 AM–11:00 PM vs CSV 05:00–23:30 — open and close both differ.
- **Bangalore Football Turf (no Places record):** Khelomore says 5:30 AM–11:30 PM vs CSV close 23:00; LBB lists a different phone +919886439227 vs CSV +919739136908.
- **Turf Masters (no Places record):** Playo hours 6 AM–12 AM still conflict with CSV 05:00–23:30 (known flag).
- **PrimePlay (no Places record):** District lists price range ₹1,000 vs CSV ₹800 (CSV price unchanged).
- **Victory Vault:** Places pin 26.840136, 81.031936 vs CSV 26.84014, 81.03064 (~130 m; both venue-level, fine).

### Photos — 5 of 27 have a verified real photo
Method: full Places details with `--num-gallery-media 5` for all 16 place_ids; each candidate image was downloaded and visually inspected before accepting. Only images that are actually of that venue were kept. All accepted URLs are Meta CDN links (`scontent-*.cdninstagram.com` / `scontent-*.xx.fbcdn.net`) carrying token query params — they are publicly served and were fetched successfully on 2026-11-12, but the tokens can expire, so the coordinator should **download and self-host** them rather than hotlinking long-term. No stock photos, no other venue's photo, no scraped images. `browser.search` surfaced no direct public photo URLs for any venue (only Instagram/Facebook post pages, whose images cannot be hotlinked without scraping), so no venue without a Places gallery got a photo from search either.

| Venue | Photo URL source | What it shows (visually verified 2026-11-12) |
| --- | --- | --- |
| Force Playing Fields | Places `hero_banner` (FB cover) | Venue-branded collage incl. real turf photos (football, cricket on the turf); names "Baner \| Model Colony" |
| Forza Football | Places `hero_banner` (FB cover) | Wide shot of the actual pitch — green turf, goal, player banners, apartment blocks |
| Impetus Sporting | Places `hero_banner` (venue Instagram) | Trophy winner standing on the turf at the venue (nets, cricket bats, players behind) |
| Whitefield United Sports Arena | Places gallery image (venue Instagram) | Team group photo on the turf in front of a "Whitefield Football Club & Academy" banner |
| Playon Sports Arena | Places gallery image (venue Instagram) | Player striking a ball on the striped turf at the venue |

Rejected, on purpose:
- **Sportonix Sports Arena:** hero is a stock-sport collage (stadium cricket, skateboarding, basketball, swimming — not the venue) and gallery images are an Onam celebration / swimming, not the turf. No usable photo.
- **Whitefield United hero_banner:** venue logo on white only — not a photo of the ground.
- **Playon hero_banner:** the venue's own Instagram cover is a personal photo ("Omy sweet yyy…"), not the venue — the accepted gallery image is a different item from the same gallery.
- **10 place_ids with zero gallery items and no hero:** NXT Gen, Phoenix, Athletes, Infinity, Legacy Sports Turf, Turf Up, Arena 55, Victory Vault, Kurukshetra, Arya — no photo available via Places.
- **11 venues with no Places record:** no Places gallery exists, so no photo. They keep the "No photos yet" placeholder.

Photo coverage: **5 / 27**. The other 22 keep the placeholder until a real venue photo is obtained legitimately (e.g. venue-supplied photo, or a future Places gallery refresh).
