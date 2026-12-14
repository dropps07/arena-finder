# Arena Finder — design plan (2026-12-15 redesign)

Subject: booking floodlit turfs and badminton courts by the hour in Indian
cities, mostly for evening games after college/work. Players compare price,
area and timings, hold a slot for 15 minutes, pay, and show up. Owners check
bookings and revenue. The design comes from that world: a turf at night under
sodium floodlights, chalk lines, a fixture list pinned at the gate.

## Palette (named, from the subject)
- Pitch ink `#12291D` — the turf after dark; header, hero band, footer.
- Turf green `#1E6B45` — the lit playing surface; primary actions, links.
- Floodlight `#F6F3E7` — warm white of the lamps; page background, cards.
- Chalk `#E3DCC4` — painted lines; borders, dividers, ticket perforations.
- Sodium amber `#E99B2F` — floodlight glow; prices, selected slots, focus.
- Clay red `#B8432B` — the running track beside the turf; errors, cancel.
- Dusk blue `#22355C` — early-evening sky; AI assistant accents only.

## Type
- Display: Anton (condensed, poster-like) for the listing title, section
  headings, prices and stat values — like a match-day poster, used sparingly.
- Body/UI: Archivo for everything else, tabular numbers for prices/times.
- No serif, no mono labels, no all-caps eyebrows. Sentence case copy.

## Layout
Left-aligned throughout, equal content edges (max 1240px).
```
[ pitch-ink header: wordmark | city | nav | account ]
[ hero band: chalk centre-circle, listing title, venue count ]
[ search desk overlapping hero edge: city | sport | find / near me ]
[ filters row ]
[ arena tickets grid: photo, name, area, tags | price stub ]
[ footer: pitch ink, plain links/text ]
```
Bookings and owner tables read as a scorebook: ruled rows, tabular figures,
status as a stamped tag. Modals are a booking slip: white, chalk border,
amber total. AI assistant is a dusk-blue panel beside plain suggestion rows.

## One memorable element
The chalk centre-circle and halfway line drawn across the hero band (inline
SVG, cropped by the band edge), echoed once in the empty-photo placeholder.
Everything else stays quiet: flat colour, hard 2px rules, small 6px radii,
offset hard shadows only on tickets and modals.

## Principles
- Price and time are the loudest data after the venue name.
- Selected slot = amber fill, like a floodlight switched on.
- Status tags are stamps (bordered, tinted), never gradient pills.
- Motion: one hero entrance, hover lift on tickets, modal rise. Nothing else.
  `prefers-reduced-motion` disables all of it.
- Visible amber focus ring everywhere; touch targets at least 40px.
- Copy names the action: "Find venues", "Pay now", "Cancel · full refund".

## Anti-default review (against the supplied skill's list)
- Not cream + serif + terracotta: floodlight background is paired with a
  deep green ink, condensed sans display and amber/clay from the subject.
- Not black + acid green: background is light, green is turf, accent amber.
- Not broadsheet: no hairline columns or newspaper density.
- Not the SaaS-card kit: tickets have a perforated price stub, hard shadows,
  one radius scale tied to hierarchy, no gradient washes.
- No eyebrow labels, numbered markers, middle-dot meta strings or arrow
  suffixes on buttons. Icons are inline SVG, never emoji.

## References read for this redesign
Supplied frontend-design skill (full text in chat); impeccable.style home
page; taste-skill, ui-ux-pro-max-skill and refero_skill GitHub READMEs
(first ~500 lines of ui-ux-pro-max). Their shared rules applied here:
one design system, real product content, no emoji icons, contrast and focus
checks, responsive breakpoints, record decisions in DESIGN.md. Refero live
screen research needs a paid MCP account and was not used.
