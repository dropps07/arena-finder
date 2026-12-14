-- Duplicate-seed fix (2026-12-15): this file runs on EVERY startup
-- (spring.sql.init.mode=always) and the seed INSERTs below end in
-- ON CONFLICT DO NOTHING — but `arenas` had no unique constraint,
-- so nothing ever conflicted and every restart re-inserted the
-- whole seed set (the same turf showed 3x in "All"). Two steps,
-- in this order, BEFORE any seed INSERT:
--
-- 1. Dedupe what is already there: for each (lower(name),
--    lower(city)) group keep the LOWEST id — the original row —
--    and delete the later copies. Bookings live in booking-service
--    (its own DB, arena_id is a plain Long, no FK), so deleting
--    duplicate arena rows cannot break a foreign key; but a
--    booking made against a duplicate's id would be orphaned,
--    because repointing it across databases is impossible in SQL.
--    Keeping the lowest (original) id is the mitigation: bookings
--    made before the duplicates appeared, and any made by picking
--    the first copy, reference it. A booking made by picking a
--    duplicate copy will show as "Arena #<id>" in My Bookings
--    after this runs — the booking itself is untouched.
--    This DELETE form (subquery, no USING) runs in both Postgres
--    and H2, so the idempotency test executes this exact statement.
--    One merge before deleting: on a DB seeded before the slice-3
--    ownership fix, the ORIGINAL rows have owner_id=1 (the player)
--    and only the duplicate copies carry owner_id=2 (the owner
--    seed account). Keeping the lowest id would resurrect the
--    empty-owner-dashboard bug, so a keeper whose duplicate copy
--    belongs to the seed owner (id 2) inherits that ownership
--    first. No-op on a DB that was reseeded fresh after slice 3.
UPDATE arenas
SET owner_id = 2
WHERE owner_id <> 2
  AND EXISTS (
    SELECT 1
    FROM arenas dup
    WHERE dup.id > arenas.id
      AND lower(dup.name) = lower(arenas.name)
      AND lower(dup.city) = lower(arenas.city)
      AND dup.owner_id = 2
  );

DELETE FROM arenas
WHERE id IN (
    SELECT a.id
    FROM arenas a
    JOIN arenas b
      ON lower(a.name) = lower(b.name)
     AND lower(a.city) = lower(b.city)
     AND a.id > b.id
);

