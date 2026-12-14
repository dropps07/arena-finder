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
 *    State, booking and policy are deterministic. Groq, when a key
 *    is configured, only rephrases search replies (GroqPhraser,
 *    number-preservation validated, deterministic fallback).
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
 *    confirmation. No Groq key is needed to book, and a
 *    deterministic reply is never labelled as Groq (fallback=true;
 *    Groq-phrased search replies carry fallback=false).
 *
 * 3. REMEMBER (CHANGES.md §13 B): the last search intent
 *    (sport/city/max price/group size) and the last recommended
 *    arena list are kept per user, so follow-ups work — "cheaper
 *    ones?", "what about Pune?", "any badminton there?". Memory
 *    is keyed by the user id the gateway derived from the verified
 *    JWT, never by anything the client sends, so one user's
 *    context can never leak into another user's chat. Logged-out
 *    chat is optional-auth at the gateway (describe-only, slots
 *    keyed by session id, adopted on login). Memory is Redis-backed
 *    with an in-memory fallback (ChatSessionStore).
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








    // Confirmation of a pending booking summary. Deliberately
    // whole-message (after trimming punctuation) so "yes, but
    // cheaper" or "book a badminton court" never confirm by accident.

    // --- Booking-intent parsing -------------------------------------




    private final WebClient arenaClient;
    private final BookingClient bookingClient;
    private MeterRegistry meterRegistry;
    private StringRedisTemplate redisTemplate;
    private final Duration arenaCacheTtl;
    private final Duration availabilityCacheTtl;
    private final Duration sessionTtl;

    private final ChatSessionStore sessionStore;
    private GroqPhraser groqPhraser;

    void setGroqPhraser(GroqPhraser phraser) {
        this.groqPhraser = phraser;
    }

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
            () -> java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));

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
        this.groqPhraser = new GroqPhraser(webClientBuilder, groqApiKey, groqModel);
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
        this.groqPhraser = new GroqPhraser(webClientBuilder, groqApiKey, groqModel);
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
        this.sessionStore = new ChatSessionStore(sessionTtl, meterRegistry, redisTemplate);
        this.arenaCacheTtl = arenaCacheTtl;
        this.availabilityCacheTtl = availabilityCacheTtl;
        this.sessionTtl = sessionTtl;
    }

    // Test hooks (metrics registry / fake Redis).
    void setMeterRegistry(MeterRegistry registry) {
        this.meterRegistry = registry;
        this.sessionStore.setMeterRegistry(registry);
    }

    void setRedisTemplate(StringRedisTemplate template) {
        this.redisTemplate = template;
        this.sessionStore.setRedisTemplate(template);
    }

    MeterRegistry meterRegistry() {
        return meterRegistry;
    }

    private void count(String name, String... tags) {
        meterRegistry.counter(name, tags).increment();
    }

    public static SearchIntent parseIntent(String message) {
        return IntentParser.parseIntent(message);
    }

    static Double parseMaxPrice(String msg) {
        return IntentParser.parseMaxPrice(msg);
    }

    static Integer parseGroupSize(String msg) {
        return IntentParser.parseGroupSize(msg);
    }

    // ------------------------------------------------------------------
    // Group size — ranking by the real "<n>-a-side" formats in an
    // arena's facilities. Pure functions — unit-testable.
    // ------------------------------------------------------------------

    static List<Integer> parseFormats(String facilities) {
        return IntentParser.parseFormats(facilities);
    }

    static Integer bestFormatForGroup(List<Integer> formats, int groupSize) {
        return IntentParser.bestFormatForGroup(formats, groupSize);
    }

    static List<ArenaSummary> rankForGroup(List<ArenaSummary> arenas, Integer groupSize) {
        return IntentParser.rankForGroup(arenas, groupSize);
    }

    static String groupSizeNote(SearchIntent intent, List<ArenaSummary> arenas) {
        return IntentParser.groupSizeNote(intent, arenas);
    }

    // ------------------------------------------------------------------
    // Booking intents — date / time / arena-name parsing (all pure).
    // Dates are ALWAYS resolved against the `today` passed in, never
    // hardcoded: "this Saturday" on Thu 2026-11-12 is Sat 2026-11-14.
    // ------------------------------------------------------------------

    public static BookingIntent parseBookingIntent(String message, LocalDate today) {
        return IntentParser.parseBookingIntent(message, today);
    }

    static LocalDate parseDate(String msg, LocalDate today) {
        return IntentParser.parseDate(msg, today);
    }

    static LocalDate bareDayOfMonth(int day, LocalDate today) {
        return IntentParser.bareDayOfMonth(day, today);
    }

    static boolean isPlausibleArenaName(String named) {
        return IntentParser.isPlausibleArenaName(named);
    }

    private static int monthNumber(String name) {
        return IntentParser.monthNumber(name);
    }

    private static int weekdayNumber(String name) {
        return IntentParser.weekdayNumber(name);
    }

    static TimeParse parseTime(String msg) {
        return IntentParser.parseTime(msg);
    }

    private static String meridiemFor(String dayPart) {
        return IntentParser.meridiemFor(dayPart);
    }

    private static TimeParse rangeResult(String h1, String m1, String mer1,
            String h2, String m2, String mer2) {
        return IntentParser.rangeResult(h1, m1, mer1, h2, m2, mer2);
    }

    private static int to24Hour(String hour) {
        return IntentParser.to24Hour(hour);
    }

    private static LocalTime toTime(String hour, String minute, String meridiem) {
        return IntentParser.toTime(hour, minute, meridiem);
    }

    static String extractArenaName(String msg) {
        return IntentParser.extractArenaName(msg);
    }

    static List<ArenaSummary> matchArena(String hint, List<ArenaSummary> arenas) {
        return IntentParser.matchArena(hint, arenas);
    }

    private static String compactName(String name) {
        return IntentParser.compactName(name);
    }

    static int editDistance(String a, String b) {
        return IntentParser.editDistance(a, b);
    }

    // ------------------------------------------------------------------
    // Availability — pure functions over real booked intervals.
    // ------------------------------------------------------------------

    static int toMinutes(LocalTime t) {
        return IntentParser.toMinutes(t);
    }

    public static boolean isSlotFree(List<BookedSlot> booked, LocalTime start, LocalTime end,
            LocalTime open, LocalTime close) {
        return IntentParser.isSlotFree(booked, start, end, open, close);
    }

    public static LocalTime[] resolveWordSlot(String word, ArenaSummary arena) {
        return IntentParser.resolveWordSlot(word, arena);
    }

    public static LocalTime findNearestFreeSlot(ArenaSummary arena, List<BookedSlot> booked,
            LocalTime preferredStart, int durationMinutes) {
        return IntentParser.findNearestFreeSlot(arena, booked, preferredStart, durationMinutes);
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
        return PolicyReplies.isSameAsLastTime(message);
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

    static Optional<String> policyReply(String message) {
        return PolicyReplies.policyReply(message);
    }

    // ------------------------------------------------------------------
    // Ranking (2026-12-15): "best rated" / "cheapest" requests.
    // ------------------------------------------------------------------

    static boolean wantsBestRated(String message) {
        return PolicyReplies.wantsBestRated(message);
    }

    static boolean wantsCheapest(String message) {
        return PolicyReplies.wantsCheapest(message);
    }

    static List<ArenaSummary> rankByRating(List<ArenaSummary> arenas) {
        return PolicyReplies.rankByRating(arenas);
    }

    static List<ArenaSummary> rankByPrice(List<ArenaSummary> arenas) {
        return PolicyReplies.rankByPrice(arenas);
    }

    static String rankingNote(String message, List<ArenaSummary> arenas) {
        return PolicyReplies.rankingNote(message, arenas);
    }

    static String ratingText(ArenaSummary arena) {
        return PolicyReplies.ratingText(arena);
    }

    static String emptySearchSuggestion(SearchIntent intent, List<ArenaSummary> all) {
        return PolicyReplies.emptySearchSuggestion(intent, all);
    }
    static String sessionKey(Long userId, String sessionId) {
        return ChatSessionStore.sessionKey(userId, sessionId);
    }

    private ChatMemory memoryForInstance(Long userId, String sessionId) {
        return sessionStore.memoryForInstance(userId, sessionId);
    }

    private void remember(String key, SearchIntent intent, List<ArenaSummary> arenas,
            BookingSlots slots) {
        sessionStore.remember(key, intent, arenas, slots);
    }

    static ResolvedIntent resolveFollowUp(String message, SearchIntent parsed, ChatMemory memory) {
        return ChatSessionStore.resolveFollowUp(message, parsed, memory);
    }

    static BookingIntent mergeBookingWithMemory(BookingIntent bi, ChatMemory memory) {
        return ChatSessionStore.mergeBookingWithMemory(bi, memory);
    }

    static boolean isConfirmation(String message) {
        return ChatSessionStore.isConfirmation(message);
    }

    static Integer parseChoice(String message) {
        return ChatSessionStore.parseChoice(message);
    }

    static Optional<BookingClient.PastBooking> mostRecentBooking(
            List<BookingClient.PastBooking> bookings) {
        return ChatSessionStore.mostRecentBooking(bookings);
    }

    static String cleanReply(String text) {
        return ReplyFormatter.cleanReply(text);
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
                .map(a -> new Answer(cleanReply(a.text()), a.fallback()))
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
        BookingIntent parsed = parseBookingIntent(message, LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")));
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

    static String knownSummary(BookingSlots s) {
        return ReplyFormatter.knownSummary(s);
    }

    static String askMissing(BookingSlots s) {
        return ReplyFormatter.askMissing(s);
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
        return ReplyFormatter.numberedList(arenas);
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
                    String deterministic = formatLocalReply(intent, arenas, context);
                    if (groqPhraser == null) {
                        return Mono.just(new Answer(deterministic, true));
                    }
                    return groqPhraser.phrase(message, deterministic)
                            .map(phrased -> phrased
                                    .map(text -> new Answer(text, false))
                                    .orElseGet(() -> new Answer(deterministic, true)));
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

    public static String formatLocalReply(SearchIntent intent, List<ArenaSummary> arenas) {
        return ReplyFormatter.formatLocalReply(intent, arenas);
    }

    public static String formatLocalReply(SearchIntent intent, List<ArenaSummary> arenas,
            String contextNote) {
        return ReplyFormatter.formatLocalReply(intent, arenas, contextNote);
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
        LocalTime open = LocalTime.parse(arena.openTime(), ReplyFormatter.TIME_FMT);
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
        LocalTime open = LocalTime.parse(arena.openTime(), ReplyFormatter.TIME_FMT);
        LocalTime close = LocalTime.parse(arena.closeTime(), ReplyFormatter.TIME_FMT);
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
        return ReplyFormatter.wordExplanation(word);
    }

    static String formatDate(LocalDate date) {
        return ReplyFormatter.formatDate(date);
    }

    static String bookingConfirmationReply(ArenaSummary arena, BookingIntent bi,
            SlotCheck check, BookingClient.CreatedBooking created, double total) {
        return ReplyFormatter.bookingConfirmationReply(arena, bi, check, created, total);
    }

    static String formatSlot(LocalTime start, LocalTime end) {
        return ReplyFormatter.formatSlot(start, end);
    }

    static String money(double value) {
        return ReplyFormatter.money(value);
    }

    static double totalPrice(ArenaSummary arena, LocalTime start, LocalTime end) {
        return ReplyFormatter.totalPrice(arena, start, end);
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
