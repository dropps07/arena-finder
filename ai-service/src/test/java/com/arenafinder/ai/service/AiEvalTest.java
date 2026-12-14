package com.arenafinder.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import com.arenafinder.ai.service.AiRecommendationService.ArenaSummary;
import com.arenafinder.ai.service.AiRecommendationService.SearchIntent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;

/**
 * Domain eval set (2026-12-15): 58 chat flows in ai-evals.jsonl —
 * search, one-shot and multi-turn booking, policy, Hinglish,
 * typos/fuzzy names, ambiguous picks, past dates, logged-out and
 * empty results. Runs in mvn test / CI with mocked downstream
 * services; asserts reply content, booking calls (arena/date/time)
 * and plain-text replies (no markdown, no emoji) on every turn.
 * Also covers the arena cache, metrics and Redis session fallback.
 */
@DisplayName("AI evals + cache + metrics")
class AiEvalTest {

    private static final List<ArenaSummary> ARENAS = List.of(
            new ArenaSummary(11L, "NXT Gen Arena", "Lucknow", "FOOTBALL", 700.0,
                    "05:00", "23:59", "5-a-side", 4.5, 65),
            new ArenaSummary(12L, "PrimePlay", "Lucknow", "FOOTBALL", 800.0,
                    "06:00", "23:00", "6-a-side", 5.0, 58),
            new ArenaSummary(16L, "Prime Turf", "Lucknow", "FOOTBALL", 750.0,
                    "06:00", "23:00", "6-a-side", 4.2, 40),
            new ArenaSummary(13L, "Victory Vault Turf", "Lucknow", "FOOTBALL", 850.0,
                    "06:00", "23:00", "7-a-side", 5.0, 67),
            new ArenaSummary(15L, "Babu Banarasi Das UP Badminton Academy", "Lucknow",
                    "BADMINTON", 400.0, "06:00", "22:00", null, 4.1, 308),
            new ArenaSummary(21L, "Forza Football", "Pune", "FOOTBALL", 450.0,
                    "06:00", "22:30", "6-a-side", 4.85, 67),
            new ArenaSummary(22L, "Smash Court", "Pune", "BADMINTON", 350.0,
                    "07:00", "21:00", null, 4.3, 90),
            new ArenaSummary(31L, "Whitefield United Sports Arena", "Bangalore",
                    "FOOTBALL", 1450.0, "00:00", "23:59", "7-a-side", 4.6, 120),
            new ArenaSummary(32L, "Karnataka Badminton Association", "Bangalore",
                    "BADMINTON", 400.0, "06:00", "22:00", null, 4.75, 67),
            new ArenaSummary(41L, "Sports Arena Mumbai", "Mumbai", "BOTH", 800.0,
                    "05:00", "23:00", "6-a-side", 4.4, 200),
            new ArenaSummary(51L, "City Badminton Hall", "Varanasi", "BADMINTON",
                    300.0, "07:00", "21:00", null, 4.0, 50));

    private AiRecommendationService serviceWith(BookingClient bookingClient) {
        AiRecommendationService service = new AiRecommendationService(
                WebClient.builder(), "", "openai/gpt-oss-20b",
                "http://localhost:8082", bookingClient) {
            @Override
            public Mono<List<ArenaSummary>> findArenas(SearchIntent intent) {
                return Mono.just(ARENAS.stream()
                        .filter(a -> intent.city() == null
                                || intent.city().equalsIgnoreCase(a.city()))
                        .filter(a -> intent.sport() == null
                                || intent.sport().equals(a.sport())
                                || "BOTH".equals(a.sport()))
                        .filter(a -> intent.maxPrice() == null
                                || a.pricePerHour() <= intent.maxPrice())
                        .toList());
            }
        };
        service.setNowSupplier(() -> java.time.LocalDateTime.of(2026, 12, 15, 10, 0));
        return service;
    }