-- 2. Make duplicates impossible from now on: a unique index on
--    (lower(name), lower(city)). With it in place the seed
--    INSERTs' bare ON CONFLICT DO NOTHING finally has something
--    to conflict with, so reseeding is a no-op. Postgres
--    expression-index syntax — data.sql only ever runs against
--    Postgres (H2 tests set spring.sql.init.mode=never).
--    Deliberately NOT a JPA @Table(uniqueConstraints=...):
--    defer-datasource-initialization=true means Hibernate DDL
--    (ddl-auto: update) runs BEFORE this file, so an entity
--    constraint would be attempted against a table that still
--    contains duplicates and could fail startup before the
--    dedupe above ever runs; it would also be case-sensitive
--    (name, city), not the lower() semantics the seeds need.
--    On a fresh DB this index is created before the first seed
--    INSERT, so fresh installs are covered too. Side effect, by
--    design: the owner API can no longer create two arenas with
--    the same name in the same city (409 — see
--    GlobalExceptionHandler's DataIntegrityViolation handler).
CREATE UNIQUE INDEX IF NOT EXISTS arenas_name_city_unique_idx
    ON arenas (lower(name), lower(city));

-- Seed ownership (slice 3 fix): ALL seeded arenas belong to the
-- owner account (auth-service seed id 2, owner@arena.com), not the
-- player (id 1). Before this fix 25 of 26 arenas were owner_id=1,
-- so the owner dashboard showed almost nothing.
-- (Superseded 2026-12-15: the dedupe block at the top of this
-- file now merges seed ownership into the kept row and deletes
-- the duplicates on startup, so an already-seeded local DB picks
-- this up WITHOUT `docker compose down -v`.)

INSERT INTO
    arenas (
        name,
        address,
        city,
        latitude,
        longitude,
        sport,
        open_time,
        close_time,
        price_per_hour,
        owner_id
    )
VALUES (
        'Champions Turf',
        'Lanka, Varanasi',
        'Varanasi',
        25.3176,
        82.9739,
        'FOOTBALL',
        '06:00',
        '22:00',
        500.0,
        2
    ) ON CONFLICT DO NOTHING;

INSERT INTO
    arenas (
        name,
        address,
        city,
        latitude,
        longitude,
        sport,
        open_time,
        close_time,
        price_per_hour,
        owner_id
    )
VALUES (
        'City Badminton Hall',
        'Sigra, Varanasi',
        'Varanasi',
        25.3200,
        82.9800,
        'BADMINTON',
        '07:00',
        '21:00',
        300.0,
        2
    ) ON CONFLICT DO NOTHING;

INSERT INTO
    arenas (
        name,
        address,
        city,
        latitude,
        longitude,
        sport,
        open_time,
        close_time,
        price_per_hour,
        owner_id
    )
VALUES (
        'Sports Arena Mumbai',
        'Andheri, Mumbai',
        'Mumbai',
        19.1136,
        72.8697,
        'BOTH',
        '05:00',
        '23:00',
        800.0,
        2
    ) ON CONFLICT DO NOTHING;-- Generated by tools/turf-importer/import_turfs.py from turfs-draft.csv
-- 23 valid row(s). Append to arena-service/src/main/resources/data.sql
-- (or run against the arena DB) -- then restart arena-service.

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Athletes Sports Arena', 'Nirala Nagar Lucknow Uttar Pradesh', 'Lucknow', 26.87765917, 80.93367515, 'FOOTBALL', '06:00', '23:59', 1400.0, 2, '+917985079328', 'artificial turf', '6-a-side; box cricket', NULL, NULL, NULL) ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Glory Multisports Turf', 'Takrohi Rd, Indira Nagar, Lucknow, Uttar Pradesh 226015', 'Lucknow', 26.90417, 81.01931, 'FOOTBALL', '06:00', '23:59', 900.0, 2, NULL, 'artificial turf', '6-a-side; box cricket') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Force Playing Fields', 'Gokhale Path, Model Colony, Shivajinagar, Pune', 'Pune', 18.53264339, 73.83618528, 'FOOTBALL', '06:00', '23:30', 1300.0, 2, '+919152000902', 'artificial turf', '5-a-side; 6-a-side; 8-a-side; box cricket; floodlights', 4.71, 78, 'images/turfs/force-playing-fields.jpg') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Turf Up - Kharadi', 'Ubale Nagar, Kharadi, Pune (behind Podar International School, near EON IT Park)', 'Pune', 18.56086348, 73.96043609, 'FOOTBALL', '00:00', '23:59', 1000.0, 2, '+917066999666', 'artificial turf', 'box cricket', NULL, NULL, NULL) ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Impetus Sporting', 'Datta Mandir Road, Wakad, Pune', 'Pune', 18.60323, 73.76471, 'FOOTBALL', '06:00', '23:00', 1000.0, 2, '+918788653984', 'artificial turf', '8-a-side; box cricket', NULL, NULL, 'images/turfs/impetus-sporting.jpg') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Whitefield United Sports Arena', 'Alpine Eco Rd, Doddanekkundi, Bengaluru, Karnataka 560037', 'Bangalore', 12.97183, 77.70087, 'FOOTBALL', '00:00', '23:59', 1450.0, 2, '+919364009290', 'artificial turf', '5-a-side; 7-a-side; 9-a-side', NULL, NULL, 'images/turfs/whitefield-united-sports-arena.jpg') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Sportonix Sports Arena', 'Opp. Bharath petrol bunk, ITPL Main Road, Channasandra, Whitefield, Bengaluru, Karnataka 560067', 'Bangalore', 12.98317278, 77.774433, 'FOOTBALL', '06:00', '22:00', 1200.0, 2, '+916364307888', 'artificial turf', '5-a-side; 7-a-side; box cricket', NULL, NULL, NULL) ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Sportfit', 'Immadihalli Main Rd, Hagadur, Whitefield, Bengaluru, Karnataka 560066', 'Bangalore', 12.96788, 77.75714, 'FOOTBALL', '05:00', '22:30', 1600.0, 2, NULL, 'artificial turf', '7-a-side; box cricket') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Victory Vault Turf', 'Plot 49, Gangotri Vihar, Phase-2, Khargapur, Gomti Nagar Extension, Lucknow, Uttar Pradesh 226028', 'Lucknow', 26.84014, 81.03064, 'FOOTBALL', '00:00', '23:59', 850.0, 2, '+917905187251', 'artificial turf', '6-a-side; box cricket; floodlights; parking; washroom; changing room; cafeteria') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('PrimePlay', '4/337, behind DPS School, Sector 4, Gomti Nagar, Lucknow, Uttar Pradesh 226010', 'Lucknow', 26.83296, 81.00858, 'FOOTBALL', '00:00', '23:59', 800.0, 2, '+918447515233', 'artificial turf', '6-a-side; box cricket; parking; washroom; drinking water') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('NXT Gen Arena', 'Jankipuram Garden Rd, near Sahara Estates, Gaurabagh, Lucknow, Uttar Pradesh 226021', 'Lucknow', 26.92275999, 80.95863718, 'FOOTBALL', '05:00', '23:59', 700.0, 2, '+919235222552', 'artificial turf', '6-a-side; box cricket; floodlights; parking; washroom; changing room') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Infinity Arena by Mr. Ten', 'V288+WMQ, Vikrant Khand-1, Vikrant Khand, Gomti Nagar, Lucknow, Uttar Pradesh 226010', 'Lucknow', 26.86743994, 81.0166861, 'FOOTBALL', '00:00', '23:59', 1200.0, 2, '+918268149625', 'artificial turf', '5-a-side; 6-a-side; box cricket; parking; washroom; drinking water; cafeteria') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Forza Football', 'Sun Satellite Block-A, Sun City, Anand Nagar, Pune 411051', 'Pune', 18.47428903, 73.81009464, 'FOOTBALL', '06:00', '22:30', 450.0, 2, '+919881066133', 'artificial turf', '6-a-side; 8-a-side; 9-a-side; floodlights; parking; washroom; changing room; cafeteria', 4.85, 67, 'images/turfs/forza-football.jpg') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Phoenix Arena', 'S.No. 55/2E/1/2+3, Opp. Metro Greens Society, Tilekar Nagar Road, Kondhwa Budruk, Pune 411048', 'Pune', 18.44972631, 73.88597053, 'FOOTBALL', '06:00', '23:00', 600.0, 2, '+918080648737', 'artificial turf', '6-a-side; 7-a-side; box cricket; floodlights; parking; changing room') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Kurukshetra Multi Sports Arena', 'NH48, Pune highway, near Saffron Car Ladh Hotel, Jijai Nagar, Kothrud, Pune, Maharashtra 411058', 'Pune', 18.50246884, 73.79177951, 'FOOTBALL', '00:00', '23:59', 500.0, 2, '+919623251659', 'artificial turf', 'box cricket; parking; washroom') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Arena 55', 'Datta Nagar Rd, Ambegaon Budruk, Pune, Maharashtra 411046', 'Pune', 18.44700026, 73.83768699, 'FOOTBALL', '00:00', '23:59', 600.0, 2, '+918459829151', 'artificial turf', 'box cricket; floodlights; parking; washroom') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Arya Sports Complex', 'Kalubai Nagar, Wagholi, Pune, Maharashtra 412207', 'Pune', 18.57776568, 73.98596366, 'FOOTBALL', '00:00', '23:59', 600.0, 2, '+919881478884', 'artificial turf', 'football; futsal; box cricket; badminton; pickleball; floodlights; parking; washroom; drinking water') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Tackle Jayanagar', 'No 183, Siddapura Rd, 1st Block, Lalbagh, Hombegowda Nagara, Bengaluru, Karnataka 560011', 'Bangalore', 12.94651, 77.59202, 'FOOTBALL', '06:00', '22:00', 1200.0, 2, NULL, 'artificial turf', '5-a-side; 7-a-side; box cricket; parking; washroom; shower') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Playon Sports Arena', '#31/1, Krishnareddy Layout, 2nd Cross, behind Suraksha Motors, Phase II, Electronic City, Konappana Agrahara, Bengaluru, Karnataka 560100', 'Bangalore', 12.85169, 77.67008, 'FOOTBALL', '05:00', '23:00', 800.0, 2, '+918197335007', 'artificial turf', '5-a-side; floodlights; parking; washroom', NULL, NULL, 'images/turfs/playon-sports-arena.jpg') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Bangalore Football Turf', 'Royal Towers, Hennur Ring Road, 36/2, Road Junction, Meganahalli, Kalyan Nagar, Bengaluru, Karnataka 560043', 'Bangalore', 13.02778, 77.6328, 'FOOTBALL', '05:30', '23:00', 1400.0, 2, '+919739136908', 'artificial turf', '6-a-side; 9-a-side; box cricket; floodlights; parking; changing room') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Home Turf', '102/1, Kenchena Halli Rd, Durga Parameshwari Layout, Pattanagere, Rajarajeshwari Nagar, Bengaluru, Karnataka 560098', 'Bangalore', 12.91207, 77.51361, 'FOOTBALL', '16:00', '22:00', 600.0, 2, '+918147036898', 'artificial turf', '6-a-side; box cricket; parking; washroom; changing room; shower') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Dribble Den', 'No 34/2, Hobli, near Janhavi Meadows Apartment, Yelenahalli, Begur, Bengaluru, Karnataka 560114', 'Bangalore', 12.85989, 77.60861, 'FOOTBALL', '05:00', '23:30', 1300.0, 2, '+918951812666', 'artificial turf', '5-a-side; 7-a-side; box cricket; indoor; floodlights; parking') ON CONFLICT DO NOTHING;

INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities)
VALUES ('Legacy Sports Turf', 'Main Rd, Konappana Agrahara, Electronic City, Doddanagamangala Village, Bengaluru, Karnataka 560100', 'Bangalore', 12.8645889, 77.6684889, 'FOOTBALL', '00:00', '23:59', 1600.0, 2, '+918317354479', 'artificial turf', '5-a-side; 7-a-side; box cricket; floodlights') ON CONFLICT DO NOTHING;


-- §13 D (Trust & polish): backfill of the enrichment values above.
-- The INSERTs only fire on a fresh database; these UPDATEs are what
-- deliver the values to a database seeded earlier (they are idempotent
-- and match by venue name). Phone conflicts from the enrichment file
-- (Infinity Arena, Forza Football) are deliberately NOT overwritten.
UPDATE arenas SET phone = '+917985079328' WHERE name = 'Athletes Sports Arena';
UPDATE arenas SET phone = '+919152000902', rating = 4.71, review_count = 78, photo_url = 'images/turfs/force-playing-fields.jpg' WHERE name = 'Force Playing Fields';
UPDATE arenas SET phone = '+917066999666' WHERE name = 'Turf Up - Kharadi';
UPDATE arenas SET phone = '+918788653984', photo_url = 'images/turfs/impetus-sporting.jpg' WHERE name = 'Impetus Sporting';
UPDATE arenas SET phone = '+919364009290', photo_url = 'images/turfs/whitefield-united-sports-arena.jpg' WHERE name = 'Whitefield United Sports Arena';
UPDATE arenas SET phone = '+916364307888' WHERE name = 'Sportonix Sports Arena';
UPDATE arenas SET rating = 4.85, review_count = 67, photo_url = 'images/turfs/forza-football.jpg' WHERE name = 'Forza Football';
UPDATE arenas SET photo_url = 'images/turfs/playon-sports-arena.jpg' WHERE name = 'Playon Sports Arena';

