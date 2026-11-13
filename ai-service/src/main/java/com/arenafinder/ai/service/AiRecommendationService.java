package com.arenafinder.ai.service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import com.arenafinder.ai.service.BookingClient.BookedSlot;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The AI logic for Arena Finder, extracted from the controller.
 *
 * Two jobs:
 *
 * 1. RECOMMEND (as before): parse a message into a structured intent
 *    (sport, city, max price), ask the Arena Service (REST, never its
 *    database) for real arenas, and answer via Groq when configured
 *    or via the local engine otherwise.
 *
 * 2. BOOK (CHANGES.md §13): a message that asks to book — "book me
 *    the cheapest football turf in Lucknow this Saturday 6-8pm" —
 *    is handled DETERMINISTICALLY, never by the LLM: parse the date
 *    and time, find matching real arenas, check REAL slot
 *    availability through the Booking Service
 *    (GET /bookings/availability), pick the cheapest free slot (or
 *    the named arena), and — only when the user is logged in —
 *    create the booking (POST /bookings). The user id always comes
 *    from the gateway-verified JWT (AiController passes the
 *    X-User-Id header the gateway set); a client-supplied user id
 *    is never trusted. Logged-out users get a plain "you're not
 *    logged in" reply with what WOULD be booked, never a fake
 *    confirmation. The local engine does all of this too — no Groq
 *    key is needed to book — and a local-engine reply is never
 *    labelled as Groq (fallback=true).
 *
 * 3. REMEMBER (CHANGES.md §13 B): the last search intent
 *    (sport/city/max price/group size) and the last recommended
 *    arena list are kept per user, so follow-ups work — "cheaper
 *    ones?", "what about Pune?", "any badminton there?". Memory
 *    is keyed by the user id the gateway derived from the verified
 *    JWT, never by anything the client sends, so one user's
 *    context can never leak into another user's chat. Logged-out
 *    callers never reach this service at all (the gateway 401s
 *    /ai/** without a token), so there is no anonymous session
 *    to keep or to leak. Memory is in-memory only: a restart
 *    forgets it, and a bare follow-up with no memory says so
 *    plainly instead of guessing.
 *
 * 4. GROUP SIZE (§13 B): "for 10 people" / "we are 8" / "group
 *    of 12" ranks arenas by the "<n>-a-side" formats in their
 *    real facilities (11-a-side over 6-a-side for 10 people).
 *    An arena with no format info says so instead of guessing
 *    a capacity — a capacity number is never invented.
 *
 * 5. SAME AS LAST TIME (§13 B): "same as last time" looks up
 *    the user's most recent booking through the existing
 *    GET /bookings/my and recommends that arena (or similar
 *    arenas in the same city/sport if it is gone), with its
 *    real price and hours. Logged out, or with no past booking,
 *    the reply says so plainly.
 *
 * Nothing in any reply invents arena names, prices, timings, or
 * bookings. On any failure the reply says so plainly and offers the
 * next step (nearest free slot, or the detail page's "Book a slot"
 * button) instead of claiming a booking happened.
 */
@Service
@Slf4j
public class AiRecommendationService {

    private static final Pattern MAX_PRICE_PATTERN =
            Pattern.compile("(?:under|below|less than|max(?:imum)?)\\s*(?:rs\\.?|inr)?\\s*(\\d+)");

    // Group size: "for 10 people", "we are 8", "group of 12",
    // "10 of us", "8 players". The number must come with a
    // people-word, so "under 600" or "6-8pm" never parse as a
    // group size. 1–50 only — anything bigger is not a group.
    private static final Pattern GROUP_OF_PATTERN =
            Pattern.compile("\\b(?:group|team)\\s+of\\s+(\\d+)\\b");
    private static final Pattern FOR_N_PEOPLE_PATTERN =
            Pattern.compile("\\bfor\\s+(\\d+)\\s+(?:people|players|friends)\\b");
    private static final Pattern WE_ARE_N_PATTERN =
            Pattern.compile("\\bwe\\s+are\\s+(\\d+)\\b");
    private static final Pattern N_OF_US_PATTERN =
            Pattern.compile("\\b(\\d+)\\s+of\\s+us\\b");
    private static final Pattern N_PLAYERS_PATTERN =
            Pattern.compile("\\b(\\d+)\\s+players?\\b");

    /** "<n>-a-side" formats in a facilities string ("6-a-side; box cricket"). */
    private static final Pattern FORMAT_PATTERN =
            Pattern.compile("(\\d+)\\s*-a-side");

    // A bare follow-up with no previous search behind it: "cheaper
    // ones?", "what about ...?", "any ... there?", "same as ...".
    // Only used when the message parses to NO intent at all and
    // there is no memory — then the reply says so plainly.
    private static final Pattern BARE_FOLLOW_UP_PATTERN = Pattern.compile(
            "\\b(cheaper|what about|there\\b|same as|any more|other ones|else|again)\\b");

    // "Same as last time": the user wants their most recent booking
    // looked up. "my usual" covers "book my usual turf".
    private static final Pattern SAME_AS_LAST_TIME_PATTERN = Pattern.compile(
            "\\b(same as last time|same as before|like last time|my usual|my last booking)\\b");

    // --- Booking-intent parsing -------------------------------------

    private static final Pattern ISO_DATE_PATTERN =
            Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");
    private static final Pattern DAY_MONTH_PATTERN =
            Pattern.compile("\\b(\\d{1,2})\\s+(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\b");
    private static final Pattern MONTH_DAY_PATTERN =
            Pattern.compile("\\b(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\s+(\\d{1,2})\\b");
    private static final Pattern THIS_NEXT_WEEKDAY_PATTERN = Pattern.compile(
            "\\b(this|next)\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b");
    private static final Pattern WEEKDAY_PATTERN = Pattern.compile(
            "\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b");

    /** Range with a meridiem on the second time ("6-8pm") or the first ("6pm-8"). */
    private static final Pattern RANGE_PM_SECOND =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\s*(?:-|–|—|to)\\s*(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b");
    private static final Pattern RANGE_PM_FIRST =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\s*(?:-|–|—|to)\\s*(\\d{1,2})(?::(\\d{2}))?\\b");
    /** Bare range, no meridiem at all ("6-8") — read as pm, the usual turf-booking hour. */
    private static final Pattern RANGE_BARE =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(?:-|–|—)\\s*(\\d{1,2})(?::(\\d{2}))?\\b");
    private static final Pattern SINGLE_MERIDIEM =
            Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b");
    private static final Pattern SINGLE_24H =
            Pattern.compile("\\b(\\d{1,2}):(\\d{2})\\b");

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final WebClient groqClient;
    private final WebClient arenaClient;
    private final BookingClient bookingClient;
    private final String groqApiKey;
    private final String groqModel;

    // Chat memory, keyed by "user:<id from the verified JWT>".
    // In-memory only (a restart forgets it), bounded (see
    // remember()), and never keyed by anything the client sends —
    // a caller cannot ask for another user's context. Logged-out
    // callers never reach this service (the gateway 401s /ai/**
    // without a token), so no anonymous entries are ever stored.
    private final ConcurrentHashMap<String, ChatMemory> sessions = new ConcurrentHashMap<>();

    public AiRecommendationService(
            WebClient.Builder webClientBuilder,
            @Value("${GROQ_API_KEY:}") String groqApiKey,
            @Value("${groq.model:openai/gpt-oss-20b}") String groqModel,
            @Value("${arena-service.url:http://localhost:8082}") String arenaServiceUrl,
            BookingClient bookingClient) {
        this.groqClient = webClientBuilder.baseUrl("https://api.groq.com/openai/v1").build();
        this.arenaClient = webClientBuilder.baseUrl(arenaServiceUrl).build();
        this.bookingClient = bookingClient;
        this.groqApiKey = groqApiKey;
        this.groqModel = groqModel;
    }

    /** A structured reading of a free-text message. Pure function — unit-testable. */
    public static SearchIntent parseIntent(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        String sport = null;
        // Box cricket is played on the football turf: the turf is
        // the bookable unit, so "cricket" / "box cricket" maps to
        // FOOTBALL and box cricket stays a facilities tag (§13 B).
        // It is NOT a sport of its own — the backend has no CRICKET
        // enum value, and offering one would 500 (see CHANGES.md §1.5).
        if (msg.contains("football") || msg.contains("soccer") || msg.contains("turf")
                || msg.contains("cricket")) {
            sport = "FOOTBALL";
        } else if (msg.contains("badminton") || msg.contains("court") || msg.contains("shuttle")) {
            sport = "BADMINTON";
        }
        String city = null;
        if (msg.contains("varanasi")) {
            city = "Varanasi";
        } else if (msg.contains("mumbai") || msg.contains("andheri")) {
            city = "Mumbai";
        } else if (msg.contains("lucknow")) {
            city = "Lucknow";
        } else if (msg.contains("pune")) {
            city = "Pune";
        } else if (msg.contains("bangalore") || msg.contains("bengaluru")) {
            city = "Bangalore";
        }
        Double maxPrice = null;
        Matcher matcher = MAX_PRICE_PATTERN.matcher(msg);
        if (matcher.find()) {
            try {
                maxPrice = Double.parseDouble(matcher.group(1));
            } catch (NumberFormatException ignored) {
                // keep maxPrice null — a price we cannot parse is ignored, not fatal
            }
        }
        return new SearchIntent(sport, city, maxPrice, parseGroupSize(msg));
    }

    /** "for 10 people" / "we are 8" / "group of 12" / "10 of us" / "8 players". Null when none. */
    static Integer parseGroupSize(String msg) {
        for (Pattern p : List.of(GROUP_OF_PATTERN, FOR_N_PEOPLE_PATTERN,
                WE_ARE_N_PATTERN, N_OF_US_PATTERN, N_PLAYERS_PATTERN)) {
            Matcher m = p.matcher(msg);
            if (m.find()) {
                try {
                    int n = Integer.parseInt(m.group(1));
                    if (n >= 1 && n <= 50) {
                        return n;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through to the next pattern
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Group size — ranking by the real "<n>-a-side" formats in an
    // arena's facilities. Pure functions — unit-testable.
    // ------------------------------------------------------------------

    /** The distinct formats an arena lists, smallest first ("6-a-side; 11-a-side" → [6, 11]). */
    static List<Integer> parseFormats(String facilities) {
        if (facilities == null || facilities.isBlank()) {
            return List.of();
        }
        return FORMAT_PATTERN.matcher(facilities.toLowerCase()).results()
                .map(m -> Integer.parseInt(m.group(1)))
                .distinct()
                .sorted()
                .toList();
    }

    /** Smallest listed format that fits the group, or null when none does. */
    static Integer bestFormatForGroup(List<Integer> formats, int groupSize) {
        return formats.stream()
                .filter(f -> f >= groupSize)
                .min(Integer::compareTo)
                .orElse(null);
    }

    /**
     * Ranks arenas for a group: first the ones with a listed format
     * big enough (smallest sufficient format first, then cheapest),
     * then the ones with NO format info at all (cheapest first —
     * they might fit, we just do not know), last the ones whose
     * formats are all too small (cheapest first). No arena is ever
     * dropped — a too-small or unknown arena is still listed, with
     * the group-size note in the reply saying exactly why it ranks
     * where it does. Null group size keeps the input order.
     */
    static List<ArenaSummary> rankForGroup(List<ArenaSummary> arenas, Integer groupSize) {
        if (groupSize == null || arenas == null) {
            return arenas == null ? List.of() : arenas;
        }
        Comparator<ArenaSummary> byPrice = Comparator.comparingDouble(ArenaSummary::pricePerHour);
        List<ArenaSummary> fits = new ArrayList<>();
        List<ArenaSummary> unknown = new ArrayList<>();
        List<ArenaSummary> tooSmall = new ArrayList<>();
        for (ArenaSummary arena : arenas) {
            List<Integer> formats = parseFormats(arena.facilities());
            if (formats.isEmpty()) {
                unknown.add(arena);
            } else if (bestFormatForGroup(formats, groupSize) != null) {
                fits.add(arena);
            } else {
                tooSmall.add(arena);
            }
        }
        fits.sort(Comparator.comparing(
                (ArenaSummary a) -> bestFormatForGroup(parseFormats(a.facilities()), groupSize))
                .thenComparing(byPrice));
        unknown.sort(byPrice);
        tooSmall.sort(byPrice);
        List<ArenaSummary> ranked = new ArrayList<>(fits);
        ranked.addAll(unknown);
        ranked.addAll(tooSmall);
        return ranked;
    }

    /**
     * The honest group-size line for the reply. Names the format
     * that was picked and why; when no arena lists a format, or
     * none lists one big enough, it says exactly that instead of
     * guessing a capacity. Null when no group size was given.
     */
    static String groupSizeNote(SearchIntent intent, List<ArenaSummary> arenas) {
        if (intent.groupSize() == null) {
            return null;
        }
        int n = intent.groupSize();
        Integer best = null;
        String bestArena = null;
        int biggest = 0;
        String biggestArena = null;
        boolean anyFormat = false;
        for (ArenaSummary arena : arenas) {
            List<Integer> formats = parseFormats(arena.facilities());
            if (formats.isEmpty()) {
                continue;
            }
            anyFormat = true;
            Integer fit = bestFormatForGroup(formats, n);
            if (fit != null && (best == null || fit < best)) {
                best = fit;
                bestArena = arena.name();
            }
            int max = formats.get(formats.size() - 1);
            if (max > biggest) {
                biggest = max;
                biggestArena = arena.name();
            }
        }
        if (best != null) {
            return "For " + n + " people I put the " + best + "-a-side turfs first — "
                    + bestArena + " lists " + best + "-a-side, which fits " + n + " players.";
        }
        if (!anyFormat) {
            return "None of these arenas list a format (like 6-a-side or 11-a-side), so I can't "
                    + "tell which one fits " + n + " people — I sorted by price instead.";
        }
        return "None of these list a format big enough for " + n + " people — the biggest I found "
                + "is " + biggest + "-a-side at " + biggestArena + " — so I listed them by price.";
    }

    // ------------------------------------------------------------------
    // Booking intents — date / time / arena-name parsing (all pure).
    // Dates are ALWAYS resolved against the `today` passed in, never
    // hardcoded: "this Saturday" on Thu 2026-11-12 is Sat 2026-11-14.
    // ------------------------------------------------------------------

    /**
     * Parses a booking request. {@code isBooking} is true when the
     * message asks to book/reserve. A missing date or time is NOT
     * guessed — the caller asks one clarifying question instead.
     * A date in the past (e.g. "this Monday" said on a Thursday) is
     * returned as-is so the caller can flag it, not silently moved.
     */
    public static BookingIntent parseBookingIntent(String message, LocalDate today) {
        String msg = message == null ? "" : message.toLowerCase();
        boolean isBooking = msg.contains("book") || msg.contains("reserve");
        SearchIntent search = parseIntent(message);
        LocalDate date = parseDate(msg, today);
        TimeParse time = parseTime(msg);
        // "tonight" means today evening, even with no other date words.
        if (date == null && "evening".equals(time.word()) && msg.contains("tonight")) {
            date = today;
        }
        String namedArena = isBooking ? extractArenaName(msg) : null;
        return new BookingIntent(search, isBooking, date,
                time.start(), time.end(), time.word(), namedArena, time.invalid());
    }

    /** Relative dates, weekday names, ISO and "14 November" dates. Null when none is given. */
    static LocalDate parseDate(String msg, LocalDate today) {
        Matcher iso = ISO_DATE_PATTERN.matcher(msg);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)),
                        Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            } catch (Exception ignored) {
                return null;
            }
        }
        Matcher dm = DAY_MONTH_PATTERN.matcher(msg);
        if (dm.find()) {
            try {
                return LocalDate.of(today.getYear(), monthNumber(dm.group(2)),
                        Integer.parseInt(dm.group(1)));
            } catch (Exception ignored) {
                return null;
            }
        }
        Matcher md = MONTH_DAY_PATTERN.matcher(msg);
        if (md.find()) {
            try {
                return LocalDate.of(today.getYear(), monthNumber(md.group(1)),
                        Integer.parseInt(md.group(2)));
            } catch (Exception ignored) {
                return null;
            }
        }
        if (msg.contains("day after tomorrow")) {
            return today.plusDays(2);
        }
        if (msg.contains("tomorrow")) {
            return today.plusDays(1);
        }
        if (msg.contains("yesterday")) {
            return today.minusDays(1);
        }
        if (msg.contains("today")) {
            return today;
        }
        Matcher thisNext = THIS_NEXT_WEEKDAY_PATTERN.matcher(msg);
        if (thisNext.find()) {
            // "this <day>" = that weekday in the CURRENT week
            // (Monday–Sunday), which may be in the past — the caller
            // flags past dates instead of moving them. "next <day>"
            // is the same weekday one week later.
            int target = weekdayNumber(thisNext.group(2));
            LocalDate thisWeek = today.minusDays(today.getDayOfWeek().getValue() - 1)
                    .plusDays(target - 1);
            return "next".equals(thisNext.group(1)) ? thisWeek.plusDays(7) : thisWeek;
        }
        Matcher bare = WEEKDAY_PATTERN.matcher(msg);
        if (bare.find()) {
            // Bare weekday = the next occurrence on or after today
            // (today itself when today is that weekday).
            int target = weekdayNumber(bare.group(1));
            int ahead = (target - today.getDayOfWeek().getValue() + 7) % 7;
            return today.plusDays(ahead);
        }
        return null;
    }

    private static int monthNumber(String name) {
        return switch (name) {
            case "january", "jan" -> 1;
            case "february", "feb" -> 2;
            case "march", "mar" -> 3;
            case "april", "apr" -> 4;
            case "may" -> 5;
            case "june", "jun" -> 6;
            case "july", "jul" -> 7;
            case "august", "aug" -> 8;
            case "september", "sep", "sept" -> 9;
            case "october", "oct" -> 10;
            case "november", "nov" -> 11;
            case "december", "dec" -> 12;
            default -> throw new IllegalArgumentException("Unknown month: " + name);
        };
    }

    private static int weekdayNumber(String name) {
        return switch (name) {
            case "monday", "mon" -> DayOfWeek.MONDAY.getValue();
            case "tuesday", "tue", "tues" -> DayOfWeek.TUESDAY.getValue();
            case "wednesday", "wed" -> DayOfWeek.WEDNESDAY.getValue();
            case "thursday", "thu", "thur", "thurs" -> DayOfWeek.THURSDAY.getValue();
            case "friday", "fri" -> DayOfWeek.FRIDAY.getValue();
            case "saturday", "sat" -> DayOfWeek.SATURDAY.getValue();
            case "sunday", "sun" -> DayOfWeek.SUNDAY.getValue();
            default -> throw new IllegalArgumentException("Unknown weekday: " + name);
        };
    }

    /**
     * Times: "6-8pm" → 18:00–20:00, "7pm" → 19:00–20:00 (1 hour),
     * "19:00" → 19:00–20:00, "6-8" → 18:00–20:00 (bare hours are
     * read as pm — turf bookings are overwhelmingly evening — and
     * the reply always prints the 24-hour time so the user can see
     * the assumption). "morning"/"afternoon"/"evening"/"tonight"
     * give a word slot, resolved per arena (morning = first slot
     * after opening). A bare hour with no meridiem ("tomorrow 7")
     * is NOT guessed — it parses as no time, so the caller asks.
     * End ≤ start, or a 1-hour slot that would cross midnight, is
     * invalid rather than silently fixed.
     */
    static TimeParse parseTime(String msg) {
        // An ISO date ("2026-11-15") contains "11-15", which looks
        // like a bare time range — strip dates before parsing times.
        String t = msg.replaceAll("\\d{4}-\\d{2}-\\d{2}", " ");
        Matcher range = RANGE_PM_SECOND.matcher(t);
        if (range.find()) {
            String mer1 = range.group(3) != null ? range.group(3) : range.group(6);
            return rangeResult(range.group(1), range.group(2), mer1,
                    range.group(4), range.group(5), range.group(6));
        }
        Matcher rangeFirst = RANGE_PM_FIRST.matcher(t);
        if (rangeFirst.find()) {
            return rangeResult(rangeFirst.group(1), rangeFirst.group(2), rangeFirst.group(3),
                    rangeFirst.group(4), rangeFirst.group(5), rangeFirst.group(3));
        }
        Matcher bare = RANGE_BARE.matcher(t);
        if (bare.find()) {
            // No meridiem: hours 1–11 are pm, 12–23 are 24-hour as-is.
            String mer1 = to24Hour(bare.group(1)) < 12 ? "pm" : null;
            String mer2 = to24Hour(bare.group(3)) < 12 ? "pm" : null;
            return rangeResult(bare.group(1), bare.group(2), mer1,
                    bare.group(3), bare.group(4), mer2);
        }
        Matcher single = SINGLE_MERIDIEM.matcher(t);
        if (single.find()) {
            LocalTime start = toTime(single.group(1), single.group(2), single.group(3));
            if (start == null) {
                return new TimeParse(null, null, null, true);
            }
            LocalTime end = start.plusHours(1);
            if (end.isBefore(start)) {
                // 23:00 + 1h would cross midnight — the booking API
                // cannot represent end "00:00" after start "23:00".
                return new TimeParse(null, null, null, true);
            }
            return new TimeParse(start, end, null, false);
        }
        Matcher single24 = SINGLE_24H.matcher(t);
        if (single24.find()) {
            LocalTime start = toTime(single24.group(1), single24.group(2), null);
            if (start == null) {
                return new TimeParse(null, null, null, true);
            }
            LocalTime end = start.plusHours(1);
            if (end.isBefore(start)) {
                return new TimeParse(null, null, null, true);
            }
            return new TimeParse(start, end, null, false);
        }
        if (msg.contains("morning")) {
            return new TimeParse(null, null, "morning", false);
        }
        if (msg.contains("afternoon")) {
            return new TimeParse(null, null, "afternoon", false);
        }
        if (msg.contains("evening") || msg.contains("tonight") || msg.contains("night")) {
            return new TimeParse(null, null, "evening", false);
        }
        return new TimeParse(null, null, null, false);
    }

    private static TimeParse rangeResult(String h1, String m1, String mer1,
            String h2, String m2, String mer2) {
        LocalTime start = toTime(h1, m1, mer1);
        LocalTime end = toTime(h2, m2, mer2);
        if (start == null || end == null || !end.isAfter(start)) {
            return new TimeParse(null, null, null, true);
        }
        return new TimeParse(start, end, null, false);
    }

    private static int to24Hour(String hour) {
        try {
            return Integer.parseInt(hour);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 12-hour clock with am/pm, or 24-hour when meridiem is null. Null on an impossible value. */
    private static LocalTime toTime(String hour, String minute, String meridiem) {
        int h = to24Hour(hour);
        int m = minute == null ? 0 : to24Hour(minute);
        if (h < 0 || m < 0 || m > 59) {
            return null;
        }
        if (meridiem != null) {
            if (h < 1 || h > 12) {
                return null;
            }
            h = "am".equals(meridiem) ? h % 12 : h % 12 + 12;
        } else if (h > 23) {
            return null;
        }
        return LocalTime.of(h, m);
    }

    /**
     * The arena name, if the user named one: everything left after
     * stripping the booking verb, date/time words, price, sport,
     * city and filler words. "book Athletes Turf tomorrow 7pm" →
     * "athletes"; "book me the cheapest football turf in Lucknow
     * this Saturday 6-8pm" → nothing (no name was given).
     */
    static String extractArenaName(String msg) {
        String s = msg;
        s = s.replaceAll("\\d{4}-\\d{2}-\\d{2}", " ");
        s = s.replaceAll("\\b\\d{1,2}\\s+(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\b", " ");
        s = s.replaceAll("\\b(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\s+\\d{1,2}\\b", " ");
        s = s.replaceAll("\\b(day after tomorrow|tomorrow|yesterday|today|tonight)\\b", " ");
        s = s.replaceAll("\\b(this|next)\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b", " ");
        s = s.replaceAll("\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?\\s*(?:-|–|—|to)\\s*\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}:\\d{2}\\b", " ");
        s = s.replaceAll("\\b(morning|afternoon|evening|night)\\b", " ");
        s = s.replaceAll("\\b(?:under|below|less than|max(?:imum)?)\\s*(?:rs\\.?|inr)?\\s*\\d+\\b", " ");
        s = s.replaceAll("\\b(book|booking|reserve|reservation|me|a|an|the|cheapest|best|nearest|closest|any|please|for|in|on|at|near|find|get|want|need|would|like|to|and|or|of|my|us|slot|slots|football|soccer|turf|turfs|badminton|court|courts|shuttle|cricket|box|ground|grounds|arena|arenas|venue|venues|sports|play|playing|per|hour|hrs?|inr|rs\\.?|this|next)\\b", " ");
        s = s.replaceAll("\\b(varanasi|mumbai|andheri|lucknow|pune|bangalore|bengaluru)\\b", " ");
        s = s.replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? null : s;
    }

    /** Arenas whose name matches the hint (whole hint, or any word of 4+ letters in it). */
    static List<ArenaSummary> matchArena(String hint, List<ArenaSummary> arenas) {
        String h = hint.toLowerCase().trim();
        List<ArenaSummary> out = new ArrayList<>();
        for (ArenaSummary arena : arenas) {
            String name = arena.name().toLowerCase();
            if (name.contains(h) || h.contains(name)) {
                out.add(arena);
                continue;
            }
            for (String token : h.split("\\s+")) {
                if (token.length() >= 4 && name.contains(token)) {
                    out.add(arena);
                    break;
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Availability — pure functions over real booked intervals.
    // ------------------------------------------------------------------

    static int toMinutes(LocalTime t) {
        return t.getHour() * 60 + t.getMinute();
    }

    /** True when [start, end) sits inside opening hours and overlaps no booked interval. */
    public static boolean isSlotFree(List<BookedSlot> booked, LocalTime start, LocalTime end,
            LocalTime open, LocalTime close) {
        if (start == null || end == null || !end.isAfter(start)) {
            return false;
        }
        if (start.isBefore(open) || end.isAfter(close)) {
            return false;
        }
        for (BookedSlot b : booked) {
            LocalTime bookedStart = LocalTime.parse(b.startTime(), TIME_FMT);
            LocalTime bookedEnd = LocalTime.parse(b.endTime(), TIME_FMT);
            if (bookedStart.isBefore(end) && bookedEnd.isAfter(start)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves "morning"/"afternoon"/"evening" against one arena's
     * real hours (1-hour slot): morning = first slot after opening,
     * afternoon = 12:00 (or opening, if later), evening = 18:00 (or
     * opening, if later). Null when even that 1 hour does not fit
     * before closing.
     */
    public static LocalTime[] resolveWordSlot(String word, ArenaSummary arena) {
        LocalTime open = LocalTime.parse(arena.openTime(), TIME_FMT);
        LocalTime close = LocalTime.parse(arena.closeTime(), TIME_FMT);
        LocalTime start = switch (word) {
            case "morning" -> open;
            case "afternoon" -> LocalTime.of(12, 0).isBefore(open) ? open : LocalTime.of(12, 0);
            default -> LocalTime.of(18, 0).isBefore(open) ? open : LocalTime.of(18, 0);
        };
        LocalTime end = start.plusHours(1);
        return end.isAfter(close) ? null : new LocalTime[]{start, end};
    }

    /**
     * Nearest free hour-aligned slot of the requested length on that
     * day, closest to the requested start. Ties prefer the later
     * slot (a user asking for the evening is better served by the
     * slot after the taken one than the one before it). Null when
     * the arena has no free slot of that length that day.
     */
    public static LocalTime findNearestFreeSlot(ArenaSummary arena, List<BookedSlot> booked,
            LocalTime preferredStart, int durationMinutes) {
        LocalTime open = LocalTime.parse(arena.openTime(), TIME_FMT);
        LocalTime close = LocalTime.parse(arena.closeTime(), TIME_FMT);
        LocalTime best = null;
        long bestScore = Long.MAX_VALUE;
        for (LocalTime start = open;
                !start.plusMinutes(durationMinutes).isAfter(close);
                start = start.plusHours(1)) {
            LocalTime end = start.plusMinutes(durationMinutes);
            if (!isSlotFree(booked, start, end, open, close)) {
                continue;
            }
            long score = Math.abs(toMinutes(start) - toMinutes(preferredStart));
            if (score < bestScore || (score == bestScore && best != null && start.isAfter(best))) {
                best = start;
                bestScore = score;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------
    // Session memory — follow-ups (§13 B). All merging is pure and
    // unit-testable; only remember()/memoryForInstance() touch the map.
    //
    // Rules:
    // - A follow-up inherits whatever it does not say itself:
    //   "what about Pune?" keeps the remembered sport, "any
    //   badminton there?" keeps the remembered city, and a group
    //   size carries over until the user gives a new one.
    // - "cheaper ones?" tightens the max price to just under the
    //   cheapest arena in the last recommended list (₹500 shown
    //   → under ₹499), so it really shows cheaper options.
    // - A date/time is NEVER inherited: yesterday's Saturday is
    //   not today's. Booking intents inherit sport/city only.
    // - A bare follow-up ("cheaper ones?") with no memory gets a
    //   plain "I don't have a previous search" reply, never a
    //   guess. A message that parses to a real intent (city or
    //   sport) is a fresh search even with no memory.
    // ------------------------------------------------------------------

    /** What one user asked last: the effective intent plus the arenas actually shown. */
    record ChatMemory(SearchIntent intent, List<ArenaSummary> arenas, Instant updatedAt) {
    }

    /** The outcome of resolving a message against memory. */
    record ResolvedIntent(SearchIntent intent, String contextNote, String noContextReply) {
    }

    static boolean isSameAsLastTime(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        return SAME_AS_LAST_TIME_PATTERN.matcher(msg).find();
    }

    // memoryForInstance/remember touch the map; the static
    // resolveFollowUp takes the memory as a parameter so tests can
    // call it without a service instance.
    private ChatMemory memoryForInstance(Long userId) {
        return userId == null ? null : sessions.get("user:" + userId);
    }

    private void remember(Long userId, SearchIntent intent, List<ArenaSummary> arenas) {
        if (userId == null) {
            return;
        }
        // Bounded, best-effort memory: drop entries older than 30
        // minutes once the map grows, and never let it grow past
        // 1000 users (a restart forgets everything anyway).
        if (sessions.size() >= 1000) {
            Instant cutoff = Instant.now().minus(Duration.ofMinutes(30));
            sessions.entrySet().removeIf(e -> e.getValue().updatedAt().isBefore(cutoff));
            if (sessions.size() >= 1000) {
                sessions.clear();
            }
        }
        sessions.put("user:" + userId,
                new ChatMemory(intent, List.copyOf(arenas), Instant.now()));
    }

    /**
     * Merges a freshly parsed intent with the user's remembered
     * one. Pure function. {@code noContextReply} is non-null only
     * when the message is a bare follow-up with nothing to build
     * on — the caller returns it verbatim.
     */
    static ResolvedIntent resolveFollowUp(String message, SearchIntent parsed, ChatMemory memory) {
        String msg = message == null ? "" : message.toLowerCase();
        boolean bareFollowUp = parsed.sport() == null && parsed.city() == null
                && parsed.maxPrice() == null && parsed.groupSize() == null
                && BARE_FOLLOW_UP_PATTERN.matcher(msg).find();
        if (bareFollowUp && memory == null) {
            return new ResolvedIntent(parsed, null,
                    "I don't have a previous search to build on yet — tell me what you're "
                            + "looking for, for example \"football turf in Lucknow under 600\".");
        }
        if (memory == null) {
            return new ResolvedIntent(parsed, null, null);
        }
        SearchIntent remembered = memory.intent();
        boolean cheaper = msg.contains("cheaper");
        Double maxPrice = parsed.maxPrice();
        String note = null;
        if (cheaper && maxPrice == null && memory.arenas() != null && !memory.arenas().isEmpty()) {
            double cheapest = memory.arenas().stream()
                    .mapToDouble(ArenaSummary::pricePerHour).min().orElse(0);
            // Strictly cheaper than the cheapest shown before.
            maxPrice = Math.max(0, cheapest - 1);
            note = "Cheaper than the " + money(cheapest) + " I showed you before";
        } else if (cheaper && maxPrice == null) {
            return new ResolvedIntent(parsed, null,
                    "I don't have a previous list to find cheaper options from — tell me the "
                            + "sport and city, for example \"football turf in Lucknow under 600\".");
        }
        String sport = parsed.sport() != null ? parsed.sport() : remembered.sport();
        String city = parsed.city() != null ? parsed.city() : remembered.city();
        if (maxPrice == null) {
            maxPrice = remembered.maxPrice();
        }
        Integer groupSize = parsed.groupSize() != null ? parsed.groupSize() : remembered.groupSize();
        SearchIntent effective = new SearchIntent(sport, city, maxPrice, groupSize);
        // Only claim "same search as before" when something was
        // actually inherited from memory — a fresh, complete
        // message is not a follow-up even when memory exists.
        boolean inherited = (parsed.sport() == null && remembered.sport() != null)
                || (parsed.city() == null && remembered.city() != null)
                || (parsed.maxPrice() == null && remembered.maxPrice() != null)
                || (parsed.groupSize() == null && remembered.groupSize() != null);
        if (note == null && inherited) {
            StringBuilder nb = new StringBuilder("Same search as before");
            if (sport != null) {
                nb.append(" — ").append(sport.toLowerCase());
            }
            if (city != null) {
                nb.append(" in ").append(city);
            }
            note = nb.toString();
        }
        return new ResolvedIntent(effective, note, null);
    }

    /**
     * A booking intent inherits sport/city from memory when it does
     * not name them ("book the cheapest one" after a search).
     * Date, time and arena name are never inherited.
     */
    static BookingIntent mergeBookingWithMemory(BookingIntent bi, ChatMemory memory) {
        if (memory == null || memory.intent() == null) {
            return bi;
        }
        SearchIntent remembered = memory.intent();
        SearchIntent search = bi.search();
        String sport = search.sport() != null ? search.sport() : remembered.sport();
        String city = search.city() != null ? search.city() : remembered.city();
        Double maxPrice = search.maxPrice() != null ? search.maxPrice() : remembered.maxPrice();
        Integer groupSize = search.groupSize() != null ? search.groupSize() : remembered.groupSize();
        if (Objects.equals(sport, search.sport())
                && Objects.equals(city, search.city())
                && Objects.equals(maxPrice, search.maxPrice())
                && Objects.equals(groupSize, search.groupSize())) {
            return bi;
        }
        return new BookingIntent(new SearchIntent(sport, city, maxPrice, groupSize),
                bi.isBooking(), bi.date(), bi.startTime(), bi.endTime(),
                bi.timeWord(), bi.namedArena(), bi.invalidTime());
    }

    /** The user's most recent booking: latest date, then highest id. Empty when none. */
    static Optional<BookingClient.PastBooking> mostRecentBooking(List<BookingClient.PastBooking> bookings) {
        if (bookings == null) {
            return Optional.empty();
        }
        return bookings.stream()
                .filter(b -> b.date() != null)
                .max(Comparator.comparing((BookingClient.PastBooking b) -> {
                    try {
                        return LocalDate.parse(b.date());
                    } catch (Exception e) {
                        return LocalDate.MIN;
                    }
                }).thenComparing(BookingClient.PastBooking::id,
                        Comparator.nullsLast(Long::compareTo)));
    }

    // ------------------------------------------------------------------
    // The answer path.
    // ------------------------------------------------------------------

    /** The answer path: Groq when configured, local engine otherwise. */
    public Mono<Answer> answer(String message) {
        return answer(message, null);
    }

    /**
     * Booking intents never reach Groq — they are handled
     * deterministically below, with or without a Groq key. {@code
     * userId} is the id the gateway derived from the verified JWT
     * (null = not logged in); it is the only user id ever used —
     * and the only key chat memory is stored under.
     */
    public Mono<Answer> answer(String message, Long userId) {
        // "Same as last time" is answered deterministically from
        // the user's real booking history — it never reaches Groq,
        // and it needs the logged-in user, so it is checked first.
        if (isSameAsLastTime(message)) {
            return answerSameAsLastTime(parseBookingIntent(message, LocalDate.now()), userId);
        }
        ChatMemory memory = memoryForInstance(userId);
        BookingIntent booking = parseBookingIntent(message, LocalDate.now());
        if (booking.isBooking()) {
            // A booking may inherit sport/city from the last search
            // ("book the cheapest one"); date/time never carry over.
            return answerBooking(mergeBookingWithMemory(booking, memory), userId);
        }
        SearchIntent parsed = parseIntent(message);
        ResolvedIntent resolved = resolveFollowUp(message, parsed, memory);
        if (resolved.noContextReply() != null) {
            // A bare follow-up with no previous search: say so
            // plainly, never guess.
            return Mono.just(new Answer(resolved.noContextReply(), true));
        }
        SearchIntent intent = resolved.intent();
        return findArenas(intent)
                .map(arenas -> rankForGroup(arenas, intent.groupSize()))
                .flatMap(arenas -> {
                    remember(userId, intent, arenas);
                    String context = resolved.contextNote();
                    if (isGroqConfigured()) {
                        return callGroq(message, intent, arenas, context)
                                .map(text -> new Answer(text, false))
                                .onErrorResume(e -> {
                                    log.warn("Groq call failed, using local engine: {}", e.getMessage());
                                    return Mono.just(new Answer(
                                            formatLocalReply(intent, arenas, context), true));
                                });
                    }
                    return Mono.just(new Answer(formatLocalReply(intent, arenas, context), true));
                })
                .onErrorResume(e -> {
                    log.warn("AI answer failed, using local engine: {}", e.getMessage());
                    return Mono.just(new Answer(
                            formatLocalReply(intent, List.of(), resolved.contextNote()), true));
                });
    }

    /** Real arenas from the Arena Service for this intent (empty list on any failure). */
    public Mono<List<ArenaSummary>> findArenas(SearchIntent intent) {
        StringBuilder uri = new StringBuilder("/arenas");
        List<String> params = new ArrayList<>();
        if (intent.city() != null) {
            params.add("city=" + intent.city());
        }
        if (intent.sport() != null) {
            params.add("sport=" + intent.sport());
        }
        if (!params.isEmpty()) {
            uri.append("?").append(String.join("&", params));
        }
        return arenaClient.get()
                .uri(uri.toString())
                .retrieve()
                .bodyToFlux(ArenaSummary.class)
                .filter(a -> intent.maxPrice() == null || a.pricePerHour() <= intent.maxPrice())
                .collectList()
                .timeout(Duration.ofSeconds(3))
                .onErrorResume(e -> {
                    log.warn("Arena Service lookup failed: {}", e.getMessage());
                    return Mono.just(List.of());
                });
    }

    /** Local reply built only from real arenas — never invented ones. Pure function. */
    public static String formatLocalReply(SearchIntent intent, List<ArenaSummary> arenas) {
        return formatLocalReply(intent, arenas, null);
    }

    /**
     * Same reply, with the follow-up context line first when the
     * message inherited anything from the last search ("Same
     * search as before — football in Lucknow"), and the honest
     * group-size line when a group size was given. Both lines are
     * built only from real data.
     */
    public static String formatLocalReply(SearchIntent intent, List<ArenaSummary> arenas,
            String contextNote) {
        StringBuilder sb = new StringBuilder();
        if (contextNote != null) {
            sb.append(contextNote).append("\n\n");
        }
        if (arenas == null || arenas.isEmpty()) {
            sb.append("I couldn't find a matching arena right now. ");
            if (intent.sport() != null) {
                sb.append("I looked for ").append(intent.sport().toLowerCase()).append(" ");
            }
            if (intent.city() != null) {
                sb.append("in ").append(intent.city()).append(" ");
            }
            sb.append("— try a different sport or city, or check the Discover page for the full list.");
            return sb.toString();
        }
        sb.append("Here is what I found for you:\n\n");
        for (ArenaSummary arena : arenas) {
            sb.append("- **").append(arena.name()).append("** (")
                    .append(arena.sport()).append(", ").append(arena.city()).append(") — ")
                    .append(arena.pricePerHour()).append(" INR/hr, open ")
                    .append(arena.openTime()).append("–").append(arena.closeTime())
                    .append("\n");
        }
        String groupNote = groupSizeNote(intent, arenas);
        if (groupNote != null) {
            sb.append("\n").append(groupNote).append("\n");
        }
        sb.append("\nTell me a date and time and I can help you book one.");
        return sb.toString();
    }

    boolean isGroqConfigured() {
        return groqApiKey != null && !groqApiKey.isBlank();
    }

    /**
     * Groq gets the effective (memory-merged, group-ranked) intent
     * and the follow-up context, so "cheaper ones?" is answered
     * from the remembered search instead of the bare words. The
     * arenas in the prompt are the real ones just fetched — the
     * model is still told to use only those, never to invent.
     */
    private Mono<String> callGroq(String prompt, SearchIntent intent,
            List<ArenaSummary> arenas, String contextNote) {
        Map<String, Object> requestBody = Map.of(
                "model", groqModel,
                "messages", List.of(
                        Map.of("role", "system", "content",
                                "You are the Arena Finder AI Assistant. Help users find and book "
                                        + "sports arenas. Answer only using the arenas listed below; "
                                        + "never invent an arena, price, or timing. Be concise and sporty. "
                                        + "If the user asks to book a slot, never claim a booking was made — "
                                        + "bookings are handled by the app's own booking flow, not by you.\n\n"
                                        + formatLocalReply(intent, arenas, contextNote)),
                        Map.of("role", "user", "content", prompt)));

        return groqClient.post()
                .uri("/chat/completions")
                .header("Authorization", "Bearer " + groqApiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(requestBody)
                .retrieve()
                .bodyToMono(Map.class)
                .map(response -> {
                    List<Map<String, Object>> choices =
                            (List<Map<String, Object>>) response.get("choices");
                    Map<String, String> message = (Map<String, String>) choices.get(0).get("message");
                    return message.get("content");
                });
    }

    /** One arena by id, from the Arena Service (empty on 404 or any failure — never invented). */
    public Mono<ArenaSummary> findArenaById(Long arenaId) {
        return arenaClient.get()
                .uri("/arenas/" + arenaId)
                .retrieve()
                .bodyToMono(ArenaSummary.class)
                .timeout(Duration.ofSeconds(3))
                .onErrorResume(e -> {
                    log.warn("Arena lookup failed for id {}: {}", arenaId, e.getMessage());
                    return Mono.empty();
                });
    }

    // ------------------------------------------------------------------
    // "Same as last time" — deterministic, no LLM (§13 B).
    //
    // The user's most recent booking comes from the existing
    // GET /bookings/my (user id from the verified JWT, as always).
    // Logged out → a plain "log in first" reply. No past booking
    // → a plain "no past booking found" reply. Arena gone (or the
    // booking cancelled) → similar arenas in the same city/sport
    // from real data, never a made-up replacement. When the message
    // is ALSO a booking ("book the same as last time on Saturday
    // 6-8pm") and gives a day and time, it flows into the normal
    // booking path with that arena pinned as the named arena.
    // ------------------------------------------------------------------

    private Mono<Answer> answerSameAsLastTime(BookingIntent booking, Long userId) {
        if (userId == null) {
            return Mono.just(new Answer(
                    "You're not logged in, so I can't look up your last booking. Log in "
                            + "(top-right Login button) and ask again.",
                    true));
        }
        return bookingClient.getMyBookings(userId)
                .flatMap(bookings -> {
                    Optional<BookingClient.PastBooking> last = mostRecentBooking(bookings);
                    if (last.isEmpty()) {
                        return Mono.just(new Answer(
                                "I couldn't find a past booking for you — there's no booking on "
                                        + "your account yet. Tell me the sport and city and I'll "
                                        + "find you something.",
                                true));
                    }
                    BookingClient.PastBooking past = last.get();
                    return findArenaById(past.arenaId())
                            .flatMap(arena -> answerForLastArena(arena, past, booking, userId))
                            .switchIfEmpty(Mono.defer(() -> Mono.just(new Answer(
                                    "Your last booking was at arena #" + past.arenaId() + " on "
                                            + past.date() + ", but I can't load that arena any more — "
                                            + "it may have been removed. Tell me the sport and city "
                                            + "and I'll find you a similar one.",
                                    true))));
                })
                .onErrorResume(e -> Mono.just(new Answer(
                        "I couldn't reach your booking history right now — please try again in a "
                                + "moment, or check My Bookings.",
                        true)));
    }

    private Mono<Answer> answerForLastArena(ArenaSummary arena, BookingClient.PastBooking past,
            BookingIntent booking, Long userId) {
        // A booking request with a day and time pins this arena and
        // goes through the normal booking flow (availability is
        // still checked for real; a taken slot still offers the
        // nearest free one). Anything else is a recommendation.
        boolean wantsToBook = booking.isBooking() && booking.date() != null
                && (booking.startTime() != null || booking.timeWord() != null)
                && !booking.invalidTime();
        if (wantsToBook) {
            BookingIntent pinned = new BookingIntent(
                    new SearchIntent(arena.sport(), arena.city(), null, booking.search().groupSize()),
                    true, booking.date(), booking.startTime(), booking.endTime(),
                    booking.timeWord(), arena.name(), false);
            return answerBooking(pinned, userId);
        }
        String cancelled = "CANCELLED".equalsIgnoreCase(past.status())
                ? " That booking was cancelled."
                : "";
        String pastDate;
        try {
            pastDate = formatDate(LocalDate.parse(past.date()));
        } catch (Exception e) {
            pastDate = past.date();
        }
        String lead = "Last time you booked **" + arena.name() + "** in " + arena.city()
                + " (" + arena.sport().toLowerCase() + ", " + money(arena.pricePerHour())
                + "/hr, open " + arena.openTime() + "–" + arena.closeTime() + ") on "
                + pastDate + ", " + past.startTime() + "–" + past.endTime() + "." + cancelled
                + " Want me to book it again? Tell me a day and time — for example, "
                + "\"book " + arena.name() + " tomorrow 7pm\".";
        return findArenas(new SearchIntent(arena.sport(), arena.city(), null, null))
                .map(similar -> {
                    List<ArenaSummary> others = similar.stream()
                            .filter(a -> !a.id().equals(arena.id()))
                            .limit(3)
                            .toList();
                    if (others.isEmpty()) {
                        return new Answer(lead, true);
                    }
                    StringBuilder sb = new StringBuilder(lead);
                    sb.append("\n\nSimilar arenas in ").append(arena.city()).append(":\n");
                    for (ArenaSummary other : others) {
                        sb.append("\n- **").append(other.name()).append("** (")
                                .append(other.sport().toLowerCase()).append(", ")
                                .append(money(other.pricePerHour())).append("/hr, open ")
                                .append(other.openTime()).append("–").append(other.closeTime())
                                .append(")");
                    }
                    return new Answer(sb.toString(), true);
                });
    }

    // ------------------------------------------------------------------
    // Booking flow — deterministic, no LLM.
    //
    // Honest behaviour, documented: with or without a Groq key, a
    // logged-in user's booking is REALLY created (ai-service →
    // booking-service, user id from the verified token), and the
    // reply confirms it with the booking id. A logged-out user is
    // told plainly they are not logged in, shown exactly what would
    // be booked, and pointed at Login / the detail page's "Book a
    // slot" button. If availability cannot be checked, nothing is
    // booked and the reply says so.
    // ------------------------------------------------------------------

    private Mono<Answer> answerBooking(BookingIntent bi, Long userId) {
        LocalDate today = LocalDate.now();
        if (bi.date() != null && bi.date().isBefore(today)) {
            return Mono.just(new Answer("That date has already passed: " + formatDate(bi.date())
                    + ". Tell me another day — for example, tomorrow ("
                    + formatDate(today.plusDays(1)) + ").", true));
        }
        if (bi.invalidTime()) {
            return Mono.just(new Answer(
                    "I couldn't work out that time — could you give it like \"6–8pm\" or \"7pm\"?",
                    true));
        }
        List<String> missing = missingPieces(bi);
        if (!missing.isEmpty()) {
            return Mono.just(new Answer(
                    "To book that, I need a bit more: " + String.join("; ", missing) + ".",
                    true));
        }
        return findArenas(bi.search())
                .flatMap(candidates -> resolveCandidates(candidates, bi))
                .flatMap(resolved -> {
                    if (resolved.notFoundMessage() != null) {
                        return Mono.just(new Answer(resolved.notFoundMessage(), true));
                    }
                    if (resolved.arenas().isEmpty()) {
                        return Mono.just(new Answer(noArenasReply(bi), true));
                    }
                    List<ArenaSummary> sorted = resolved.arenas().stream()
                            .sorted(Comparator.comparingDouble(ArenaSummary::pricePerHour))
                            .toList();
                    return checkAllSlots(sorted, bi, userId);
                })
                .onErrorResume(e -> Mono.just(new Answer(
                        "Sorry — I couldn't reach the arena list right now. Please try again, "
                                + "or check the Discover page.",
                        true)));
    }

    /** The one clarifying question: a single reply naming everything missing. */
    static List<String> missingPieces(BookingIntent bi) {
        List<String> missing = new ArrayList<>();
        if (bi.date() == null) {
            missing.add("a day (for example, tomorrow, or Saturday)");
        }
        if (bi.startTime() == null && bi.timeWord() == null) {
            missing.add("a time (for example, 6–8pm, 7pm, or tomorrow morning)");
        }
        if (bi.search().sport() == null && bi.search().city() == null && bi.namedArena() == null) {
            missing.add("a sport and city (for example, football in Lucknow)");
        }
        return missing;
    }

    private record Candidates(List<ArenaSummary> arenas, String notFoundMessage) {
    }

    private Mono<Candidates> resolveCandidates(List<ArenaSummary> candidates, BookingIntent bi) {
        if (bi.namedArena() == null) {
            return Mono.just(new Candidates(candidates, null));
        }
        List<ArenaSummary> matched = matchArena(bi.namedArena(), candidates);
        if (!matched.isEmpty()) {
            return Mono.just(new Candidates(matched, null));
        }
        // The named arena may be in a different city than the one
        // parsed (or no city was given) — search the full list
        // before saying it does not exist.
        return findArenas(new SearchIntent(null, null, null, null))
                .map(all -> {
                    List<ArenaSummary> again = matchArena(bi.namedArena(), all);
                    if (again.isEmpty()) {
                        return new Candidates(List.of(),
                                "I couldn't find an arena called \"" + bi.namedArena() + "\". "
                                        + "Check the name on the Discover page and try again — or tell me "
                                        + "the city and sport and I'll find the cheapest free slot.");
                    }
                    return new Candidates(again, null);
                });
    }

    private String noArenasReply(BookingIntent bi) {
        StringBuilder sb = new StringBuilder("I couldn't find a matching arena right now. ");
        if (bi.search().sport() != null) {
            sb.append("I looked for ").append(bi.search().sport().toLowerCase()).append(" ");
        }
        if (bi.search().city() != null) {
            sb.append("in ").append(bi.search().city()).append(" ");
        }
        sb.append("— try a different sport or city, or check the Discover page for the full list.");
        return sb.toString();
    }

    /** Checks every candidate (cheapest first) against real bookings, then books or offers next steps. */
    private Mono<Answer> checkAllSlots(List<ArenaSummary> sorted, BookingIntent bi, Long userId) {
        return Flux.fromIterable(sorted)
                .concatMap(arena -> checkSlot(arena, bi))
                .collectList()
                .flatMap(checks -> {
                    for (SlotCheck check : checks) {
                        if (check.free()) {
                            return bookOrDescribe(check, bi, userId);
                        }
                    }
                    if (checks.stream().anyMatch(SlotCheck::unknown)) {
                        return Mono.just(new Answer(availabilityUnknownReply(sorted.get(0), bi), true));
                    }
                    for (SlotCheck check : checks) {
                        if (check.nearestStart() != null) {
                            return Mono.just(new Answer(nearestSlotReply(check, bi), true));
                        }
                    }
                    return Mono.just(new Answer(
                            "No free slots at all on " + formatDate(bi.date())
                                    + " for the arenas I found — try another day.",
                            true));
                });
    }

    /** One arena's slot check: resolve the time, fetch real bookings, test the slot. */
    private Mono<SlotCheck> checkSlot(ArenaSummary arena, BookingIntent bi) {
        LocalTime open = LocalTime.parse(arena.openTime(), TIME_FMT);
        if (bi.timeWord() != null) {
            LocalTime[] wordSlot = resolveWordSlot(bi.timeWord(), arena);
            if (wordSlot == null) {
                // The word slot does not fit this arena's hours at
                // all — still offer the nearest free 1-hour slot.
                return bookingClient.getBookedSlots(arena.id(), bi.date())
                        .map(booked -> {
                            LocalTime nearest = findNearestFreeSlot(arena, booked, open, 60);
                            return new SlotCheck(arena, null, null, false, false, true,
                                    nearest, nearest == null ? null : nearest.plusHours(1));
                        })
                        .onErrorResume(e -> Mono.just(
                                new SlotCheck(arena, null, null, false, true, true, null, null)));
            }
            return checkFixedSlot(arena, bi, wordSlot[0], wordSlot[1]);
        }
        return checkFixedSlot(arena, bi, bi.startTime(), bi.endTime());
    }

    private Mono<SlotCheck> checkFixedSlot(ArenaSummary arena, BookingIntent bi,
            LocalTime start, LocalTime end) {
        LocalTime open = LocalTime.parse(arena.openTime(), TIME_FMT);
        LocalTime close = LocalTime.parse(arena.closeTime(), TIME_FMT);
        int durationMinutes = (int) Duration.between(start, end).toMinutes();
        return bookingClient.getBookedSlots(arena.id(), bi.date())
                .map(booked -> {
                    boolean free = isSlotFree(booked, start, end, open, close);
                    LocalTime nearest = null;
                    LocalTime nearestEnd = null;
                    if (!free) {
                        nearest = findNearestFreeSlot(arena, booked, start, durationMinutes);
                        if (nearest != null) {
                            nearestEnd = nearest.plusMinutes(durationMinutes);
                        }
                    }
                    boolean outside = start.isBefore(open) || end.isAfter(close);
                    return new SlotCheck(arena, start, end, free, false, outside, nearest, nearestEnd);
                })
                .onErrorResume(e -> {
                    log.warn("Availability check failed for arena {}: {}", arena.id(), e.getMessage());
                    return Mono.just(new SlotCheck(arena, start, end, false, true, false, null, null));
                });
    }

    /** The requested slot is free: book it when logged in, describe it when not. */
    private Mono<Answer> bookOrDescribe(SlotCheck check, BookingIntent bi, Long userId) {
        ArenaSummary arena = check.arena();
        double total = totalPrice(arena, check.start(), check.end());
        String what = arena.name() + " on " + formatDate(bi.date()) + ", "
                + formatSlot(check.start(), check.end())
                + " — " + money(total) + " (" + money(arena.pricePerHour()) + "/hr)";
        if (bi.timeWord() != null) {
            what += " (" + bi.timeWord() + " = " + formatSlot(check.start(), check.end())
                    + wordExplanation(bi.timeWord()) + ")";
        }
        if (userId == null) {
            return Mono.just(new Answer(
                    "You're not logged in, so I can't book this for you yet. The cheapest free slot "
                            + "I found is " + what + ". Log in (top-right Login button) and ask me "
                            + "again — or open the arena's page and use the \"Book a slot\" button.",
                    true));
        }
        return bookingClient.createBooking(arena.id(), bi.date(), check.start(), check.end(), userId)
                .map(created -> new Answer(
                        bookingConfirmationReply(arena, bi, check, created, total), true))
                .onErrorResume(BookingClient.SlotTakenException.class, e ->
                        // Raced: someone took it between the check and
                        // the booking — re-check once and offer the
                        // nearest free slot instead of claiming success.
                        checkSlot(arena, bi)
                                .map(recheck -> new Answer(slotTakenReply(recheck, bi), true))
                                .onErrorResume(e2 -> Mono.just(new Answer(
                                        "That slot was just taken by someone else. Please try another "
                                                + "time, or use the \"Book a slot\" button on the arena's page "
                                                + "to see what's free.",
                                        true))))
                .onErrorResume(e -> Mono.just(new Answer(
                        "I found the slot free but the booking didn't go through. Nothing was booked — "
                                + "please try the \"Book a slot\" button on the arena's page. ("
                                + e.getMessage() + ")",
                        true)));
    }

    private String slotTakenReply(SlotCheck recheck, BookingIntent bi) {
        if (recheck.nearestStart() != null) {
            return "That slot was just taken by someone else. The nearest free slot at "
                    + recheck.arena().name() + " is "
                    + formatSlot(recheck.nearestStart(), recheck.nearestEnd()) + " on "
                    + formatDate(bi.date()) + ". Ask me to book " + recheck.arena().name()
                    + " on " + formatDate(bi.date()) + " at " + recheck.nearestStart()
                    + " and I'll book it.";
        }
        return "That slot was just taken by someone else, and " + recheck.arena().name()
                + " has no other free slot that day — try another day or arena.";
    }

    private String nearestSlotReply(SlotCheck check, BookingIntent bi) {
        ArenaSummary arena = check.arena();
        StringBuilder sb = new StringBuilder();
        if (check.start() == null) {
            sb.append("I couldn't fit a \"").append(bi.timeWord()).append("\" slot into ")
                    .append(arena.name()).append("'s hours (")
                    .append(arena.openTime()).append("–").append(arena.closeTime()).append("). ");
        } else {
            sb.append("The ").append(formatSlot(check.start(), check.end()))
                    .append(" slot at ").append(arena.name())
                    .append(" is already booked on ").append(formatDate(bi.date())).append(". ");
            if (check.outsideHours()) {
                sb.append("That time is also outside its hours (")
                        .append(arena.openTime()).append("–").append(arena.closeTime()).append("). ");
            }
        }
        if (check.nearestStart() != null) {
            double total = totalPrice(arena, check.nearestStart(), check.nearestEnd());
            sb.append("The nearest free slot there is ")
                    .append(formatSlot(check.nearestStart(), check.nearestEnd()))
                    .append(" (").append(money(total)).append("). Ask me to book ")
                    .append(arena.name()).append(" on ").append(formatDate(bi.date()))
                    .append(" at ").append(check.nearestStart())
                    .append(" and I'll book it — or use the \"Book a slot\" button on its page.");
        } else {
            sb.append("It has no other free slot that day — try another day.");
        }
        return sb.toString();
    }

    private String availabilityUnknownReply(ArenaSummary arena, BookingIntent bi) {
        return "I couldn't check live availability right now — the booking service didn't answer. "
                + "I found " + arena.name() + " (" + money(arena.pricePerHour()) + "/hr, open "
                + arena.openTime() + "–" + arena.closeTime() + ") for " + formatDate(bi.date())
                + ", but nothing is booked. Please use the \"Book a slot\" button on its page "
                + "to check and book.";
    }

    private static String wordExplanation(String word) {
        return switch (word) {
            case "morning" -> ", the first slot after opening";
            case "afternoon" -> ", from 12:00";
            default -> ", from 18:00";
        };
    }

    static String formatDate(LocalDate date) {
        return date.format(DATE_FMT);
    }

    /** The reply after a booking is really created. The status comes
     *  from the Booking Service's own response (CreatedBooking.status),
     *  never invented here — so the user sees the booking's actual
     *  state ("status CONFIRMED") and can check it under My Bookings.
     *  A null status is omitted rather than printed as "null". (§13 D) */
    static String bookingConfirmationReply(ArenaSummary arena, BookingIntent bi,
            SlotCheck check, BookingClient.CreatedBooking created, double total) {
        String status = created.status() == null ? "" : ", status " + created.status();
        return "Booked! " + arena.name() + " on " + formatDate(bi.date()) + ", "
                + formatSlot(check.start(), check.end()) + " — "
                + money(created.totalPrice() == null ? total : created.totalPrice())
                + " (booking #" + created.id() + status + "). You can see it under My Bookings.";
    }

    static String formatSlot(LocalTime start, LocalTime end) {
        return start.format(TIME_FMT) + "–" + end.format(TIME_FMT);
    }

    static String money(double value) {
        if (value == Math.floor(value)) {
            return "₹" + (long) value;
        }
        return "₹" + String.format(Locale.ENGLISH, "%.2f", value);
    }

    static double totalPrice(ArenaSummary arena, LocalTime start, LocalTime end) {
        double hours = Duration.between(start, end).toMinutes() / 60.0;
        return Math.round(arena.pricePerHour() * hours * 100.0) / 100.0;
    }

    public record SearchIntent(String sport, String city, Double maxPrice, Integer groupSize) {
    }

    /** A parsed booking request. {@code timeWord} is set instead of start/end for "morning" etc. */
    public record BookingIntent(
            SearchIntent search,
            boolean isBooking,
            LocalDate date,
            LocalTime startTime,
            LocalTime endTime,
            String timeWord,
            String namedArena,
            boolean invalidTime) {
    }

    /** Internal result of parsing a time phrase. */
    record TimeParse(LocalTime start, LocalTime end, String word, boolean invalid) {
    }

    /** One arena's availability verdict for the requested slot. */
    record SlotCheck(
            ArenaSummary arena,
            LocalTime start,
            LocalTime end,
            boolean free,
            boolean unknown,
            boolean outsideHours,
            LocalTime nearestStart,
            LocalTime nearestEnd) {
    }

    /** A reply plus whether it came from the local engine (true) or Groq (false). */
    public record Answer(String text, boolean fallback) {
    }

    /**
     * One arena, as the Arena Service returns it. {@code facilities}
     * is the raw semicolon-separated string ("6-a-side; box
     * cricket; floodlights") — the group-size ranking parses the
     * "<n>-a-side" formats out of it. Null for arenas that list
     * none (the demo seeds), which the ranking treats as "unknown
     * format", never as a guessed capacity.
     */
    public record ArenaSummary(
            Long id,
            String name,
            String city,
            String sport,
            double pricePerHour,
            String openTime,
            String closeTime,
            String facilities) {
    }
}
