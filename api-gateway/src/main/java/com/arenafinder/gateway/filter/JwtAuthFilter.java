package com.arenafinder.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Slf4j

/**
 * WHY A GLOBAL FILTER?
 * Runs on EVERY request before it reaches any service.
 * One place to enforce auth — not scattered across services.
 *
 * WHY REACTIVE (Mono)?
 * Gateway uses WebFlux — non-blocking reactive framework.
 * Everything returns Mono<> instead of plain objects.
 *
 * SECURITY NOTES (fixed during the SWE-intern hardening pass):
 * - The old code logged the full Authorization header at DEBUG level.
 *   A bearer token in a log file is a stolen session. We now log only
 *   whether a token was present and its length.
 * - The old code used {@code r.header("X-User-Id", ...)} which APPENDS
 *   a second X-User-Id header if the client already sent one.
 *   Downstream services read a single Long header, so a client-supplied
 *   header could spoof another user or break parsing. We now REMOVE
 *   any client-supplied X-User-Id / X-User-Role headers first, then
 *   set them from the verified token. Downstream services must still
 *   never be exposed publicly — this header is only trustworthy
 *   because the gateway is the single entry point.
 * - Browser auth uses an httpOnly af_token cookie (JS cannot read it);
 *   Bearer header remains for API clients/load tests. Cookie-authenticated
 *   mutations require X-CSRF-Protection: 1 (custom header => CORS preflight,
 *   so a cross-site form cannot forge them); SameSite=Lax is defence in depth.
 * - Public routes are matched EXACTLY. The old startsWith() match
 *   also made e.g. "/auth/login-evil" public. The one prefix rule is
 *   GET /arenas/**, which is read-only discovery and is public on
 *   purpose; POST/PUT/DELETE /arenas still need a token.
 * - The JWT secret is validated at startup: a short or well-known
 *   placeholder secret (the ones that used to ship in the repo)
 *   fails fast instead of signing forgeable tokens.
 */
@Component
public class JwtAuthFilter implements GlobalFilter, Ordered {

    static final Set<String> FORBIDDEN_SECRETS = Set.of(
            "local-dev-secret-must-be-at-least-32-characters-long",
            "dev-only-secret-change-me-before-any-real-use-0123456789",
            "dev-secret-change-me-in-production",
            "change-me",
            "secret");

    private final SecretKey secretKey;

    // Public routes — no token needed (exact matches only)
    private static final List<String> PUBLIC_ROUTES = List.of(
            "/auth/login",
            "/auth/register",
            "/auth/logout",
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness",
            // Slice 2: Razorpay webhook. Razorpay has no JWT — security
            // is the X-Razorpay-Signature HMAC verified in
            // booking-service. Exact match only.
            "/bookings/payments/webhook");

    // Read-only arena discovery is public too: people browse arenas
    // before signing up. Only GET is public — POST / PUT / DELETE
    // still need a token (and ARENA_OWNER for creation). This is also
    // what lets the frontend show real arenas on a fresh load instead
    // of silently falling back to fake data.
    private static boolean isPublicRoute(ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().toString();
        if (PUBLIC_ROUTES.contains(path)) {
            return true;
        }
        // /arenas/mine is the owner's own list — it needs the
        // verified identity, so it is NOT public even though it is
        // a GET under /arenas/.
        if (path.equals("/arenas/mine")) {
            return false;
        }
        return "GET".equalsIgnoreCase(exchange.getRequest().getMethod().name())
                && (path.equals("/arenas") || path.startsWith("/arenas/"));
    }

    public JwtAuthFilter(@Value("${jwt.secret}") String secret) {
        this.secretKey = Keys.hmacShaKeyFor(requireStrongSecret(secret).getBytes(StandardCharsets.UTF_8));
    }

    static String requireStrongSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(
                    "jwt.secret is not set. Set JWT_SECRET (at least 32 characters, "
                            + "e.g. from `openssl rand -hex 32`).");
        }
        if (FORBIDDEN_SECRETS.contains(secret)) {
            throw new IllegalArgumentException(
                    "jwt.secret uses a well-known placeholder value from this repo. "
                            + "Generate a fresh secret with `openssl rand -hex 32` and set JWT_SECRET.");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(
                    "jwt.secret must be at least 32 bytes for HS256.");
        }
        return secret;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getPath().toString();
        log.debug("Gateway filter — path: {}", path);

        boolean optionalAuth = "POST".equalsIgnoreCase(
                exchange.getRequest().getMethod().name())
                && path.equals("/ai/chat");
        if (isPublicRoute(exchange)) {
            log.debug("Public route — passing through");
            // Still strip client-supplied identity headers: a public
            // route must never let a caller spoof X-User-Id into a
            // downstream service.
            ServerWebExchange stripped = exchange.mutate()
                    .request(r -> r.headers(headers -> {
                        headers.remove("X-User-Id");
                        headers.remove("X-User-Role");
                    }))
                    .build();
            return chain.filter(stripped);
        }

        String authHeader = exchange.getRequest()
                .getHeaders().getFirst("Authorization");
        boolean bearer = authHeader != null && authHeader.startsWith("Bearer ");
        HttpCookie cookie = exchange.getRequest().getCookies().getFirst("af_token");
        String token = bearer ? authHeader.substring(7)
                : (cookie != null ? cookie.getValue() : null);
        if (token == null || token.isBlank()) {
            if (optionalAuth) {
                // Logged-out chat: describe, never book. Identity
                // headers stripped so they cannot be spoofed.
                return chain.filter(stripIdentity(exchange));
            }
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
        String method = exchange.getRequest().getMethod().name();
        if (!bearer && !method.equals("GET") && !method.equals("HEAD")
                && !method.equals("OPTIONS")
                && !"1".equals(exchange.getRequest().getHeaders()
                        .getFirst("X-CSRF-Protection"))) {
            exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return exchange.getResponse().setComplete();
        }

        try {
            Claims claims = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            ServerWebExchange modifiedExchange = exchange.mutate()
                    .request(r -> r.headers(headers -> {
                        // Drop any client-supplied identity headers first —
                        // the only trustworthy values are the ones in the
                        // verified token (see class Javadoc).
                        headers.remove("X-User-Id");
                        headers.remove("X-User-Role");
                        headers.set("X-User-Id", claims.getSubject());
                        headers.set("X-User-Role", claims.get("role", String.class));
                    }))
                    .build();

            return chain.filter(modifiedExchange);

        } catch (JwtException e) {
            if (optionalAuth) {
                // Expired/invalid cookie: chat as logged-out rather
                // than a dead 401; booking still needs a valid token.
                return chain.filter(stripIdentity(exchange));
            }
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
    }

    private static ServerWebExchange stripIdentity(ServerWebExchange exchange) {
        return exchange.mutate()
                .request(r -> r.headers(headers -> {
                    headers.remove("X-User-Id");
                    headers.remove("X-User-Role");
                }))
                .build();
    }

    @Override
    public int getOrder() {
        return -1; // Run before all other filters
    }
}