-- Badminton venues (2026-12-15): real courts in Lucknow/Pune/Bangalore
-- from Places records (name/address/coords/phone/hours/rating where
-- returned). Badminton filter was empty for these cities before.
-- price_per_hour 400 is an UNVERIFIED placeholder (no venue price was
-- returned by research; column is NOT NULL) — owner can edit in
-- dashboard. Ratings only where a tool returned them; NULL otherwise.
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Babu Banarasi Das UP Badminton Academy', 'Lohia Park Rd, Lucknow 226010', 'Lucknow', 26.85323102, 80.98005561, 'BADMINTON', '16:00', '20:00', 400.0, 2, '+915222302484', 'indoor court', 'badminton; indoor', 4.10, 308, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('MJ Badminton Academy', 'Kanchana Bihari Marg, Lucknow 226022', 'Lucknow', 26.9145282, 80.97504891, 'BADMINTON', '06:00', '22:00', 400.0, 2, '+917268855617', 'indoor court', 'badminton; indoor', NULL, NULL, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('C. L Verma Badminton Court', 'SSC Badminton Court 16, Lucknow 226012', 'Lucknow', 26.7955532, 80.90485882, 'BADMINTON', '05:00', '22:00', 400.0, 2, '+918172911113', 'indoor court', 'badminton; indoor', NULL, NULL, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Laxmi Krida Mandir Badminton Hall', 'Chintamani DSK Complex, Pune 411030', 'Pune', 18.51682469, 73.85268009, 'BADMINTON', '06:00', '22:00', 400.0, 2, '+918766920171', 'indoor court', 'badminton; indoor', NULL, NULL, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('SSBA - Sumit Sadamate Badminton Academy', 'Pune 411006', 'Pune', 18.55518431, 73.87762526, 'BADMINTON', '05:00', '23:00', 400.0, 2, '+919579957977', 'indoor court', 'badminton; indoor', NULL, NULL, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Modern Complex Badminton Halls', 'Pune, Maharashtra', 'Pune', 18.52556546, 73.84801299, 'BADMINTON', '06:00', '23:00', 400.0, 2, NULL, 'indoor court', 'badminton; indoor', NULL, NULL, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Karnataka Badminton Association', '4 Jasma Bhavan Road, Millers Tank Bund Rd, Bengaluru 560001', 'Bangalore', 12.98953452, 77.59689772, 'BADMINTON', '06:00', '23:00', 400.0, 2, '+918042788888', 'indoor court', 'badminton; indoor', 4.75, 67, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('Feather Touch Sports Arena', '22/1A, 24th Main Rd, Bengaluru 560078', 'Bangalore', 12.89639967, 77.58543201, 'BADMINTON', '05:30', '23:30', 400.0, 2, '+917619573402', 'indoor court', 'badminton; indoor', 4.09, 57, NULL) ON CONFLICT DO NOTHING;
INSERT INTO arenas (name, address, city, latitude, longitude, sport, open_time, close_time, price_per_hour, owner_id, phone, surface, facilities, rating, review_count, photo_url)
VALUES ('White Feather Sports Arena', 'No.11, 12, Block 3, 128, Ullal Main Rd, Bengaluru 560110', 'Bangalore', 12.94958068, 77.48487545, 'BADMINTON', '05:30', '22:30', 400.0, 2, '+919663311921', 'indoor court', 'badminton; indoor', NULL, NULL, NULL) ON CONFLICT DO NOTHING;

-- Rating/review-count backfill (2026-12-15 research: Places details
-- where available, otherwise web snippets stating Google rating via
-- TapTurf; Glory Multisports Turf left NULL — sources conflicted.
-- Bangalore Football Turf uses Places 4.79/42; web said 4.4/2133.
-- Photos: research returned only signed/expiring CDN URLs, so no new
-- photo_url hotlinks were added; existing local photos stay.)
UPDATE arenas SET rating = 4.7, review_count = 93 WHERE name = 'Athletes Sports Arena';
UPDATE arenas SET rating = 3.8, review_count = 1915 WHERE name = 'Turf Up - Kharadi';
UPDATE arenas SET rating = 4.5, review_count = 772 WHERE name = 'Impetus Sporting';
UPDATE arenas SET rating = 4.2, review_count = 278 WHERE name = 'Whitefield United Sports Arena';
UPDATE arenas SET rating = 4.7, review_count = 710 WHERE name = 'Sportonix Sports Arena';
UPDATE arenas SET rating = 4.3, review_count = 199 WHERE name = 'Sportfit';
UPDATE arenas SET rating = 5.0, review_count = 67 WHERE name = 'Victory Vault Turf';
UPDATE arenas SET rating = 5.0, review_count = 58 WHERE name = 'PrimePlay';
UPDATE arenas SET rating = 4.5, review_count = 65 WHERE name = 'NXT Gen Arena';
UPDATE arenas SET rating = 4.5, review_count = 136 WHERE name = 'Infinity Arena by Mr. Ten';
UPDATE arenas SET rating = 4.6, review_count = 211 WHERE name = 'Phoenix Arena';
UPDATE arenas SET rating = 4.5, review_count = 96 WHERE name = 'Kurukshetra Multi Sports Arena';
UPDATE arenas SET rating = 4.3, review_count = 138 WHERE name = 'Arena 55';
UPDATE arenas SET rating = 4.2, review_count = 143 WHERE name = 'Arya Sports Complex';
UPDATE arenas SET rating = 4.1, review_count = 570 WHERE name = 'Tackle Jayanagar';
UPDATE arenas SET rating = 3.8, review_count = 797 WHERE name = 'Playon Sports Arena';
UPDATE arenas SET rating = 4.79, review_count = 42 WHERE name = 'Bangalore Football Turf';
UPDATE arenas SET rating = 3.3, review_count = 41 WHERE name = 'Home Turf';
UPDATE arenas SET rating = 5.0, review_count = 22 WHERE name = 'Dribble Den';
UPDATE arenas SET rating = 4.8, review_count = 118 WHERE name = 'Legacy Sports Turf';

-- Cover pictures (2026-12-15): only 5 venues have a real local
-- photo; research found no stable, licence-clear real photo URLs
-- for the rest (signed/expiring CDN links only). So every venue
-- without a real photo gets a DESIGNED GENERIC cover by sport
-- (illustrations in frontend/images/turfs/generic-*.jpg, clearly
-- not claiming to be that venue) instead of an empty card.
-- Real photos are never overwritten: WHERE photo_url IS NULL.
UPDATE arenas SET photo_url = 'images/turfs/generic-badminton-court.jpg'
WHERE photo_url IS NULL AND sport = 'BADMINTON';
UPDATE arenas SET photo_url = 'images/turfs/generic-football-night.jpg'
WHERE photo_url IS NULL AND sport IN ('FOOTBALL', 'BOTH') AND id % 2 = 0;
UPDATE arenas SET photo_url = 'images/turfs/generic-football-day.jpg'
WHERE photo_url IS NULL AND sport IN ('FOOTBALL', 'BOTH') AND id % 2 = 1;
