package com.arenafinder.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;

/**
 * Token-bucket rate limiting — mutable clock, no server, no Redis.
 */
@DisplayName("RateLimitFilter")
class RateLimitFilterTest {

    /** Clock the test can advance by hand. */
    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long startMillis) {
            this.millis = new AtomicLong(startMillis);
        }

        void advanceSeconds(long seconds) {
            millis.addAndGet(seconds * 1000);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    private final MutableClock clock = new MutableClock(1_700_000_000_000L);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    // Burst 3, refill 1/sec.
    private final RateLimitFilter filter = new RateLimitFilter(3, 1.0, clock, registry);

    private GatewayFilterChain chain() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());
        return chain;
    }

    private MockServerWebExchange exchange(String path, String userId, String ip) {
        MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.get(path)
                .remoteAddress(new InetSocketAddress(ip, 12345));
        if (userId != null) {
            builder.header("X-User-Id", userId);
        }
        return MockServerWebExchange.from(builder.build());
    }

    @Test
    @DisplayName("Under the limit requests pass; over it they get 429 + Retry-After")
    void overLimit_returns429WithRetryAfter() {
        GatewayFilterChain chain = chain();

        for (int i = 0; i < 3; i++) {
            MockServerWebExchange ok = exchange("/bookings/my", "7", "1.2.3.4");
            filter.filter(ok, chain).block();
            assertThat(ok.getResponse().getStatusCode()).isNull();
        }

        MockServerWebExchange limited = exchange("/bookings/my", "7", "1.2.3.4");
        filter.filter(limited, chain).block();

        assertThat(limited.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("1");
        verify(chain, times(3)).filter(any());
        assertThat(registry.counter("arena.gateway.rate_limit.rejected").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Limits are independent per user and per IP")
    void limitsIndependentPerKey() {
        GatewayFilterChain chain = chain();
        for (int i = 0; i < 3; i++) {
            filter.filter(exchange("/bookings/my", "7", "1.2.3.4"), chain).block();
        }
        // User 7 exhausted; user 8 (same IP) and anonymous other IP still pass.
        MockServerWebExchange otherUser = exchange("/bookings/my", "8", "1.2.3.4");
        filter.filter(otherUser, chain).block();
        assertThat(otherUser.getResponse().getStatusCode()).isNull();

        MockServerWebExchange anon = exchange("/arenas", null, "5.6.7.8");
        filter.filter(anon, chain).block();
        assertThat(anon.getResponse().getStatusCode()).isNull();
    }

    @Test
    @DisplayName("Tokens refill over time: after waiting, requests pass again")
    void refill_allowsAgain() {
        GatewayFilterChain chain = chain();
        for (int i = 0; i < 3; i++) {
            filter.filter(exchange("/bookings/my", "7", "1.2.3.4"), chain).block();
        }
        MockServerWebExchange limited = exchange("/bookings/my", "7", "1.2.3.4");
        filter.filter(limited, chain).block();
        assertThat(limited.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        clock.advanceSeconds(2); // 2 tokens back
        MockServerWebExchange ok = exchange("/bookings/my", "7", "1.2.3.4");
        filter.filter(ok, chain).block();
        assertThat(ok.getResponse().getStatusCode()).isNull();
        assertThat(ok.getResponse().getHeaders().getFirst("X-RateLimit-Remaining"))
                .isEqualTo("1");
    }

    @Test
    @DisplayName("Health probes are never rate limited")
    void healthProbes_exempt() {
        GatewayFilterChain chain = chain();
        for (int i = 0; i < 10; i++) {
            MockServerWebExchange health = exchange("/actuator/health/readiness", null, "1.2.3.4");
            filter.filter(health, chain).block();
            assertThat(health.getResponse().getStatusCode()).isNull();
        }
        verify(chain, times(10)).filter(any());
    }

    @Test
    @DisplayName("Auth endpoints have a stricter per-IP bucket")
    void authEndpoints_stricterLimit() {
        GatewayFilterChain chain = chain();
        RateLimitFilter strict = new RateLimitFilter(300, 10, 2, 0.01, clock, registry);
        for (int i = 0; i < 2; i++) {
            MockServerWebExchange ok = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/auth/login")
                            .remoteAddress(new InetSocketAddress("9.9.9.9", 1)).build());
            strict.filter(ok, chain).block();
            assertThat(ok.getResponse().getStatusCode()).isNull();
        }
        MockServerWebExchange limited = MockServerWebExchange.from(
                MockServerHttpRequest.post("/auth/login")
                        .remoteAddress(new InetSocketAddress("9.9.9.9", 1)).build());
        strict.filter(limited, chain).block();
        assertThat(limited.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        // Normal traffic from same IP is unaffected by auth bucket.
        MockServerWebExchange normal = exchange("/arenas", null, "9.9.9.9");
        strict.filter(normal, chain).block();
        assertThat(normal.getResponse().getStatusCode()).isNull();
    }

    @Test
    @DisplayName("X-Forwarded-For honoured only from a trusted proxy; spoofing ignored otherwise")
    void clientIp_trustedProxyOnly() {
        RateLimitFilter trusting = new RateLimitFilter(300, 10, 10, 0.1667,
                clock, registry, java.util.List.of("172.16.0.0/12"));
        var viaCaddy = MockServerWebExchange.from(MockServerHttpRequest.post("/auth/login")
                .remoteAddress(new InetSocketAddress("172.18.0.5", 12345))
                .header("X-Forwarded-For", "203.0.113.9, 172.18.0.5").build());
        assertThat(trusting.clientIp(viaCaddy)).isEqualTo("203.0.113.9");

        var directSpoof = MockServerWebExchange.from(MockServerHttpRequest.post("/auth/login")
                .remoteAddress(new InetSocketAddress("198.51.100.7", 12345))
                .header("X-Forwarded-For", "203.0.113.9").build());
        assertThat(trusting.clientIp(directSpoof)).isEqualTo("198.51.100.7");
        assertThat(filter.clientIp(viaCaddy)).isEqualTo("172.18.0.5");
    }
}
