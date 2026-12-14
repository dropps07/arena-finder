package com.arenafinder.gateway.filter;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Per-client rate limiting at the gateway: token bucket per user
 * (X-User-Id, set by JwtAuthFilter from the verified token) or per
 * IP for public routes. Runs after auth (order 0) so authenticated
 * traffic is limited per account — one abusive account cannot starve
 * everyone behind the same NAT, and rotating IPs does not reset an
 * account's limit. Health probes are exempt: load balancers must
 * never be rate limited into marking the gateway down.
 *
 * Over the limit: 429 with Retry-After (seconds until a token is
 * available) and a small JSON body, plus a Micrometer counter
 * (arena.gateway.rate_limit.rejected) so rejections are visible in
 * /actuator/metrics instead of only in logs.
 *
 * Limitation, stated plainly: buckets are in-memory, so limits are
 * per gateway instance. That is correct for the current single
 * gateway; running N gateways multiplies the effective limit by N.
 * The Redis-backed path (shared buckets via a Lua script / Spring
 * Cloud Gateway's RedisRateLimiter) is the scale-out step and slots
 * in behind this same filter contract.
 */
@Component
@Slf4j
public class RateLimitFilter implements GlobalFilter, Ordered {

    private final int capacity;
    private final double refillPerSecond;
    private final int authCapacity;
    private final double authRefillPerSecond;
    private final Clock clock;
    private final Counter rejectedCounter;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    @Autowired
    public RateLimitFilter(
            @Value("${gateway.rate-limit.capacity:300}") int capacity,
            @Value("${gateway.rate-limit.refill-per-second:10}") double refillPerSecond,
            @Value("${gateway.rate-limit.auth-capacity:10}") int authCapacity,
            @Value("${gateway.rate-limit.auth-refill-per-second:0.1667}") double authRefillPerSecond,
            MeterRegistry meterRegistry) {
        this(capacity, refillPerSecond, authCapacity, authRefillPerSecond,
                Clock.systemUTC(), meterRegistry);
    }

    RateLimitFilter(int capacity, double refillPerSecond, Clock clock, MeterRegistry meterRegistry) {
        this(capacity, refillPerSecond, 10, 10.0 / 60.0, clock, meterRegistry);
    }

    RateLimitFilter(int capacity, double refillPerSecond, int authCapacity,
            double authRefillPerSecond, Clock clock, MeterRegistry meterRegistry) {
        if (capacity < 1 || refillPerSecond <= 0 || authCapacity < 1 || authRefillPerSecond <= 0) {
            throw new IllegalArgumentException(
                    "rate-limit capacity must be >= 1 and refill-per-second > 0");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.authCapacity = authCapacity;
        this.authRefillPerSecond = authRefillPerSecond;
        this.clock = clock;
        this.rejectedCounter = Counter.builder("arena.gateway.rate_limit.rejected")
                .description("Requests rejected with 429 by the gateway rate limiter")
                .register(meterRegistry);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getPath().toString();
        if (path.equals("/actuator/health") || path.startsWith("/actuator/health/")) {
            return chain.filter(exchange);
        }

        boolean authEndpoint = path.equals("/auth/login") || path.equals("/auth/register");
        String key = authEndpoint ? "auth:" + ipKey(exchange) : rateLimitKey(exchange);
        int bucketCapacity = authEndpoint ? authCapacity : capacity;
        double bucketRefill = authEndpoint ? authRefillPerSecond : refillPerSecond;
        TokenBucket bucket = buckets.computeIfAbsent(key,
                k -> new TokenBucket(bucketCapacity, bucketRefill, clock.millis()));
        evictIdleBucketsIfHuge();

        TokenBucket.Decision decision = bucket.tryAcquire(clock.millis());
        if (decision.allowed()) {
            exchange.getResponse().getHeaders()
                    .set("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
            return chain.filter(exchange);
        }

        rejectedCounter.increment();
        long retryAfterSeconds = Math.max(1, decision.retryAfterSeconds());
        log.warn("Rate limited key={} path={} retryAfterSeconds={}", key, path, retryAfterSeconds);
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().set("Retry-After", String.valueOf(retryAfterSeconds));
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body = ("{\"error\":\"rate_limited\",\"retryAfterSeconds\":"
                + retryAfterSeconds + "}").getBytes(StandardCharsets.UTF_8);
        return exchange.getResponse()
                .writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(body)));
    }

    private static String ipKey(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote != null && remote.getAddress() != null
                ? remote.getAddress().getHostAddress() : "unknown";
    }

    /** Authenticated: per user. Public: per IP. */
    static String rateLimitKey(ServerWebExchange exchange) {
        String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
        if (userId != null && !userId.isBlank()) {
            return "user:" + userId;
        }
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return "ip:" + (remote != null && remote.getAddress() != null
                ? remote.getAddress().getHostAddress()
                : "unknown");
    }

    /**
     * Bound memory: buckets for one-off IPs would otherwise accumulate
     * forever. When the map grows large, drop buckets that have fully
     * refilled and been idle — a fresh bucket for that key is identical.
     */
    private void evictIdleBucketsIfHuge() {
        if (buckets.size() > 10_000) {
            long now = clock.millis();
            buckets.entrySet().removeIf(e -> e.getValue().isIdleAndFull(now));
        }
    }

    @Override
    public int getOrder() {
        return 0; // after JwtAuthFilter (-1): X-User-Id is trustworthy here
    }

    /** Classic token bucket: burst up to capacity, steady refill. */
    static final class TokenBucket {
        private final int capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillMillis;
        private long lastAccessMillis;

        TokenBucket(int capacity, double refillPerSecond, long nowMillis) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillMillis = nowMillis;
            this.lastAccessMillis = nowMillis;
        }

        record Decision(boolean allowed, long remaining, long retryAfterSeconds) {
        }

        synchronized Decision tryAcquire(long nowMillis) {
            refill(nowMillis);
            lastAccessMillis = nowMillis;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return new Decision(true, (long) Math.floor(tokens), 0);
            }
            double missing = 1.0 - tokens;
            long retryAfter = (long) Math.ceil(missing / refillPerSecond);
            return new Decision(false, 0, retryAfter);
        }

        synchronized boolean isIdleAndFull(long nowMillis) {
            refill(nowMillis);
            return tokens >= capacity && nowMillis - lastAccessMillis > 600_000;
        }

        private void refill(long nowMillis) {
            long elapsedMillis = nowMillis - lastRefillMillis;
            if (elapsedMillis > 0) {
                tokens = Math.min(capacity, tokens + elapsedMillis / 1000.0 * refillPerSecond);
                lastRefillMillis = nowMillis;
            }
        }
    }
}
