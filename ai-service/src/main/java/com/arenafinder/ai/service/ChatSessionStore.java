package com.arenafinder.ai.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Chat session memory: slots remembered across turns, Redis-backed
 * with in-memory fallback. Extracted from AiRecommendationService
 * 2026-12-15 without behaviour change.
 */
@Slf4j
final class ChatSessionStore {

    private static final Pattern CONFIRM_PATTERN = Pattern.compile(
            "^(book|book it|book that|book this|confirm|confirm it|yes|yeah|yep|ok|okay|sure|go ahead|do it|lock it|lock it in|reserve|reserve it|haan|han|theek hai|thik hai|pakka|kar do|kardo|book kar do|book kardo|haan book kar do)[.! ]*$");
    private static final Pattern CHOICE_PATTERN = Pattern.compile(
            "^(?:option\\s*)?([1-9])\\.?$");

    private final ConcurrentHashMap<String, AiRecommendationService.ChatMemory> sessions =
            new ConcurrentHashMap<>();
    private final ObjectMapper sessionMapper = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final Duration sessionTtl;
    private MeterRegistry meterRegistry;
    private StringRedisTemplate redisTemplate;

    ChatSessionStore(Duration sessionTtl, MeterRegistry meterRegistry,
                     StringRedisTemplate redisTemplate) {
        this.sessionTtl = sessionTtl;
        this.meterRegistry = meterRegistry;
        this.redisTemplate = redisTemplate;
    }

    void setMeterRegistry(MeterRegistry registry) {
        this.meterRegistry = registry;
    }

    void setRedisTemplate(StringRedisTemplate template) {
        this.redisTemplate = template;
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

    AiRecommendationService.ChatMemory memoryForInstance(Long userId) {
        return memoryForInstance(userId, null);
    }

    AiRecommendationService.ChatMemory memoryForInstance(Long userId, String sessionId) {
        String key = sessionKey(userId, sessionId);
        if (key == null) {
            return null;
        }
        AiRecommendationService.ChatMemory memory = sessions.get(key);
        if (memory == null) {
            memory = redisGet(key);
            if (memory != null) {
                sessions.put(key, memory);
            }
        }
        if (memory == null && userId != null && sessionId != null && !sessionId.isBlank()) {
            // Adopt slots gathered while logged out in this session.
            String anonKey = sessionKey(null, sessionId);
            AiRecommendationService.ChatMemory anon = sessions.remove(anonKey);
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
    private AiRecommendationService.ChatMemory redisGet(String key) {
        if (redisTemplate == null || key == null) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().get("arena:ai:session:" + key);
            if (json == null) {
                return null;
            }
            meterRegistry.counter("arena.ai.session.redis_hits").increment();
            return sessionMapper.readValue(json, AiRecommendationService.ChatMemory.class);
        } catch (Exception e) {
            log.warn("Redis session read failed, using memory: {}", e.getMessage());
            meterRegistry.counter("arena.ai.session.redis_errors").increment();
            return null;
        }
    }

    private void redisPut(String key, AiRecommendationService.ChatMemory memory) {
        if (redisTemplate == null || key == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set("arena:ai:session:" + key,
                    sessionMapper.writeValueAsString(memory), sessionTtl);
        } catch (Exception e) {
            log.warn("Redis session write failed, memory only: {}", e.getMessage());
            meterRegistry.counter("arena.ai.session.redis_errors").increment();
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

    void remember(Long userId, AiRecommendationService.SearchIntent intent, List<AiRecommendationService.ArenaSummary> arenas) {
        remember(sessionKey(userId, null), intent, arenas, null);
    }

    void remember(String key, AiRecommendationService.SearchIntent intent, List<AiRecommendationService.ArenaSummary> arenas,
            AiRecommendationService.BookingSlots slots) {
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
        AiRecommendationService.BookingSlots keep = slots;
        if (keep == null) {
            AiRecommendationService.ChatMemory old = sessions.get(key);
            keep = old == null ? AiRecommendationService.BookingSlots.empty() : old.slots();
        }
        AiRecommendationService.ChatMemory memory = new AiRecommendationService.ChatMemory(intent,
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
    static AiRecommendationService.ResolvedIntent resolveFollowUp(String message, AiRecommendationService.SearchIntent parsed, AiRecommendationService.ChatMemory memory) {
        String msg = message == null ? "" : message.toLowerCase();
        boolean bareFollowUp = parsed.sport() == null && parsed.city() == null
                && parsed.maxPrice() == null && parsed.groupSize() == null
                && IntentParser.BARE_FOLLOW_UP_PATTERN.matcher(msg).find();
        if (bareFollowUp && memory == null) {
            return new AiRecommendationService.ResolvedIntent(parsed, null,
                    "I don't have a previous search to build on yet — tell me what you're "
                            + "looking for, for example \"football turf in Lucknow under 600\".");
        }
        if (memory == null) {
            return new AiRecommendationService.ResolvedIntent(parsed, null, null);
        }
        AiRecommendationService.SearchIntent remembered = memory.intent();
        boolean cheaper = msg.contains("cheaper");
        Double maxPrice = parsed.maxPrice();
        String note = null;
        if (cheaper && maxPrice == null && memory.arenas() != null && !memory.arenas().isEmpty()) {
            double cheapest = memory.arenas().stream()
                    .mapToDouble(AiRecommendationService.ArenaSummary::pricePerHour).min().orElse(0);
            // Strictly cheaper than the cheapest shown before.
            maxPrice = Math.max(0, cheapest - 1);
            note = "Cheaper than the " + ReplyFormatter.money(cheapest) + " I showed you before";
        } else if (cheaper && maxPrice == null) {
            return new AiRecommendationService.ResolvedIntent(parsed, null,
                    "I don't have a previous list to find cheaper options from — tell me the "
                            + "sport and city, for example \"football turf in Lucknow under 600\".");
        }
        String sport = parsed.sport() != null ? parsed.sport() : remembered.sport();
        String city = parsed.city() != null ? parsed.city() : remembered.city();
        if (maxPrice == null) {
            maxPrice = remembered.maxPrice();
        }
        Integer groupSize = parsed.groupSize() != null ? parsed.groupSize() : remembered.groupSize();
        AiRecommendationService.SearchIntent effective = new AiRecommendationService.SearchIntent(sport, city, maxPrice, groupSize);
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
        return new AiRecommendationService.ResolvedIntent(effective, note, null);
    }

    /**
     * A booking intent inherits every slot it does not name itself
     * from session memory — sport/city/budget AND date, time and
     * arena (2026-12-15: "book for 6 am 15 dec" then "Lucknow,
     * football, NXT Gen" must keep the date and time). New values
     * in the message always win over remembered ones.
     */
    static AiRecommendationService.BookingIntent mergeBookingWithMemory(AiRecommendationService.BookingIntent bi, AiRecommendationService.ChatMemory memory) {
        if (memory == null) {
            return bi;
        }
        AiRecommendationService.SearchIntent remembered = memory.intent();
        AiRecommendationService.BookingSlots slots = memory.slots() == null ? AiRecommendationService.BookingSlots.empty() : memory.slots();
        AiRecommendationService.SearchIntent search = bi.search();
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
        return new AiRecommendationService.BookingIntent(new AiRecommendationService.SearchIntent(sport, city, maxPrice, groupSize),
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
}
