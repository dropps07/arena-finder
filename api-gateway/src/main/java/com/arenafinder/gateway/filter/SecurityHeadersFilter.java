package com.arenafinder.gateway.filter;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/** Security headers on every gateway response, including 401/429.
 * API CSP is deny-all (JSON needs no scripts/frames); the SPA document
 * CSP lives in frontend/index.html and allows Razorpay Checkout. */
@Component
public class SecurityHeadersFilter implements GlobalFilter, Ordered {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        exchange.getResponse().beforeCommit(() -> {
            HttpHeaders h = exchange.getResponse().getHeaders();
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");
            h.set("Referrer-Policy", "no-referrer");
            h.set("Content-Security-Policy",
                    "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            h.set("Permissions-Policy", "camera=(), microphone=(), geolocation=(self)");
            h.set("Cross-Origin-Resource-Policy", "same-site");
            return Mono.empty();
        });
        return chain.filter(exchange);
    }
    @Override public int getOrder() { return -2; }
}