    private BookingClient bookingMock() {
        BookingClient client = org.mockito.Mockito.mock(BookingClient.class);
        org.mockito.Mockito.when(client.getBookedSlots(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(Mono.just(List.of()));
        org.mockito.Mockito.when(client.createBooking(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(inv -> Mono.just(new BookingClient.CreatedBooking(
                        500L, inv.getArgument(0), inv.getArgument(4),
                        inv.getArgument(1).toString(),
                        inv.getArgument(2).toString(), inv.getArgument(3).toString(),
                        "PENDING", 700.0, "UNPAID", null)));
        return client;
    }

    @Test
    @DisplayName("58-flow domain eval set passes, plain text every turn")
    void evalSet_50Flows() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        int flows = 0;
        int turns = 0;
        long started = System.nanoTime();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/ai-evals.jsonl"),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode flow = mapper.readTree(line);
                flows++;
                BookingClient bookingClient = bookingMock();
                AiRecommendationService service = serviceWith(bookingClient);
                Long userId = flow.get("userId").isNull() ? null : flow.get("userId").asLong();
                String last = "";
                for (JsonNode turn : flow.get("turns")) {
                    turns++;
                    last = service.answer(turn.asText(), userId,
                            "eval-" + flow.get("id").asText()).block().text();
                    assertThat(last).as(flow.get("id").asText())
                            .doesNotContain("**", "|");
                    assertThat(last.codePoints().anyMatch(cp -> cp > 0xFFFF
                            || (cp >= 0x2600 && cp <= 0x27BF && cp != 0x2605)))
                            .as("no emoji in %s: %s", flow.get("id").asText(), last)
                            .isFalse();
                }
                for (JsonNode expected : flow.get("expectContains")) {
                    assertThat(last).as(flow.get("id").asText())
                            .contains(expected.asText());
                }
                int expectedCalls = flow.get("expectBookingCalls").asInt();
                if (expectedCalls == 0) {
                    org.mockito.Mockito.verify(bookingClient, org.mockito.Mockito.never())
                            .createBooking(org.mockito.ArgumentMatchers.anyLong(),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.anyLong());
                } else if (flow.has("expectArenaId")) {
                    org.mockito.Mockito.verify(bookingClient,
                            org.mockito.Mockito.times(expectedCalls))
                            .createBooking(org.mockito.ArgumentMatchers.eq(flow.get("expectArenaId").asLong()),
                                    org.mockito.ArgumentMatchers.eq(
                                            LocalDate.parse(flow.get("expectDate").asText())),
                                    org.mockito.ArgumentMatchers.eq(
                                            LocalTime.parse(flow.get("expectStart").asText())),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.anyLong());
                } else {
                    org.mockito.Mockito.verify(bookingClient,
                            org.mockito.Mockito.times(expectedCalls))
                            .createBooking(org.mockito.ArgumentMatchers.anyLong(),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.anyLong());
                }
            }
        }
        double avgMs = (System.nanoTime() - started) / 1_000_000.0 / turns;
        System.out.printf("AI_EVAL flows=%d turns=%d pass=%d avgReplyMs=%.3f%n",
                flows, turns, flows, avgMs);
        assertThat(flows).isEqualTo(58);
        assertThat(avgMs).isLessThan(100.0);
    }

    @Test
    @DisplayName("Arena list is cached: second identical search makes no HTTP call")
    void arenaCache_secondSearchNoHttp() {
        AtomicInteger httpCalls = new AtomicInteger();
        String json = "[{\"id\":11,\"name\":\"NXT Gen Arena\",\"city\":\"Lucknow\","
                + "\"sport\":\"FOOTBALL\",\"pricePerHour\":700,\"openTime\":\"05:00\","
                + "\"closeTime\":\"23:59\",\"facilities\":\"5-a-side\","
                + "\"rating\":4.5,\"reviewCount\":65}]";
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> {
                    httpCalls.incrementAndGet();
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE,
                                    MediaType.APPLICATION_JSON_VALUE)
                            .body(json)
                            .build());
                });
        AiRecommendationService service = new AiRecommendationService(
                builder, "", "openai/gpt-oss-20b", "http://arena:8082",
                bookingMock());
        SearchIntent intent = new SearchIntent("FOOTBALL", "Lucknow", null, null);
        assertThat(service.findArenas(intent).block()).hasSize(1);
        assertThat(service.findArenas(intent).block()).hasSize(1);
        // Budget change filters the cached list, still no HTTP.
        assertThat(service.findArenas(
                new SearchIntent("FOOTBALL", "Lucknow", 600.0, null)).block())
                .isEmpty();
        assertThat(httpCalls.get()).isEqualTo(1);
        assertThat(service.meterRegistry()
                .counter("arena.ai.arena_cache.hits").count()).isEqualTo(2.0);
        assertThat(service.meterRegistry()
                .counter("arena.ai.arena_cache.misses").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Metrics: intent counters, latency timer, booking conversion inputs")
    void metrics_recorded() {
        AiRecommendationService service = serviceWith(bookingMock());
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        service.setMeterRegistry(registry);
        service.answer("What is your refund policy?", 7L, "m1").block();
        service.answer("football turf in Lucknow", 7L, "m1").block();
        service.answer("book NXT Gen tomorrow 7pm", 7L, "m1").block();
        assertThat(registry.counter("arena.ai.chat.requests",
                "intent", "policy").count()).isEqualTo(1.0);
        assertThat(registry.counter("arena.ai.chat.requests",
                "intent", "search").count()).isEqualTo(1.0);
        assertThat(registry.counter("arena.ai.chat.requests",
                "intent", "booking").count()).isEqualTo(1.0);
        assertThat(registry.find("arena.ai.chat.latency").timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count).sum())
                .isEqualTo(3L);
        assertThat(registry.counter("arena.ai.booking.intents").count()).isEqualTo(1.0);
        assertThat(registry.counter("arena.ai.booking.holds_created").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("Session slots survive via Redis; Redis failure falls back to memory")
    @SuppressWarnings("unchecked")
    void redisSession_roundTripAndFallback() {
        java.util.Map<String, String> store = new java.util.HashMap<>();
        StringRedisTemplate redis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = org.mockito.Mockito.mock(ValueOperations.class);
        org.mockito.Mockito.when(redis.opsForValue()).thenReturn(ops);
        org.mockito.Mockito.doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ops).set(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(java.time.Duration.class));
        org.mockito.Mockito.when(ops.get(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> store.get(inv.getArgument(0)));

        AiRecommendationService first = serviceWith(bookingMock());
        first.setRedisTemplate(redis);
        first.answer("book for tomorrow 7pm", 7L, "redis-1").block();
        assertThat(store).isNotEmpty();

        // New instance (restart): slots come back from Redis.
        AiRecommendationService second = serviceWith(bookingMock());
        second.setRedisTemplate(redis);
        String reply = second.answer("lucknow football nxt gen", 7L, "redis-1")
                .block().text();
        assertThat(reply).contains("Ready to book: NXT Gen Arena", "19:00-20:00");

        // Redis down: chat still works from in-memory state.
        StringRedisTemplate down = org.mockito.Mockito.mock(StringRedisTemplate.class);
        org.mockito.Mockito.when(down.opsForValue())
                .thenThrow(new RuntimeException("redis down"));
        AiRecommendationService third = serviceWith(bookingMock());
        third.setRedisTemplate(down);
        assertThat(third.answer("football turf in Lucknow", 7L, "redis-2")
                .block().text()).contains("NXT Gen Arena");
    }

    @Test
    @DisplayName("Hinglish + fuzzy parsing units")
    void hinglishAndFuzzyUnits() {
        LocalDate tue = LocalDate.of(2026, 12, 15);
        var kal = AiRecommendationService.parseBookingIntent(
                "kal subah 6 baje football turf Lucknow mein book kar do", tue);
        assertThat(kal.date()).isEqualTo(LocalDate.of(2026, 12, 16));
        assertThat(kal.startTime()).isEqualTo(LocalTime.of(6, 0));
        assertThat(kal.isBooking()).isTrue();
        var shaam = AiRecommendationService.parseBookingIntent(
                "parso shaam 7 baje badminton Lucknow", tue);
        assertThat(shaam.date()).isEqualTo(LocalDate.of(2026, 12, 17));
        assertThat(shaam.startTime()).isEqualTo(LocalTime.of(19, 0));
        assertThat(AiRecommendationService.parseIntent("800 tak turf Lucknow")
                .maxPrice()).isEqualTo(800.0);
        assertThat(AiRecommendationService.parseIntent("max 1.5k turf Lucknow")
                .maxPrice()).isEqualTo(1500.0);
        assertThat(AiRecommendationService.parseIntent("hum 10 log hain turf Lucknow")
                .groupSize()).isEqualTo(10);
        assertThat(AiRecommendationService.isConfirmation("haan")).isTrue();
        assertThat(AiRecommendationService.isConfirmation("pakka")).isTrue();
        assertThat(AiRecommendationService.matchArena("nxtgen", ARENAS))
                .extracting(ArenaSummary::id).containsExactly(11L);
        assertThat(AiRecommendationService.matchArena("prime", ARENAS))
                .extracting(ArenaSummary::id).containsExactlyInAnyOrder(12L, 16L);
    }
}
