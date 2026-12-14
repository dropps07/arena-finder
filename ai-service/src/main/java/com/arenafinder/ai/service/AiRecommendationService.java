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
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import com.arenafinder.ai.service.BookingClient.BookedSlot;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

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
 *    database) for real arenas, and answer deterministically.
 *    Groq was removed from the chat path 2026-12-15: alternating
 *    LLM/local replies forgot slots between turns and emitted raw
 *    markdown. One engine now owns state, booking and policy.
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

    // Budget: "under 800", "max 1k", "budget 800", "800 tak",
    // "800 ke andar", "1.5k se kam" (Hinglish, 2026-12-15).
    private static final Pattern MAX_PRICE_PATTERN = Pattern.compile(
            "(?:under|below|less than|max(?:imum)?|budget|upto|up to|within)\\s*"
                    + "(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)(k)?\\b");
    private static final Pattern MAX_PRICE_HINGLISH_PATTERN = Pattern.compile(
            "(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)(k)?\\s*"
                    + "(?:tak|ke andar|se kam|rupees? tak)\\b");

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
    // Hinglish group size: "10 log", "hum 8 hain", "8 bande".
    private static final Pattern HINGLISH_GROUP_PATTERNS = Pattern.compile(
            "\\b(?:hum|ham)\\s+(\\d+)\\b|\\b(\\d+)\\s+(?:log|bande|jan)\\b");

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

    // --- Policy questions (2026-12-15) ------------------------------
    // Refund / cancellation / hold / payment questions are answered
    // DETERMINISTICALLY from the real rules (booking-service slice
    // 1 + slice 5), before Groq and before arena search: an LLM
    // paraphrase of a refund policy is how users get promised a
    // refund the server will not give. Patterns are deliberately
    // question-shaped so a booking request that merely mentions
    // payment ("book X, I'll pay now") is not hijacked.
    private static final Pattern REFUND_PATTERN = Pattern.compile("\\b(refund|paisa wapas|paise wapas|refund milega)");
    private static final Pattern CANCEL_POLICY_PATTERN = Pattern.compile(
            "\\b(cancellation policy|cancel policy|how (do|can) i cancel|how to cancel"
                    + "|can i cancel|cancelling|cancel my booking|cancel a booking"
                    + "|cancel the booking|cancel booking|cancel kaise|cancel karna)\\b");
    private static final Pattern HOLD_PATTERN = Pattern.compile(
            "\\b(15[ -]?min|payment hold|what is (a |the )?hold"
                    + "|hold (expire|expiry|duration|time|last)|how long.*(hold|held)"
                    + "|what happens.*(hold|held|expire)|slot (is )?held|held for)\\b");
    private static final Pattern PAYMENT_PATTERN = Pattern.compile(
            "\\b(how (do|can) i pay|how to pay|when (do|should) i pay|payment (work|works|method|methods|options)"
                    + "|pay for (my|the) booking|complete (the )?payment|make (the )?payment|payment kaise|pay kaise)\\b");
    private static final Pattern HOW_BOOKING_WORKS_PATTERN = Pattern.compile(
            "\\b(how (does|do) booking(s)? work|how to book|how (do|can) i book|booking kaise)\\b");

    // Ranking requests: "best rated" sorts by real rating (unrated
    // last — never treated as 0-star venues, just unknown);
    // "cheapest" sorts by price. Both add an explicit note saying
    // which order the list is in.
    private static final Pattern BEST_RATED_PATTERN = Pattern.compile(
            "\\b(best[ -]?rated|highest[ -]?rated|top[ -]?rated|best rating|highest rating|sabse best|best wala)\\b");
    private static final Pattern CHEAPEST_PATTERN = Pattern.compile(
            "\\b(cheapest|lowest price|cheapest first|sort by price|sabse sasta|sasta wala)\\b");

    // Confirmation of a pending booking summary. Deliberately
    // whole-message (after trimming punctuation) so "yes, but
    // cheaper" or "book a badminton court" never confirm by accident.
    private static final Pattern CONFIRM_PATTERN = Pattern.compile(
            "^(book|book it|book that|book this|confirm|confirm it|yes|yeah|yep|ok|okay|sure|go ahead|do it|lock it|lock it in|reserve|reserve it|haan|han|theek hai|thik hai|pakka|kar do|kardo|book kar do|book kardo|haan book kar do)[.! ]*$");
    // Picking from a numbered list the assistant just showed: "1", "2.", "option 2".
    private static final Pattern CHOICE_PATTERN = Pattern.compile(
            "^(?:option\\s*)?([1-9])\\.?$");

    // --- Booking-intent parsing -------------------------------------

    private static final Pattern ISO_DATE_PATTERN =
            Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");
    // "15 dec", "15dec" and "15th December" all parse — users type
    // the compact form in chat (screenshot 2026-12-15).
    private static final Pattern DAY_MONTH_PATTERN =
            Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)?\\s*(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\b");
    private static final Pattern MONTH_DAY_PATTERN =
            Pattern.compile("\\b(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\s*(\\d{1,2})(?:st|nd|rd|th)?\\b");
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
    // Hinglish times: "kal subah 6 baje", "shaam 7 baje",
    // "6 se 8 baje shaam", "6 baje shaam ko".
    private static final Pattern BAJE_RANGE = Pattern.compile(
            "(\\d{1,2})(?::(\\d{2}))?\\s*(?:se|-|–|—|to)\\s*(\\d{1,2})(?::(\\d{2}))?\\s*baje"
                    + "(?:\\s*(subah|shaam|sham|dopahar|raat))?\\b");
    private static final Pattern BAJE_SINGLE = Pattern.compile(
            "(?:(subah|shaam|sham|dopahar|raat)\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*baje"
                    + "(?:\\s*(subah|shaam|sham|dopahar|raat))?(?:\\s+ko)?\\b");

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final WebClient arenaClient;
    private final BookingClient bookingClient;
    private MeterRegistry meterRegistry;
    private StringRedisTemplate redisTemplate;
    private final ObjectMapper sessionMapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final Duration arenaCacheTtl;
    private final Duration availabilityCacheTtl;
    private final Duration sessionTtl;

    // Chat memory, keyed by verified user id + frontend session id
    // (see sessionKey). Redis-backed when available (survives
    // restarts, shared across instances), in-memory fallback when
    // Redis is down or absent. Bounded (see remember()).
    private final ConcurrentHashMap<String, ChatMemory> sessions = new ConcurrentHashMap<>();

    // Arena-list cache (60s default): search turns and the
    // named-arena fallback used to re-fetch the same list several
    // times per conversation. Keyed by city|sport; max-price is
    // filtered after the cache so budget changes stay instant.
    // Only successful fetches are cached — an arena-service outage
    // is never cached as "no arenas".
    private record CachedArenas(List<ArenaSummary> arenas, Instant expiresAt) {
    }

    private final ConcurrentHashMap<String, CachedArenas> arenaCache =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Mono<List<ArenaSummary>>> arenaInFlight =
            new ConcurrentHashMap<>();

    // Availability cache (10s default): summarise -> confirm and
    // multi-candidate checks no longer re-ask booking-service for
    // the same arena/day within a turn. Short TTL + eviction on
    // hold creation / slot-taken; booking-service locking remains
    // the authority, so a stale "free" can only end in the handled
    // slot-taken reply, never a double booking.
    private record CachedSlots(List<BookedSlot> slots, Instant expiresAt) {
    }

    private final ConcurrentHashMap<String, CachedSlots> availabilityCache =
            new ConcurrentHashMap<>();

    /** Injectable clock so multi-turn tests can pin "today". */
    private java.util.function.Supplier<java.time.LocalDateTime> nowSupplier =
            java.time.LocalDateTime::now;

    void setNowSupplier(java.util.function.Supplier<java.time.LocalDateTime> supplier) {
        this.nowSupplier = supplier;
    }

    public AiRecommendationService(
            WebClient.Builder webClientBuilder,
            @Value("${GROQ_API_KEY:}") String groqApiKey,
            @Value("${groq.model:openai/gpt-oss-20b}") String groqModel,
            @Value("${arena-service.url:http://localhost:8082}") String arenaServiceUrl,
            BookingClient bookingClient) {
        this(webClientBuilder, arenaServiceUrl, bookingClient,
                new SimpleMeterRegistry(), null,
                Duration.ofSeconds(60), Duration.ofSeconds(10),
                Duration.ofMinutes(30));
        // groqApiKey/groqModel params kept so existing config/env
        // wiring does not break; Groq is no longer called (see above).
    }

    @Autowired
    public AiRecommendationService(
            WebClient.Builder webClientBuilder,
            @Value("${GROQ_API_KEY:}") String groqApiKey,
            @Value("${groq.model:openai/gpt-oss-20b}") String groqModel,
            @Value("${arena-service.url:http://localhost:8082}") String arenaServiceUrl,
            BookingClient bookingClient,
            ObjectProvider<MeterRegistry> meterRegistry,
            ObjectProvider<StringRedisTemplate> redisTemplate,
            @Value("${ai.arena-cache-ttl:PT60S}") Duration arenaCacheTtl,
            @Value("${ai.availability-cache-ttl:PT10S}") Duration availabilityCacheTtl,
            @Value("${ai.session-ttl:PT30M}") Duration sessionTtl) {
        this(webClientBuilder, arenaServiceUrl, bookingClient,
                meterRegistry.getIfAvailable(SimpleMeterRegistry::new),
                redisTemplate.getIfAvailable(),
                arenaCacheTtl, availabilityCacheTtl, sessionTtl);
    }

    private AiRecommendationService(WebClient.Builder webClientBuilder,
            String arenaServiceUrl, BookingClient bookingClient,
            MeterRegistry meterRegistry, StringRedisTemplate redisTemplate,
            Duration arenaCacheTtl, Duration availabilityCacheTtl,
            Duration sessionTtl) {
        this.arenaClient = webClientBuilder.baseUrl(arenaServiceUrl).build();
        this.bookingClient = bookingClient;
        this.meterRegistry = meterRegistry;
        this.redisTemplate = redisTemplate;
        this.arenaCacheTtl = arenaCacheTtl;
        this.availabilityCacheTtl = availabilityCacheTtl;
        this.sessionTtl = sessionTtl;
    }

    // Test hooks (metrics registry / fake Redis).
    void setMeterRegistry(MeterRegistry registry) {
        this.meterRegistry = registry;
    }

    void setRedisTemplate(StringRedisTemplate template) {
        this.redisTemplate = template;
    }

    MeterRegistry meterRegistry() {
        return meterRegistry;
    }

    private void count(String name, String... tags) {
        meterRegistry.counter(name, tags).increment();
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
        if (msg.contains("football") || msg.contains("footbal") || msg.contains("futball")
                || msg.contains("soccer") || msg.contains("turf")
                || msg.contains("cricket")) {
            sport = "FOOTBALL";
        } else if (msg.contains("badminton") || msg.contains("badmintan")
                || msg.contains("court") || msg.contains("shuttle")) {
            sport = "BADMINTON";
        }
        String city = null;
        if (msg.contains("varanasi") || msg.contains("banaras")) {
            city = "Varanasi";
        } else if (msg.contains("mumbai") || msg.contains("andheri") || msg.contains("bombay")) {
            city = "Mumbai";
        } else if (msg.contains("lucknow") || msg.contains("lucknw")
                || msg.matches(".*\\blko\\b.*")) {
            city = "Lucknow";
        } else if (msg.contains("pune") || msg.contains("poona")) {
            city = "Pune";
        } else if (msg.contains("bangalore") || msg.contains("banglore")
                || msg.contains("bengaluru") || msg.matches(".*\\bblr\\b.*")) {
            city = "Bangalore";
        }
        return new SearchIntent(sport, city, parseMaxPrice(msg), parseGroupSize(msg));
    }

    /** "under 800", "max 1k", "800 tak", "1.5k ke andar". Null when none. */
    static Double parseMaxPrice(String msg) {
        for (Pattern pattern : List.of(MAX_PRICE_PATTERN, MAX_PRICE_HINGLISH_PATTERN)) {
            Matcher m = pattern.matcher(msg);
            if (m.find()) {
                try {
                    double value = Double.parseDouble(m.group(1));
                    if (m.group(2) != null) {
                        value *= 1000;
                    }
                    return value;
                } catch (NumberFormatException ignored) {
                    // a price we cannot parse is ignored, not fatal
                }
            }
        }
        return null;
    }

    /** "for 10 people" / "we are 8" / "group of 12" / "10 of us" / "8 players". Null when none. */
    static Integer parseGroupSize(String msg) {
        Matcher hinglish = HINGLISH_GROUP_PATTERNS.matcher(msg);
        if (hinglish.find()) {
            String n = hinglish.group(1) != null ? hinglish.group(1) : hinglish.group(2);
            int value = Integer.parseInt(n);
            if (value >= 1 && value <= 50) {
                return value;
            }
        }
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
        boolean isBooking = msg.contains("book") || msg.contains("reserve")
                || msg.contains("chahiye") || msg.contains("slot lena");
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
                // No year given: next occurrence of that day/month.
                LocalDate date = LocalDate.of(today.getYear(), monthNumber(dm.group(2)),
                        Integer.parseInt(dm.group(1)));
                return date.isBefore(today) ? date.plusYears(1) : date;
            } catch (Exception ignored) {
                return null;
            }
        }
        Matcher md = MONTH_DAY_PATTERN.matcher(msg);
        if (md.find()) {
            try {
                LocalDate date = LocalDate.of(today.getYear(), monthNumber(md.group(1)),
                        Integer.parseInt(md.group(2)));
                return date.isBefore(today) ? date.plusYears(1) : date;
            } catch (Exception ignored) {
                return null;
            }
        }
        // Hinglish relative days. "kal" alone is ambiguous in Hindi
        // (yesterday/tomorrow); in a booking chat it means tomorrow,
        // and the summary always prints the resolved date before
        // any hold is created.
        if (msg.matches(".*\\b(parso|parson)\\b.*")) {
            return today.plusDays(2);
        }
        if (msg.matches(".*\\bkal\\b.*")) {
            return today.plusDays(1);
        }
        if (msg.matches(".*\\baaj\\b.*")) {
            return today;
        }
        // Tomorrow, however it is typed: "tmrw", "tommorw",
        // "tommorow", "2moro" and friends are date words, never
        // arena names (Ajey screenshots, 2026-12-15).
        if (msg.matches(".*\\b(day after tomorrow|day after tmrw|day after tommorw)\\b.*")) {
            return today.plusDays(2);
        }
        if (msg.matches(".*\\b(tomorrow|tommorow|tommorrow|tomorow|tommorw|tomorrw|tmrw|tmr|tom|2morrow|2moro|2mrw)\\b.*")) {
            return today.plusDays(1);
        }
        if (msg.matches(".*\\b(yesterday|yday|yest)\\b.*")) {
            return today.minusDays(1);
        }
        if (msg.matches(".*\\b(today|tody|2day)\\b.*")) {
            return today;
        }
        // Near-miss spellings of tomorrow/today (edit distance <= 2
        // on a 5+ letter token): still a date, not a venue name.
        for (String token : msg.split("[^a-z0-9]+")) {
            if (token.length() >= 6 && editDistance(token, "tomorrow") <= 2) {
                return today.plusDays(1);
            }
            if (token.length() >= 5 && editDistance(token, "today") <= 1) {
                return today;
            }
        }
        // Bare ordinal day with no month: "15th", "on the 16th" =
        // that day this month, or next month if it already passed.
        Matcher ordinal = Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)\\b").matcher(msg);
        if (ordinal.find()) {
            LocalDate date = bareDayOfMonth(Integer.parseInt(ordinal.group(1)), today);
            if (date != null) {
                return date;
            }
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
        Matcher hindiDay = Pattern.compile(
                "\\b(somvar|somvaar|mangalvar|mangalvaar|budhvar|budhvaar|guruvar|guruvaar"
                        + "|shukravar|shukravaar|shanivar|shanivaar|ravivar|ravivaar)\\b")
                .matcher(msg);
        if (hindiDay.find()) {
            int target = switch (hindiDay.group(1)) {
                case "somvar", "somvaar" -> DayOfWeek.MONDAY.getValue();
                case "mangalvar", "mangalvaar" -> DayOfWeek.TUESDAY.getValue();
                case "budhvar", "budhvaar" -> DayOfWeek.WEDNESDAY.getValue();
                case "guruvar", "guruvaar" -> DayOfWeek.THURSDAY.getValue();
                case "shukravar", "shukravaar" -> DayOfWeek.FRIDAY.getValue();
                case "shanivar", "shanivaar" -> DayOfWeek.SATURDAY.getValue();
                default -> DayOfWeek.SUNDAY.getValue();
            };
            int ahead = (target - today.getDayOfWeek().getValue() + 7) % 7;
            return today.plusDays(ahead);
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

    /**
     * A bare day-of-month ("15", "15th") resolved to this month, or
     * next month when that day already passed. Null outside 1-31 or
     * for impossible days (31 Feb rolls to the next valid month).
     */
    static LocalDate bareDayOfMonth(int day, LocalDate today) {
        if (day < 1 || day > 31) {
            return null;
        }
        for (int add = 0; add < 3; add++) {
            LocalDate month = today.plusMonths(add);
            if (day <= month.lengthOfMonth()) {
                LocalDate date = month.withDayOfMonth(day);
                if (!date.isBefore(today)) {
                    return date;
                }
            }
        }
        return null;
    }

    /**
     * True when a leftover phrase plausibly is an arena-name
     * attempt. Date/time/sport/city words are never arena names,
     * so the bot must not say it "couldn't find an arena called
     * tmrw" — it should ask for the missing slot instead.
     */
    static boolean isPlausibleArenaName(String named) {
        if (named == null || named.isBlank() || named.trim().length() < 3) {
            return false;
        }
        java.util.Set<String> notNames = java.util.Set.of(
                "tomorrow", "tommorow", "tommorrow", "tomorow", "tommorw",
                "tomorrw", "tmrw", "tmr", "tom", "2morrow", "2moro", "2mrw",
                "today", "tody", "2day", "yesterday", "yday", "tonight",
                "kal", "aaj", "parso", "parson", "morning", "afternoon",
                "evening", "night", "subah", "shaam", "dopahar", "raat",
                "football", "badminton", "turf", "court", "lucknow",
                "pune", "bangalore", "bengaluru", "mumbai", "varanasi");
        for (String token : named.toLowerCase().split("[^a-z0-9]+")) {
            if (!token.isEmpty() && !notNames.contains(token)) {
                return true;
            }
        }
        return false;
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
        Matcher bajeRange = BAJE_RANGE.matcher(t);
        if (bajeRange.find()) {
            String mer = meridiemFor(bajeRange.group(5));
            return rangeResult(bajeRange.group(1), bajeRange.group(2), mer,
                    bajeRange.group(3), bajeRange.group(4), mer);
        }
        Matcher baje = BAJE_SINGLE.matcher(t);
        if (baje.find()) {
            String word = baje.group(1) != null ? baje.group(1) : baje.group(4);
            LocalTime start = toTime(baje.group(2), baje.group(3), meridiemFor(word));
            if (start == null || !start.plusHours(1).isAfter(start)) {
                return new TimeParse(null, null, null, true);
            }
            return new TimeParse(start, start.plusHours(1), null, false);
        }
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
        if (msg.contains("morning") || msg.matches(".*\\bsubah\\b.*")) {
            return new TimeParse(null, null, "morning", false);
        }
        if (msg.contains("afternoon") || msg.matches(".*\\bdopahar\\b.*")) {
            return new TimeParse(null, null, "afternoon", false);
        }
        if (msg.contains("evening") || msg.contains("tonight") || msg.contains("night")
                || msg.matches(".*\\b(shaam|sham|raat)\\b.*")) {
            return new TimeParse(null, null, "evening", false);
        }
        return new TimeParse(null, null, null, false);
    }

    /** Hinglish day-part to am/pm; bare "6 baje" reads as pm (turf hour), summary shows it. */
    private static String meridiemFor(String dayPart) {
        if (dayPart == null) {
            return "pm";
        }
        return "subah".equals(dayPart) ? "am" : "pm";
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
        s = s.replaceAll("\\b\\d{1,2}(?:st|nd|rd|th)?\\s*(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\b", " ");
        s = s.replaceAll("\\b(january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\\s*\\d{1,2}(?:st|nd|rd|th)?\\b", " ");
        s = s.replaceAll("\\b(day after tomorrow|day after tmrw|tomorrow|tommorow|tommorrow|tomorow|tommorw|tomorrw|tmrw|tmr|tom|2morrow|2moro|2mrw|yesterday|yday|yest|today|tody|2day|tonight|kal|aaj|parso|parson)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?:st|nd|rd|th)\\b", " ");
        s = s.replaceAll("\\b(this|next)\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b", " ");
        s = s.replaceAll("\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?\\s*(?:-|–|—|to)\\s*\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}:\\d{2}\\b", " ");
        s = s.replaceAll("\\b(morning|afternoon|evening|night|subah|shaam|sham|dopahar|raat|baje)\\b", " ");
        s = s.replaceAll("\\b\\d{1,2}(?::\\d{2})?\\s*(?:se|-|–|—|to)\\s*\\d{1,2}(?::\\d{2})?\\b", " ");
        s = s.replaceAll("(?:rs\\.?|inr|₹)?\\s*\\d+(?:\\.\\d+)?k?\\s*(?:tak|ke andar|se kam)\\b", " ");
        s = s.replaceAll("\\b(?:under|below|less than|max(?:imum)?|budget|upto|up to|within)\\s*(?:rs\\.?|inr|₹)?\\s*\\d+(?:\\.\\d+)?k?\\b", " ");
        s = s.replaceAll("\\b(book|booking|reserve|reservation|me|a|an|the|cheapest|cheaper|best|rated|nearest|closest|any|please|for|in|on|at|near|find|get|want|need|would|like|to|and|or|of|my|us|slot|slots|football|soccer|turf|turfs|badminton|court|courts|shuttle|cricket|box|ground|grounds|arena|arenas|venue|venues|sports|play|playing|per|hour|hello|hi|hey|namaste|thanks|thank|you|please|pls|show|list|what|about|is|are|where|can|i|timings|timing|hours|open|opening|closing|price|prices|cost|much|how|there|ones|one|option|hrs?|inr|rs\\.?|this|next|mujhe|hum|ham|log|bande|chahiye|kar|karo|karna|kijiye|do|kardo|haan|han|theek|thik|hai|hain|pakka|sabse|sasta|best|wala|wali|mein|par|pe|ko|se|tak|andar|kam|footbal|futball|badmintan|somvar|mangalvar|budhvar|guruvar|shukravar|shanivar|ravivar)\\b", " ");
        s = s.replaceAll("\\b(varanasi|banaras|mumbai|andheri|bombay|lucknow|lucknw|lko|pune|poona|bangalore|banglore|bengaluru|blr)\\b", " ");
        s = s.replaceAll("\\b\\d+\\b", " ");
        s = s.replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Arenas matching the hint, best first. Exact/substring matches
     * score highest; typo forms ("nxtgen" for NXT Gen, "primeply"
     * for PrimePlay) match on compacted names and per-token edit
     * distance. A clear winner returns alone; close scores return
     * together so the caller shows numbered choices — a booking is
     * never guessed between two plausible arenas.
     */
    static List<ArenaSummary> matchArena(String hint, List<ArenaSummary> arenas) {
        if (hint == null || hint.isBlank() || arenas == null) {
            return List.of();
        }
        String h = hint.toLowerCase().trim();
        String hCompact = compactName(h);
        record Scored(ArenaSummary arena, int score) {
        }
        List<Scored> scored = new ArrayList<>();
        for (ArenaSummary arena : arenas) {
            String name = arena.name().toLowerCase();
            String nameCompact = compactName(name);
            int score = 0;
            if (name.equals(h) || nameCompact.equals(hCompact)) {
                score = 100;
            } else if (name.contains(h) || h.contains(name)
                    || nameCompact.contains(hCompact) || hCompact.contains(nameCompact)) {
                score = 90;
            } else {
                // Token overlap + fuzzy token match.
                Set<String> nameTokens = new HashSet<>(List.of(name.split("\\s+")));
                int matched = 0;
                for (String token : h.split("\\s+")) {
                    if (token.length() < 3) {
                        continue;
                    }
                    boolean hit = nameTokens.stream().anyMatch(nt ->
                            nt.equals(token) || nt.contains(token)
                                    || (token.contains(nt) && nt.length() >= token.length() - 2)
                                    || editDistance(token, nt) <= (token.length() >= 8 ? 2 : 1));
                    if (hit) {
                        matched++;
                    }
                }
                if (matched > 0) {
                    score = 50 + matched * 10;
                } else if (hCompact.length() >= 4
                        && editDistance(hCompact, nameCompact) <= 2) {
                    score = 60;
                }
            }
            if (score >= 50) {
                scored.add(new Scored(arena, score));
            }
        }
        scored.sort(Comparator.comparingInt(Scored::score).reversed()
                .thenComparing(sc -> sc.arena().name(),
                        Comparator.nullsLast(String::compareToIgnoreCase)));
        if (scored.isEmpty()) {
            return List.of();
        }
        int best = scored.get(0).score();
        // Clear winner (exact name, or well ahead): alone. Equal
        // substring scores are ambiguous and must show choices.
        if (scored.size() == 1
                || (best == 100 && scored.get(1).score() < 100)
                || best - scored.get(1).score() >= 20) {
            return List.of(scored.get(0).arena());
        }
        return scored.stream()
                .filter(sc -> best - sc.score() < 20)
                .map(Scored::arena)
                .limit(5)
                .toList();
    }

    private static String compactName(String name) {
        return name == null ? "" : name.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /** Levenshtein distance, capped inputs (arena names are short). */
    static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost);
            }
            prev = cur;
        }
        return prev[b.length()];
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
        // Minute arithmetic, not LocalTime.plus: 23:00 + 1h wraps
        // to 00:00, which is never after a 23:59 close — that loop
        // spun forever (found by the "turf tmrw 4 am" eval).
        for (int startMin = toMinutes(open);
                startMin + durationMinutes <= toMinutes(close);
                startMin += 60) {
            LocalTime start = LocalTime.of(startMin / 60, startMin % 60);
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

    /**
     * Booking slots remembered across turns (2026-12-15 fix): the
     * screenshot bug was that date/time/arena given in one message
     * were forgotten by the next, so the assistant re-asked for
     * them. Every non-null slot here is merged forward and never
     * re-asked; a new value in a later message replaces the old.
     * {@code awaitingConfirmation} means a summary was shown and a
     * plain "book" / "yes" confirms exactly that summary.
     * {@code choices} is the numbered list last shown, so "2" picks.
     */
    public record BookingSlots(
            String sport, String city, Double maxPrice, Integer groupSize,
            ArenaSummary arena, String namedArena,
            LocalDate date, LocalTime startTime, LocalTime endTime, String timeWord,
            boolean awaitingConfirmation, List<ArenaSummary> choices) {

        static BookingSlots empty() {
            return new BookingSlots(null, null, null, null, null, null,
                    null, null, null, null, false, List.of());
        }

        boolean hasBookingDetail() {
            return arena != null || namedArena != null || date != null
                    || startTime != null || timeWord != null;
        }

        boolean complete() {
            return arena != null && date != null
                    && (startTime != null || timeWord != null);
        }
    }

    /** What one session asked last: intent, arenas shown, and booking slots. */
    public record ChatMemory(SearchIntent intent, List<ArenaSummary> arenas,
            BookingSlots slots, Instant updatedAt) {
        ChatMemory(SearchIntent intent, List<ArenaSummary> arenas, Instant updatedAt) {
            this(intent, arenas, BookingSlots.empty(), updatedAt);
        }
    }

    /** The outcome of resolving a message against memory. */
    record ResolvedIntent(SearchIntent intent, String contextNote, String noContextReply) {
    }

    static boolean isSameAsLastTime(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        return SAME_AS_LAST_TIME_PATTERN.matcher(msg).find();
    }

    // ------------------------------------------------------------------
    // Policy answers (2026-12-15) — deterministic, never Groq.
    //
    // The exact real rules, mirroring booking-service: a new
    // booking is a PENDING hold for 15 minutes (slice 1), paid
    // from My Bookings via Razorpay checkout, which confirms it;
    // an unpaid hold expires and the slot is released. Cancelling
    // a paid booking (slice 5, Ajey's 12h rule): >=12h before
    // slot start = full refund, <12h = 50% refund, at/after start
    // = cannot cancel, no refund. Cancelling an unpaid hold frees
    // the slot with no refund (nothing was paid). The assistant
    // cannot cancel or pay on the user's behalf — it says where.
    // No refund timeline is promised: the server issues the
    // Razorpay refund, settlement time is the bank's, not ours.
    // ------------------------------------------------------------------

    /** The policy answer for this message, or empty if it is not a policy question. Pure. */
    static Optional<String> policyReply(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        boolean refund = REFUND_PATTERN.matcher(msg).find();
        boolean cancel = CANCEL_POLICY_PATTERN.matcher(msg).find();
        boolean hold = HOLD_PATTERN.matcher(msg).find();
        boolean payment = PAYMENT_PATTERN.matcher(msg).find();
        boolean howBooking = HOW_BOOKING_WORKS_PATTERN.matcher(msg).find();
        if (!refund && !cancel && !hold && !payment && !howBooking) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        if (howBooking) {
            sb.append("Here's how booking works: pick an arena and a slot (here in chat, "
                    + "or with the \"Book a slot\" button on the arena's page) and the slot is "
                    + "held for you for 15 minutes. Pay from My Bookings within those "
                    + "15 minutes and the booking is confirmed; if the hold expires unpaid, "
                    + "the slot is released and you book it again.\n\n");
        }
        if (hold && !howBooking) {
            sb.append("When you book, the slot is held for 15 minutes (status PENDING) — "
                    + "it is not confirmed yet. Complete the payment from My Bookings "
                    + "(\"Pay now\") before the hold expires and the booking becomes "
                    + "CONFIRMED. If the 15 minutes run out unpaid, the hold is cancelled "
                    + "automatically and the slot is released for others.\n\n");
        }
        if (payment) {
            sb.append("Payment happens from My Bookings: open the held booking and tap "
                    + "\"Pay now\" — that opens the Razorpay checkout for the booking "
                    + "amount. Pay within the 15-minute hold and the booking is confirmed "
                    + "straight away. I can't take payment here in chat.\n\n");
        }
        if (cancel || refund) {
            sb.append("To cancel, go to My Bookings and use the Cancel button on the "
                    + "booking — I can't cancel it from chat. The button shows your refund "
                    + "before you confirm.\n\n"
                    + "Refund policy for a paid booking:\n"
                    + "- Cancel 12 hours or more before the slot starts: full refund.\n"
                    + "- Cancel less than 12 hours before the slot starts: 50% refund.\n"
                    + "- Once the slot has started, the booking can no longer be cancelled "
                    + "and there is no refund.\n"
                    + "Cancelling an unpaid hold just frees the slot — nothing was paid, "
                    + "so there is nothing to refund. Refunds are issued through Razorpay "
                    + "when you cancel; how long your bank takes to show it is up to them.");
        }
        return Optional.of(sb.toString().trim());
    }

    // ------------------------------------------------------------------
    // Ranking (2026-12-15): "best rated" / "cheapest" requests.
    // ------------------------------------------------------------------

    static boolean wantsBestRated(String message) {
        return BEST_RATED_PATTERN.matcher(message == null ? "" : message.toLowerCase()).find();
    }

    static boolean wantsCheapest(String message) {
        return CHEAPEST_PATTERN.matcher(message == null ? "" : message.toLowerCase()).find();
    }

    /**
     * Best-rated first: rating descending, ties by review count
     * descending then price ascending. Arenas with NO rating go
     * last (unknown is not 0 stars) in price order. Pure.
     */
    static List<ArenaSummary> rankByRating(List<ArenaSummary> arenas) {
        List<ArenaSummary> ranked = new ArrayList<>(arenas == null ? List.of() : arenas);
        ranked.sort(Comparator
                .comparing((ArenaSummary a) -> a.rating() == null)
                .thenComparing(Comparator.comparing(
                        (ArenaSummary a) -> a.rating() == null ? 0.0 : a.rating()).reversed())
                .thenComparing(Comparator.comparingInt(
                        (ArenaSummary a) -> a.reviewCount() == null ? 0 : a.reviewCount()).reversed())
                .thenComparingDouble(ArenaSummary::pricePerHour));
        return ranked;
    }

    /** Cheapest first, ties by name so the order is stable. Pure. */
    static List<ArenaSummary> rankByPrice(List<ArenaSummary> arenas) {
        List<ArenaSummary> ranked = new ArrayList<>(arenas == null ? List.of() : arenas);
        ranked.sort(Comparator.comparingDouble(ArenaSummary::pricePerHour)
                .thenComparing(ArenaSummary::name,
                        Comparator.nullsLast(String::compareToIgnoreCase)));
        return ranked;
    }

    /**
     * The note naming the order the list is in — and, for
     * best-rated, admitting when some/all arenas have no rating
     * instead of implying the order means more than it does.
     * Null when no ranking was asked for or the list is empty.
     */
    static String rankingNote(String message, List<ArenaSummary> arenas) {
        if (arenas == null || arenas.isEmpty()) {
            return null;
        }
        if (wantsBestRated(message)) {
            long rated = arenas.stream().filter(a -> a.rating() != null).count();
            if (rated == 0) {
                return "None of these arenas has a rating yet, so I can't rank them "
                        + "best-rated — they're listed cheapest first instead.";
            }
            String note = "Ranked best-rated first (★ rating, then review count)";
            if (rated < arenas.size()) {
                note += "; arenas without a rating are listed last";
            }
            return note + ".";
        }
        if (wantsCheapest(message)) {
            return "Ranked cheapest first.";
        }
        return null;
    }

    /**
     * "★ 4.71 (78 reviews)", or null when the arena has no real
     * rating. Shown exactly as stored (trailing zero trimmed) to
     * match the frontend card — one-decimal rounding made the two
     * disagree on 4.85 (Java 4.9 vs JS toFixed 4.8).
     */
    static String ratingText(ArenaSummary arena) {
        if (arena == null || arena.rating() == null) {
            return null;
        }
        String value = String.format(Locale.ENGLISH, "%.2f", arena.rating());
        if (value.endsWith("0")) {
            value = value.substring(0, value.length() - 1);
        }
        String stars = "★ " + value;
        return arena.reviewCount() != null
                ? stars + " (" + arena.reviewCount() + " reviews)"
                : stars;
    }

    /**
     * For an empty search: what DOES exist, from the full real
     * arena list — cities with the requested sport, sports in the
     * requested city, or the cheapest real price when a budget
     * filtered everything out. Built only from {@code all}; empty
     * string when there is nothing honest to suggest. Pure.
     */
    static String emptySearchSuggestion(SearchIntent intent, List<ArenaSummary> all) {
        if (all == null || all.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        if (intent.sport() != null) {
            List<String> cities = all.stream()
                    .filter(a -> intent.sport().equals(a.sport()) || "BOTH".equals(a.sport()))
                    .map(ArenaSummary::city)
                    .filter(Objects::nonNull)
                    .distinct().sorted().toList();
            if (!cities.isEmpty()) {
                parts.add(intent.sport().toLowerCase() + " arenas exist in "
                        + String.join(", ", cities));
            }
        }
        if (intent.city() != null) {
            List<String> sports = all.stream()
                    .filter(a -> intent.city().equalsIgnoreCase(a.city()))
                    .map(a -> "BOTH".equals(a.sport()) ? "football and badminton"
                            : a.sport() == null ? null : a.sport().toLowerCase())
                    .filter(Objects::nonNull)
                    .distinct().sorted().toList();
            if (!sports.isEmpty()) {
                parts.add("in " + intent.city() + " there is " + String.join(", ", sports));
            }
        }
        if (parts.isEmpty() && intent.maxPrice() != null) {
            double cheapest = all.stream()
                    .mapToDouble(ArenaSummary::pricePerHour).min().orElse(0);
            parts.add("the cheapest arena overall is " + money(cheapest) + "/hr");
        }
        if (parts.isEmpty()) {
            List<String> cities = all.stream()
                    .map(ArenaSummary::city)
                    .filter(Objects::nonNull)
                    .distinct().sorted().toList();
            if (!cities.isEmpty()) {
                parts.add("arenas exist in " + String.join(", ", cities));
            }
        }
        return parts.isEmpty() ? ""
                : " Nearest alternative from what we actually have: "
                        + String.join("; ", parts) + ".";
    }

    // memoryForInstance/remember touch the map; the static
    // resolveFollowUp takes the memory as a parameter so tests can
    // call it without a service instance.
    //
    // Session key (2026-12-15): logged-in memory is keyed by the
    // gateway-verified user id PLUS the frontend's stable session
    // id, so two tabs/conversations do not stomp each other and a
    // client can never name another user's key. Logged-out memory
    // (slots only, never a booking) is keyed by session id alone;
    // when that session logs in, its slots are adopted into the
    // user key so "log in first" does not lose the booking.
    static String sessionKey(Long userId, String sessionId) {
        String sid = sessionId == null ? "" : sessionId.replaceAll("[^A-Za-z0-9-]", "");
        if (sid.length() > 64) {
            sid = sid.substring(0, 64);
        }
        if (userId != null) {
            return "user:" + userId + (sid.isEmpty() ? "" : ":" + sid);
        }
        return sid.isEmpty() ? null : "anon:" + sid;
    }

    private ChatMemory memoryForInstance(Long userId) {
        return memoryForInstance(userId, null);
    }

    private ChatMemory memoryForInstance(Long userId, String sessionId) {
        String key = sessionKey(userId, sessionId);
        if (key == null) {
            return null;
        }
        ChatMemory memory = sessions.get(key);
        if (memory == null) {
            memory = redisGet(key);
            if (memory != null) {
                sessions.put(key, memory);
            }
        }
        if (memory == null && userId != null && sessionId != null && !sessionId.isBlank()) {
            // Adopt slots gathered while logged out in this session.
            String anonKey = sessionKey(null, sessionId);
            ChatMemory anon = sessions.remove(anonKey);
            if (anon == null) {
                anon = redisGet(anonKey);
            }
            if (anon != null) {
                redisDelete(anonKey);
                sessions.put(key, anon);
                redisPut(key, anon);
                memory = anon;
            }
        }
        return memory;
    }

    // Redis session store: every operation is best-effort. A dead
    // Redis logs once per call at warn and the in-memory map keeps
    // the conversation working on this instance.
    private ChatMemory redisGet(String key) {
        if (redisTemplate == null || key == null) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().get("arena:ai:session:" + key);
            if (json == null) {
                return null;
            }
            count("arena.ai.session.redis_hits");
            return sessionMapper.readValue(json, ChatMemory.class);
        } catch (Exception e) {
            log.warn("Redis session read failed, using memory: {}", e.getMessage());
            count("arena.ai.session.redis_errors");
            return null;
        }
    }

    private void redisPut(String key, ChatMemory memory) {
        if (redisTemplate == null || key == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set("arena:ai:session:" + key,
                    sessionMapper.writeValueAsString(memory), sessionTtl);
        } catch (Exception e) {
            log.warn("Redis session write failed, memory only: {}", e.getMessage());
            count("arena.ai.session.redis_errors");
        }
    }

    private void redisDelete(String key) {
        if (redisTemplate == null || key == null) {
            return;
        }
        try {
            redisTemplate.delete("arena:ai:session:" + key);
        } catch (Exception e) {
            log.warn("Redis session delete failed: {}", e.getMessage());
        }
    }

    private void remember(Long userId, SearchIntent intent, List<ArenaSummary> arenas) {
        remember(sessionKey(userId, null), intent, arenas, null);
    }

    private void remember(String key, SearchIntent intent, List<ArenaSummary> arenas,
            BookingSlots slots) {
        if (key == null) {
            return;
        }
        // Bounded, best-effort memory: drop entries older than the
        // session TTL once the map grows, never past 1000 sessions.
        if (sessions.size() >= 1000) {
            Instant cutoff = Instant.now().minus(sessionTtl);
            sessions.entrySet().removeIf(e -> e.getValue().updatedAt().isBefore(cutoff));
            if (sessions.size() >= 1000) {
                sessions.clear();
            }
        }
        BookingSlots keep = slots;
        if (keep == null) {
            ChatMemory old = sessions.get(key);
            keep = old == null ? BookingSlots.empty() : old.slots();
        }
        ChatMemory memory = new ChatMemory(intent,
                arenas == null ? List.of() : List.copyOf(arenas), keep, Instant.now());
        sessions.put(key, memory);
        redisPut(key, memory);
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
     * A booking intent inherits every slot it does not name itself
     * from session memory — sport/city/budget AND date, time and
     * arena (2026-12-15: "book for 6 am 15 dec" then "Lucknow,
     * football, NXT Gen" must keep the date and time). New values
     * in the message always win over remembered ones.
     */
    static BookingIntent mergeBookingWithMemory(BookingIntent bi, ChatMemory memory) {
        if (memory == null) {
            return bi;
        }
        SearchIntent remembered = memory.intent();
        BookingSlots slots = memory.slots() == null ? BookingSlots.empty() : memory.slots();
        SearchIntent search = bi.search();
        String sport = search.sport() != null ? search.sport()
                : slots.sport() != null ? slots.sport()
                : remembered == null ? null : remembered.sport();
        String city = search.city() != null ? search.city()
                : slots.city() != null ? slots.city()
                : remembered == null ? null : remembered.city();
        Double maxPrice = search.maxPrice() != null ? search.maxPrice()
                : slots.maxPrice() != null ? slots.maxPrice()
                : remembered == null ? null : remembered.maxPrice();
        Integer groupSize = search.groupSize() != null ? search.groupSize()
                : slots.groupSize() != null ? slots.groupSize()
                : remembered == null ? null : remembered.groupSize();
        LocalDate date = bi.date() != null ? bi.date() : slots.date();
        LocalTime start = bi.startTime() != null ? bi.startTime() : slots.startTime();
        LocalTime end = bi.endTime() != null ? bi.endTime() : slots.endTime();
        String timeWord = bi.startTime() != null ? null
                : bi.timeWord() != null ? bi.timeWord() : slots.timeWord();
        String namedArena = bi.namedArena() != null ? bi.namedArena()
                : slots.arena() != null ? slots.arena().name() : slots.namedArena();
        return new BookingIntent(new SearchIntent(sport, city, maxPrice, groupSize),
                bi.isBooking(), date, start, end, timeWord, namedArena, bi.invalidTime());
    }

    static boolean isConfirmation(String message) {
        String msg = message == null ? "" : message.trim().toLowerCase();
        return CONFIRM_PATTERN.matcher(msg).matches();
    }

    /** 1-based pick from a numbered list, or null. */
    static Integer parseChoice(String message) {
        Matcher m = CHOICE_PATTERN.matcher(
                message == null ? "" : message.trim().toLowerCase());
        return m.matches() ? Integer.parseInt(m.group(1)) : null;
    }

    /**
     * Plain-text guard for every reply: no markdown bold, no table
     * pipes, no emoji — chat bubbles render text literally, so a
     * markdown table arrives as raw "|" lines (screenshot bug).
     * The deterministic engine owns every reply now; this is the
     * belt-and-braces if any path ever produces markup again.
     */
    static String cleanReply(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            String cleaned = line.replace("**", "").replace("__", "").trim();
            if (cleaned.matches("[|:\\- ]+") && cleaned.contains("-")) {
                continue; // markdown table separator row
            }
            if (cleaned.startsWith("|") && cleaned.endsWith("|")) {
                cleaned = cleaned.substring(1, cleaned.length() - 1)
                        .replace("|", " - ").replaceAll("\\s+", " ").trim();
            }
            cleaned = cleaned.replaceAll(
                    "[\\uD83C-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\uFE0F]", "")
                    .replaceAll(" {2,}", " ").trim();
            out.append(cleaned).append("\n");
        }
        return out.toString().replaceAll("\n{3,}", "\n\n").trim();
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

    /** The answer path. One deterministic voice owns state, booking and policy. */
    public Mono<Answer> answer(String message) {
        return answer(message, null, null);
    }

    public Mono<Answer> answer(String message, Long userId) {
        return answer(message, userId, null);
    }

    /**
     * Session-stateful answer (2026-12-15). Slots given in any
     * earlier turn of this session — sport, city, budget, arena,
     * date, time — are merged forward and never re-asked. A
     * complete multi-turn booking is summarised first and created
     * only when the user confirms ("book", "yes", ...); a complete
     * one-shot booking request still books directly. Groq is no
     * longer in the chat path: alternating LLM/local replies with
     * different memory was the inconsistency Ajey screenshot.
     */
    public Mono<Answer> answer(String message, Long userId, String sessionId) {
        String intent = classifyIntent(message);
        count("arena.ai.chat.requests", "intent", intent);
        Timer.Sample sample = Timer.start(meterRegistry);
        return answerInternal(message, userId, sessionId)
                .map(a -> new Answer(cleanReply(a.text()), true))
                .doFinally(signal -> sample.stop(Timer.builder("arena.ai.chat.latency")
                        .tag("intent", intent)
                        .description("Chat reply latency by intent")
                        .register(meterRegistry)));
    }

    /** Coarse intent label for metrics — never message content. */
    static String classifyIntent(String message) {
        String msg = message == null ? "" : message.toLowerCase();
        if (policyReply(message).isPresent()) {
            return "policy";
        }
        if (isConfirmation(message)) {
            return "confirm";
        }
        if (parseChoice(message) != null) {
            return "choice";
        }
        if (isSameAsLastTime(message)) {
            return "same_as_last";
        }
        BookingIntent parsed = parseBookingIntent(message, LocalDate.now());
        if (parsed.isBooking() || parsed.date() != null || parsed.startTime() != null) {
            return "booking";
        }
        SearchIntent search = parseIntent(message);
        if (search.sport() != null || search.city() != null) {
            return "search";
        }
        return "unknown";
    }

    private void recordFallback(String reason) {
        count("arena.ai.chat.fallbacks", "reason", reason);
    }

    private Mono<Answer> answerInternal(String message, Long userId, String sessionId) {
        Optional<String> policy = policyReply(message);
        if (policy.isPresent()) {
            return Mono.just(new Answer(policy.get(), true));
        }
        String key = sessionKey(userId, sessionId);
        ChatMemory memory = memoryForInstance(userId, sessionId);
        BookingSlots slots = memory == null || memory.slots() == null
                ? BookingSlots.empty() : memory.slots();
        LocalDate today = nowSupplier.get().toLocalDate();
        BookingIntent parsed = parseBookingIntent(message, today);
        // Bare day-of-month while a date is still missing:
        // "tommorw 15" / just "15" after arena+time were given.
        if (parsed.date() == null && slots.date() == null
                && slots.hasBookingDetail() && message != null) {
            Matcher bareDay = Pattern.compile("\\b(\\d{1,2})(?:st|nd|rd|th)?\\b")
                    .matcher(message.toLowerCase());
            while (bareDay.find()) {
                int day = Integer.parseInt(bareDay.group(1));
                // Skip numbers that are a time ("6 am") or budget.
                String rest = message.toLowerCase().substring(bareDay.end());
                if (rest.matches("^\\s*(am|pm|baje|tak|people|log|players).*")) {
                    continue;
                }
                LocalDate date = bareDayOfMonth(day, today);
                if (date != null) {
                    parsed = new BookingIntent(parsed.search(), parsed.isBooking(),
                            date, parsed.startTime(), parsed.endTime(),
                            parsed.timeWord(), parsed.namedArena(),
                            parsed.invalidTime());
                    break;
                }
            }
        }
        // Arena name on any turn, not only booking-verb turns:
        // "lucknow, football nxt gen" pins NXT Gen.
        String named = parsed.namedArena() != null ? parsed.namedArena()
                : extractArenaName(message == null ? "" : message.toLowerCase());
        if (named != null && (!isPlausibleArenaName(named)
                || isConfirmation(message)
                || parseChoice(message) != null)) {
            named = null;
        }
        boolean confirm = isConfirmation(message);
        Integer choice = parseChoice(message);

        // Confirmation of a shown summary creates exactly that hold.
        if (confirm && slots.awaitingConfirmation() && slots.complete()) {
            return confirmBooking(slots, userId, key, memory);
        }
        if (confirm && slots.hasBookingDetail() && !slots.complete()) {
            return Mono.just(new Answer(askMissing(slots), true));
        }

        BookingSlots merged = mergeSlots(slots, parsed, named, choice);
        boolean hadBookingDetail = slots.hasBookingDetail();
        boolean bookingContext = parsed.isBooking() || confirm || choice != null
                || hadBookingDetail || merged.hasBookingDetail();

        if (parsed.isBooking() || (confirm && slots.awaitingConfirmation())) {
            count("arena.ai.booking.intents");
        }
        if (isSameAsLastTime(message) && !hadBookingDetail) {
            return answerSameAsLastTime(parsed, userId);
        }

        if (!bookingContext) {
            return answerSearch(message, userId, key, memory, merged);
        }

        // Past date / past time today: say so, keep the other slots.
        if (merged.date() != null && merged.date().isBefore(today)) {
            BookingSlots cleared = withDateTime(merged, null, merged.startTime(),
                    merged.endTime(), merged.timeWord(), false);
            remember(key, intentOf(cleared), memory == null ? List.of() : memory.arenas(), cleared);
            return Mono.just(new Answer("That date has already passed: "
                    + formatDate(merged.date()) + ". " + knownSummary(cleared)
                    + "Tell me another day — for example, tomorrow ("
                    + formatDate(today.plusDays(1)) + ").", true));
        }
        if (merged.date() != null && merged.date().equals(today)
                && merged.startTime() != null
                && !merged.startTime().isAfter(nowSupplier.get().toLocalTime())) {
            BookingSlots cleared = withDateTime(merged, merged.date(), null, null, null, false);
            remember(key, intentOf(cleared), memory == null ? List.of() : memory.arenas(), cleared);
            return Mono.just(new Answer("That time today has already passed. "
                    + knownSummary(cleared) + "Tell me a later time today, or another day.", true));
        }
        if (parsed.invalidTime()) {
            remember(key, intentOf(merged), memory == null ? List.of() : memory.arenas(), merged);
            return Mono.just(new Answer(
                    "I couldn't work out that time — could you give it like \"6-8pm\" or \"7pm\"? "
                            + knownSummary(merged), true));
        }

        // One-shot complete booking (no prior partial state): book
        // directly, as before — suggested prompts rely on this.
        BookingIntent effective = mergeBookingWithMemory(
                new BookingIntent(parsed.search(), parsed.isBooking(), parsed.date(),
                        parsed.startTime(), parsed.endTime(), parsed.timeWord(),
                        named, parsed.invalidTime()),
                memory);
        if (parsed.isBooking() && !hadBookingDetail && !confirm
                && missingPieces(effective).isEmpty()) {
            return answerBooking(effective, userId, key)
                    .doOnNext(a -> {
                        // Ambiguous pick asked a question and stored
                        // choices — do not wipe them.
                        if (!a.text().contains("Which one?")) {
                            remember(key, effective.search(),
                                    memory == null ? List.of() : memory.arenas(),
                                    BookingSlots.empty());
                        }
                    });
        }

        return resolveAndSummarise(merged, userId, key, memory);
    }

    /** Merges this turn's parsed slots over remembered ones. New values win. */
    static BookingSlots mergeSlots(BookingSlots base, BookingIntent parsed,
            String namedArena, Integer choice) {
        SearchIntent search = parsed.search();
        String sport = search.sport() != null ? search.sport() : base.sport();
        String city = search.city() != null ? search.city() : base.city();
        Double maxPrice = search.maxPrice() != null ? search.maxPrice() : base.maxPrice();
        Integer groupSize = search.groupSize() != null ? search.groupSize() : base.groupSize();
        ArenaSummary arena = base.arena();
        String named = namedArena != null ? namedArena : base.namedArena();
        List<ArenaSummary> choices = base.choices() == null ? List.of() : base.choices();
        if (choice != null && choice >= 1 && choice <= choices.size()) {
            arena = choices.get(choice - 1);
            named = arena.name();
            sport = arena.sport();
            city = arena.city();
            choices = List.of();
        } else if (namedArena != null && arena != null
                && !arena.name().toLowerCase().contains(namedArena.toLowerCase())) {
            arena = null; // user named a different arena
        }
        // Explicit new city/sport with no arena named: old pin no longer fits.
        if (namedArena == null && arena != null
                && ((search.city() != null && !search.city().equalsIgnoreCase(arena.city()))
                        || (search.sport() != null && !search.sport().equals(arena.sport())
                                && !"BOTH".equals(arena.sport())))) {
            arena = null;
            named = null;
        }
        LocalDate date = parsed.date() != null ? parsed.date() : base.date();
        LocalTime start = parsed.startTime() != null ? parsed.startTime() : base.startTime();
        LocalTime end = parsed.endTime() != null ? parsed.endTime() : base.endTime();
        String timeWord = parsed.startTime() != null ? null
                : parsed.timeWord() != null ? parsed.timeWord() : base.timeWord();
        boolean changed = !Objects.equals(date, base.date())
                || !Objects.equals(start, base.startTime())
                || !Objects.equals(arena, base.arena());
        return new BookingSlots(sport, city, maxPrice, groupSize, arena, named,
                date, start, end, timeWord,
                base.awaitingConfirmation() && !changed, choices);
    }

    private static BookingSlots withDateTime(BookingSlots s, LocalDate date,
            LocalTime start, LocalTime end, String timeWord, boolean awaiting) {
        return new BookingSlots(s.sport(), s.city(), s.maxPrice(), s.groupSize(),
                s.arena(), s.namedArena(), date, start, end, timeWord, awaiting,
                s.choices() == null ? List.of() : s.choices());
    }

    private static BookingSlots withArena(BookingSlots s, ArenaSummary arena,
            List<ArenaSummary> choices, boolean awaiting) {
        return new BookingSlots(arena == null ? s.sport() : arena.sport(),
                arena == null ? s.city() : arena.city(), s.maxPrice(), s.groupSize(),
                arena, arena == null ? s.namedArena() : arena.name(),
                s.date(), s.startTime(), s.endTime(), s.timeWord(), awaiting,
                choices == null ? List.of() : choices);
    }

    static SearchIntent intentOf(BookingSlots s) {
        return new SearchIntent(s.sport(), s.city(), s.maxPrice(), s.groupSize());
    }

    /** "Got it: NXT Gen Arena, Monday 15 December 2026, 06:00-07:00. " */
    static String knownSummary(BookingSlots s) {
        List<String> parts = new ArrayList<>();
        if (s.arena() != null) {
            parts.add(s.arena().name());
        } else if (s.sport() != null || s.city() != null) {
            parts.add((s.sport() == null ? "" : s.sport().toLowerCase() + " ")
                    + (s.city() == null ? "" : "in " + s.city()));
        }
        if (s.date() != null) {
            parts.add(formatDate(s.date()));
        }
        if (s.startTime() != null) {
            parts.add(formatSlot(s.startTime(), s.endTime()));
        } else if (s.timeWord() != null) {
            parts.add(s.timeWord());
        }
        return parts.isEmpty() ? "" : "Got it: " + String.join(", ", parts).trim() + ". ";
    }

    /** Asks only for slots not yet known. */
    static String askMissing(BookingSlots s) {
        List<String> missing = new ArrayList<>();
        if (s.arena() == null && s.sport() == null && s.city() == null) {
            missing.add("a sport and city (for example, football in Lucknow)");
        }
        if (s.date() == null) {
            missing.add("a day (for example, tomorrow, or 15 Dec)");
        }
        if (s.startTime() == null && s.timeWord() == null) {
            missing.add("a time (for example, 6am, or 6-8pm)");
        }
        if (missing.isEmpty()) {
            return knownSummary(s) + "Reply \"book\" to confirm.";
        }
        return knownSummary(s) + "I still need " + String.join("; ", missing) + ".";
    }

    /**
     * Booking-context turn: resolve the arena (pin / numbered
     * choices / not found), then either ask for the remaining
     * slots or show a confirmable summary with real availability.
     */
    private Mono<Answer> resolveAndSummarise(BookingSlots slots, Long userId,
            String key, ChatMemory memory) {
        List<ArenaSummary> shown = memory == null ? List.of() : memory.arenas();
        if (slots.arena() != null) {
            return summarise(slots, userId, key, shown);
        }
        if (slots.sport() == null && slots.city() == null && slots.namedArena() == null) {
            remember(key, intentOf(slots), shown, slots);
            return Mono.just(new Answer(askMissing(slots), true));
        }
        return findArenas(intentOf(slots))
                .flatMap(candidates -> {
                    if (slots.namedArena() != null) {
                        List<ArenaSummary> matched = matchArena(slots.namedArena(), candidates);
                        if (matched.size() == 1) {
                            return summarise(withArena(slots, matched.get(0), List.of(), false),
                                    userId, key, candidates);
                        }
                        if (matched.size() > 1) {
                            return Mono.just(choiceReply(slots, matched, key, candidates));
                        }
                        return findArenas(new SearchIntent(null, null, null, null))
                                .flatMap(all -> {
                                    List<ArenaSummary> again =
                                            matchArena(slots.namedArena(), all);
                                    if (again.size() == 1) {
                                        return summarise(
                                                withArena(slots, again.get(0), List.of(), false),
                                                userId, key, all);
                                    }
                                    if (again.size() > 1) {
                                        return Mono.just(choiceReply(slots, again, key, all));
                                    }
                                    BookingSlots cleared = new BookingSlots(
                                            slots.sport(), slots.city(), slots.maxPrice(),
                                            slots.groupSize(), null, null, slots.date(),
                                            slots.startTime(), slots.endTime(), slots.timeWord(),
                                            false, List.of());
                                    remember(key, intentOf(cleared), shown, cleared);
                                    String notFound = isPlausibleArenaName(slots.namedArena())
                                            ? "I couldn't find an arena called \""
                                                    + slots.namedArena() + "\". "
                                                    + knownSummary(cleared)
                                                    + "Check the name on Discover, or tell me "
                                                    + "the city and sport."
                                            : askMissing(cleared);
                                    return Mono.just(new Answer(notFound, true));
                                });
                    }
                    if (candidates.isEmpty()) {
                        remember(key, intentOf(slots), shown, slots);
                        return Mono.just(new Answer(noArenasReply(new BookingIntent(
                                intentOf(slots), true, slots.date(), slots.startTime(),
                                slots.endTime(), slots.timeWord(), null, false)), true));
                    }
                    if (slots.date() == null
                            || (slots.startTime() == null && slots.timeWord() == null)) {
                        // No arena yet and date/time incomplete: show
                        // numbered options and ask for what's missing.
                        List<ArenaSummary> top = rankByPrice(candidates).stream()
                                .limit(5).toList();
                        BookingSlots withChoices = new BookingSlots(slots.sport(), slots.city(),
                                slots.maxPrice(), slots.groupSize(), null, null, slots.date(),
                                slots.startTime(), slots.endTime(), slots.timeWord(),
                                false, top);
                        remember(key, intentOf(withChoices), candidates, withChoices);
                        return Mono.just(new Answer(
                                knownSummary(withChoices) + numberedList(top)
                                        + "\nReply with a number to pick one. "
                                        + askMissing(withChoices), true));
                    }
                    List<ArenaSummary> top = rankByPrice(candidates).stream().limit(5).toList();
                    return Mono.just(choiceReply(slots, top, key, candidates));
                })
                .onErrorResume(e -> Mono.just(new Answer(
                        "Sorry — I couldn't reach the arena list right now. "
                                + knownSummary(slots) + "Please try again.", true)));
    }

    private Answer choiceReply(BookingSlots slots, List<ArenaSummary> options,
            String key, List<ArenaSummary> shown) {
        List<ArenaSummary> top = options.stream().limit(5).toList();
        BookingSlots withChoices = new BookingSlots(slots.sport(), slots.city(),
                slots.maxPrice(), slots.groupSize(), null, slots.namedArena(),
                slots.date(), slots.startTime(), slots.endTime(), slots.timeWord(),
                false, top);
        remember(key, intentOf(withChoices), shown, withChoices);
        return new Answer(knownSummary(withChoices)
                + "Which one?\n" + numberedList(top)
                + "\nReply with the number, or the name.", true);
    }

    static String numberedList(List<ArenaSummary> arenas) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arenas.size(); i++) {
            ArenaSummary a = arenas.get(i);
            sb.append(i + 1).append(". ").append(a.name())
                    .append(" (").append(a.sport().toLowerCase()).append(", ")
                    .append(a.city()).append(") - ").append(money(a.pricePerHour()))
                    .append("/hr, open ").append(a.openTime()).append("-").append(a.closeTime());
            String rating = ratingText(a);
            if (rating != null) {
                sb.append(", ").append(rating);
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /** Arena pinned: ask remaining slots, or availability-checked summary. */
    private Mono<Answer> summarise(BookingSlots slots, Long userId, String key,
            List<ArenaSummary> shown) {
        if (slots.date() == null
                || (slots.startTime() == null && slots.timeWord() == null)) {
            remember(key, intentOf(slots), shown, slots);
            return Mono.just(new Answer(askMissing(slots), true));
        }
        BookingIntent bi = new BookingIntent(intentOf(slots), true, slots.date(),
                slots.startTime(), slots.endTime(), slots.timeWord(),
                slots.arena().name(), false);
        return checkSlot(slots.arena(), bi)
                .map(check -> {
                    if (check.unknown()) {
                        remember(key, intentOf(slots), shown, slots);
                        return new Answer(availabilityUnknownReply(slots.arena(), bi), true);
                    }
                    if (!check.free()) {
                        remember(key, intentOf(slots), shown, slots);
                        return new Answer(nearestSlotReply(check, bi), true);
                    }
                    BookingSlots ready = withDateTime(slots, slots.date(),
                            check.start(), check.end(), null, true);
                    remember(key, intentOf(ready), shown, ready);
                    double total = totalPrice(slots.arena(), check.start(), check.end());
                    String login = userId == null
                            ? "\nYou're not logged in — log in first, then reply \"book\" "
                                    + "and I'll hold it. Your choices are saved."
                            : "\nReply \"book\" to confirm and I'll hold it for 15 minutes "
                                    + "while you pay from My Bookings.";
                    return new Answer("Ready to book: " + slots.arena().name()
                            + " on " + formatDate(slots.date()) + ", "
                            + formatSlot(check.start(), check.end()) + " - "
                            + money(total) + " (" + money(slots.arena().pricePerHour())
                            + "/hr). The slot is free." + login, true);
                });
    }

    /** Confirmation turn: re-check, create the hold, clear booking slots. */
    private Mono<Answer> confirmBooking(BookingSlots slots, Long userId, String key,
            ChatMemory memory) {
        List<ArenaSummary> shown = memory == null ? List.of() : memory.arenas();
        if (userId == null) {
            remember(key, intentOf(slots), shown, slots);
            return Mono.just(new Answer(knownSummary(slots)
                    + "You're not logged in, so I can't hold this yet. Log in, then "
                    + "reply \"book\" — your choices are saved.", true));
        }
        BookingIntent bi = new BookingIntent(intentOf(slots), true, slots.date(),
                slots.startTime(), slots.endTime(), slots.timeWord(),
                slots.arena().name(), false);
        return checkSlot(slots.arena(), bi)
                .flatMap(check -> {
                    if (check.unknown()) {
                        return Mono.just(new Answer(
                                availabilityUnknownReply(slots.arena(), bi), true));
                    }
                    if (!check.free()) {
                        BookingSlots notAwaiting = withDateTime(slots, slots.date(),
                                slots.startTime(), slots.endTime(), slots.timeWord(), false);
                        remember(key, intentOf(notAwaiting), shown, notAwaiting);
                        return Mono.just(new Answer(nearestSlotReply(check, bi), true));
                    }
                    return bookOrDescribe(check, bi, userId)
                            .doOnNext(a -> remember(key, intentOf(slots), shown,
                                    new BookingSlots(slots.sport(), slots.city(),
                                            slots.maxPrice(), slots.groupSize(),
                                            null, null, null, null, null, null,
                                            false, List.of())));
                });
    }

    /** Search turn: deterministic plain-text list, choices remembered. */
    private Mono<Answer> answerSearch(String message, Long userId, String key,
            ChatMemory memory, BookingSlots merged) {
        SearchIntent parsed = parseIntent(message);
        ResolvedIntent resolved = resolveFollowUp(message, parsed, memory);
        if (resolved.noContextReply() != null) {
            recordFallback("no_context");
            return Mono.just(new Answer(resolved.noContextReply(), true));
        }
        SearchIntent intent = resolved.intent();
        return findArenas(intent)
                .map(arenas -> rankForGroup(arenas, intent.groupSize()))
                .map(arenas -> wantsBestRated(message) ? rankByRating(arenas)
                        : wantsCheapest(message) ? rankByPrice(arenas) : arenas)
                .flatMap(arenas -> {
                    BookingSlots slots = new BookingSlots(intent.sport(), intent.city(),
                            intent.maxPrice(), intent.groupSize(), merged.arena(),
                            merged.namedArena(), merged.date(), merged.startTime(),
                            merged.endTime(), merged.timeWord(), false,
                            arenas.stream().limit(5).toList());
                    remember(key, intent, arenas, slots);
                    String note = rankingNote(message, arenas);
                    String context = resolved.contextNote() == null ? note
                            : note == null ? resolved.contextNote()
                            : resolved.contextNote() + "\n" + note;
                    if (arenas.isEmpty()) {
                        recordFallback("empty_search");
                        return findArenas(new SearchIntent(null, null, null, null))
                                .map(all -> new Answer(
                                        formatLocalReply(intent, arenas, context)
                                                + emptySearchSuggestion(intent, all), true));
                    }
                    return Mono.just(new Answer(
                            formatLocalReply(intent, arenas, context), true));
                })
                .onErrorResume(e -> {
                    recordFallback("arena_lookup_error");
                    return Mono.just(new Answer(
                            formatLocalReply(intent, List.of(), resolved.contextNote()), true));
                });
    }

    /**
     * Real arenas from the Arena Service for this intent, cached
     * 60s by city|sport (price filtered after the cache). Empty
     * list on failure — failures are never cached.
     */
    public Mono<List<ArenaSummary>> findArenas(SearchIntent intent) {
        String cacheKey = (intent.city() == null ? "" : intent.city().toLowerCase())
                + "|" + (intent.sport() == null ? "" : intent.sport());
        CachedArenas cached = arenaCache.get(cacheKey);
        if (cached != null && cached.expiresAt().isAfter(Instant.now())) {
            count("arena.ai.arena_cache.hits");
            return Mono.just(filterByPrice(cached.arenas(), intent));
        }
        Mono<List<ArenaSummary>> inFlight = arenaInFlight.get(cacheKey);
        if (inFlight != null) {
            count("arena.ai.arena_cache.hits");
            return inFlight.map(arenas -> filterByPrice(arenas, intent));
        }
        count("arena.ai.arena_cache.misses");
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
        Mono<List<ArenaSummary>> fetch = arenaClient.get()
                .uri(uri.toString())
                .retrieve()
                .bodyToFlux(ArenaSummary.class)
                .collectList()
                .timeout(Duration.ofSeconds(3))
                .doOnNext(arenas -> arenaCache.put(cacheKey,
                        new CachedArenas(List.copyOf(arenas),
                                Instant.now().plus(arenaCacheTtl))))
                .cache();
        arenaInFlight.put(cacheKey, fetch);
        return fetch
                .doFinally(signal -> arenaInFlight.remove(cacheKey, fetch))
                .map(arenas -> filterByPrice(arenas, intent))
                .onErrorResume(e -> {
                    log.warn("Arena Service lookup failed: {}", e.getMessage());
                    recordFallback("arena_lookup_error");
                    return Mono.just(List.of());
                });
    }

    private static List<ArenaSummary> filterByPrice(List<ArenaSummary> arenas,
            SearchIntent intent) {
        if (intent.maxPrice() == null) {
            return arenas;
        }
        return arenas.stream()
                .filter(a -> a.pricePerHour() <= intent.maxPrice())
                .toList();
    }

    /** Booked slots with a short TTL cache; evicted on hold creation. */
    private Mono<List<BookedSlot>> bookedSlotsCached(Long arenaId, LocalDate date) {
        String key = arenaId + ":" + date;
        CachedSlots cached = availabilityCache.get(key);
        if (cached != null && cached.expiresAt().isAfter(Instant.now())) {
            count("arena.ai.availability_cache.hits");
            return Mono.just(cached.slots());
        }
        count("arena.ai.availability_cache.misses");
        return bookingClient.getBookedSlots(arenaId, date)
                .doOnNext(slots -> availabilityCache.put(key,
                        new CachedSlots(List.copyOf(slots),
                                Instant.now().plus(availabilityCacheTtl))));
    }

    private void evictAvailability(Long arenaId, LocalDate date) {
        availabilityCache.remove(arenaId + ":" + date);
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
        sb.append(numberedList(arenas));
        String groupNote = groupSizeNote(intent, arenas);
        if (groupNote != null) {
            sb.append("\n\n").append(groupNote);
        }
        sb.append("\n\nReply with a number to pick one, then tell me a date "
                + "and time and I can hold the slot for you.");
        return sb.toString();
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
            return answerBooking(pinned, userId, null);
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
        String lead = "Last time you booked " + arena.name() + " in " + arena.city()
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
                        sb.append("\n- ").append(other.name()).append(" (")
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
    // booking-service, user id from the verified token) — but since
    // slice 1 it is a PENDING hold, not a confirmation. The reply
    // says so plainly, gives the booking id, and tells the user to
    // complete the payment from My Bookings within 15 minutes; it
    // never claims the slot is "booked". A logged-out user is told
    // plainly they are not logged in, shown exactly what would be
    // booked, and pointed at Login / the detail page's "Book a
    // slot" button. If availability cannot be checked, nothing is
    // booked and the reply says so.
    // ------------------------------------------------------------------

    private Mono<Answer> answerBooking(BookingIntent bi, Long userId, String key) {
        LocalDate today = nowSupplier.get().toLocalDate();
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
                    // Ambiguous named arena: ask, never guess-book.
                    if (bi.namedArena() != null && resolved.arenas().size() > 1) {
                        BookingSlots slots = new BookingSlots(bi.search().sport(),
                                bi.search().city(), bi.search().maxPrice(),
                                bi.search().groupSize(), null, bi.namedArena(),
                                bi.date(), bi.startTime(), bi.endTime(),
                                bi.timeWord(), false, List.of());
                        if (key != null) {
                            return Mono.just(choiceReply(slots, resolved.arenas(),
                                    key, resolved.arenas()));
                        }
                        return Mono.just(new Answer("Which one?\n"
                                + numberedList(resolved.arenas())
                                + "\nReply with the name.", true));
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
                        if (!isPlausibleArenaName(bi.namedArena())) {
                            return new Candidates(candidates, null);
                        }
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
                return bookedSlotsCached(arena.id(), bi.date())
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
        return bookedSlotsCached(arena.id(), bi.date())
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
                .map(created -> {
                    count("arena.ai.booking.holds_created");
                    evictAvailability(arena.id(), bi.date());
                    return new Answer(
                            bookingConfirmationReply(arena, bi, check, created, total), true);
                })
                .onErrorResume(BookingClient.SlotTakenException.class, e -> {
                    evictAvailability(arena.id(), bi.date());
                    recordFallback("slot_taken");
                    // Raced: someone took it between the check and
                    // the booking — re-check once and offer the
                    // nearest free slot instead of claiming success.
                    return checkSlot(arena, bi)
                            .map(recheck -> new Answer(slotTakenReply(recheck, bi), true))
                            .onErrorResume(e2 -> Mono.just(new Answer(
                                    "That slot was just taken by someone else. Please try another "
                                            + "time, or use the \"Book a slot\" button on the arena's page "
                                            + "to see what's free.",
                                    true)));
                })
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
     *  state and can check it under My Bookings. A null status is
     *  omitted rather than printed as "null". (§13 D)
     *
     *  Since slice 1 a new booking is a PENDING hold, not a
     *  confirmation: the reply says the slot is HELD for 15 minutes
     *  and the user must pay from My Bookings to confirm it. It never
     *  says "Booked!" — claiming a booking before payment would be
     *  the AI bypassing payment. */
    static String bookingConfirmationReply(ArenaSummary arena, BookingIntent bi,
            SlotCheck check, BookingClient.CreatedBooking created, double total) {
        String status = created.status() == null ? "" : ", status " + created.status();
        return "Held for you! " + arena.name() + " on " + formatDate(bi.date()) + ", "
                + formatSlot(check.start(), check.end()) + " — "
                + money(created.totalPrice() == null ? total : created.totalPrice())
                + " (booking #" + created.id() + status + "). The slot is held for "
                + "15 minutes — please complete the payment from My Bookings to confirm it. "
                + "If the hold expires before you pay, the slot is released and you'll "
                + "need to book it again.";
    }

    static String formatSlot(LocalTime start, LocalTime end) {
        return start.format(TIME_FMT) + "-" + end.format(TIME_FMT);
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
     * format", never as a guessed capacity. {@code rating} /
     * {@code reviewCount} are the real Google Places values the
     * Arena Service stores (null = no rating on record, never 0);
     * they drive the "best rated" ranking and the ★ line in
     * replies. Jackson maps them from the Arena DTO's
     * rating/reviewCount fields by name.
     */
    public record ArenaSummary(
            Long id,
            String name,
            String city,
            String sport,
            double pricePerHour,
            String openTime,
            String closeTime,
            String facilities,
            Double rating,
            Integer reviewCount) {

        /** Arenas without rating data (older callers/tests). */
        public ArenaSummary(Long id, String name, String city, String sport,
                double pricePerHour, String openTime, String closeTime,
                String facilities) {
            this(id, name, city, sport, pricePerHour, openTime, closeTime,
                    facilities, null, null);
        }
    }
}
