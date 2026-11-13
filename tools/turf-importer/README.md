# Turf importer — real data for Lucknow, Pune, Bangalore

Fill in `turfs-template.csv` with turfs you have actually researched,
one row per turf, then generate SQL seed rows:

```bash
cd tools/turf-importer
python3 import_turfs.py turfs.csv --owner-id 1 --out turfs.sql
```

## Columns

| Column | Required? | Rule (same as the app) |
| --- | --- | --- |
| `name` | yes | max 100 characters |
| `address` | yes | full address with area/locality |
| `city` | yes | exactly `Lucknow`, `Pune` or `Bangalore` |
| `latitude` / `longitude` | yes | from Google Maps; lat −90..90, lng −180..180 |
| `sport` | yes | `FOOTBALL`, `BADMINTON` or `BOTH` only |
| `open_time` / `close_time` | yes | `HH:mm` 24-hour, close after open |
| `price_per_hour` | yes | ₹, at least 1 |
| `phone`, `google_maps_link`, `surface`, `facilities`, `checked_on` | no | kept in `turfs.sql.extra.csv` — the app does not store these fields yet, so they are **not** silently dropped and **not** invented into the SQL |

A filled row looks like this (values are the shape only — use a
real turf's own name, address, coordinates and price):

```
My Turf Name,Area, Lucknow,26.8467,80.9462,FOOTBALL,06:00,22:00,600,9876543210,https://maps.google.com/?q=...,artificial turf,floodlights; parking,2026-11-12
```

## What the script does

- Validates every row against the app's rules and prints a reason
  for each skipped row (nothing is imported half-valid).
- Writes `turfs.sql` — `INSERT ... ON CONFLICT DO NOTHING` rows in
  the same format as `arena-service/src/main/resources/data.sql`.
- Writes `turfs.sql.extra.csv` with the extra columns for the
  matching valid rows, for when the app gains those fields.

## Applying it

Append `turfs.sql` to `arena-service/src/main/resources/data.sql`
(or run it against the arena database), then restart the
arena-service / `docker compose up -d`. The AI service already
recognises Lucknow, Pune and Bangalore (including "Bengaluru") in
free-text queries, so once the rows are in, `find me a football
turf in lucknow under 800` will filter by that city instead of
falling back to the unfiltered list.

## Why the AI sounded "cached" before this

With no `GROQ_API_KEY` set, the AI service always takes its local
fallback: the same template listing whatever arenas are in the
database — which was only the 3 seed rows (Varanasi ×2, Mumbai ×1).
Setting a free Groq key in `.env` (`GROQ_API_KEY=...`, then
`docker compose up -d ai-service`) switches it to live Groq replies
over the real arenas. The fallback template itself is unchanged;
only the data it lists changes once real turfs are imported.
