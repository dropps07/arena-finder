package com.arenafinder.gateway.filter;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Correlation ID at the edge: runs first (order -2, before auth and
 * rate limiting), stamps every request with X-Request-Id, forwards it
 * downstream (arena/booking services put it in their log MDC), echoes
 * it on the response, and logs one completion line per request with
 * method, path, status and duration — the minimum needed to debug
 * "the site was slow at 9pm" from logs alone.
 *
 * Incoming IDs are validated before forwarding/logging: an
 * unvalidated header is a log-injection vector.
 */
@Component
@Slf4j
public class CorrelationIdFilter implements GlobalFilter, Ordered {

    public static final String HEADER = "X-Request-Id";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    static String sanitise(String incoming) {
        return incoming != null && SAFE_ID.matcher(incoming).matches()
                ? incoming
                : UUID.randomUUID().toString();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String requestId = sanitise(exchange.getRequest().getHeaders().getFirst(HEADER));
        long startedNanos = System.nanoTime();

        ServerWebExchange stamped = exchange.mutate()
                .request(r -> r.headers(headers -> headers.set(HEADER, requestId)))
                .build();
        stamped.getResponse().getHeaders().set(HEADER, requestId);

        return chain.filter(stamped)
                .doFinally(signal -> log.info(
                        "requestId={} method={} path={} status={} durationMs={}",
                        requestId,
                        exchange.getRequest().getMethod(),
                        exchange.getRequest().getPath(),
                        stamped.getResponse().getStatusCode(),
                        (System.nanoTime() - startedNanos) / 1_000_000));
    }

    @Override
    public int getOrder() {
        return -2; // before JwtAuthFilter (-1) and RateLimitFilter (0)
    }
}
