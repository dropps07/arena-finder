package com.arenafinder.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import reactor.core.publisher.Mono;

/**
 * Unit tests for the gateway JWT filter — no server, no Spring context.
 * MockServerWebExchange / MockServerHttpRequest come from spring-test,
 * which spring-boot-starter-test already provides.
 */
@DisplayName("JwtAuthFilter Unit Tests")
class JwtAuthFilterTest {

    // 64 chars — comfortably over the 32-byte HS256 minimum.
    private static final String TEST_SECRET =
            "test-secret-that-is-long-enough-for-hs256-0123456789abcdef";

    private final JwtAuthFilter filter = new JwtAuthFilter(TEST_SECRET);

    private String validToken(long userId, String role) {
        SecretKey key = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("email", "player@arena.com")
                .claim("role", role)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3_600_000))
                .signWith(key)
                .compact();
    }

    private MockServerWebExchange exchange(String path, String authHeader) {
        MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.get(path);
        if (authHeader != null) {
            builder.header(HttpHeaders.AUTHORIZATION, authHeader);
        }
        return MockServerWebExchange.from(builder.build());
    }

    @Test
    @DisplayName("Protected route without a token returns 401 and never reaches the chain")
    void filter_noToken_returns401() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        // GET /arenas is public by design, so use a protected route here.
        MockServerWebExchange exchange = exchange("/bookings/my", null);
        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(chain, never()).filter(any());
    }

    @Test
    @DisplayName("Public login route passes through without a token")
    void filter_publicRoute_passesThrough() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        MockServerWebExchange exchange = exchange("/auth/login", null);
        filter.filter(exchange, chain).block();

        verify(chain).filter(any());
        assertThat(exchange.getResponse().getStatusCode()).isNull();
    }

    @Test
    @DisplayName("A lookalike public route (/auth/login-evil) is NOT public")
    void filter_lookalikePublicRoute_isProtected() {
        // The old filter used startsWith, so /auth/login-evil was public.
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        MockServerWebExchange exchange = exchange("/auth/login-evil", null);
        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(chain, never()).filter(any());
    }

    @Test
    @DisplayName("Valid token injects X-User-Id / X-User-Role from the token, not the client")
    void filter_validToken_injectsHeadersFromToken() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        // The client tries to spoof user 999; the token says user 7.
        // (Use a protected route — GET /arenas is public by design.)
        MockServerHttpRequest request = MockServerHttpRequest.get("/bookings/my")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken(7L, "PLAYER"))
                .header("X-User-Id", "999")
                .header("X-User-Role", "ARENA_OWNER")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        filter.filter(exchange, chain).block();

        ArgumentCaptor<ServerWebExchange> captor =
                ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        HttpHeaders headers = captor.getValue().getRequest().getHeaders();
        assertThat(headers.get("X-User-Id")).containsExactly("7");
        assertThat(headers.get("X-User-Role")).containsExactly("PLAYER");
    }

    @Test
    @DisplayName("GET /arenas is public (browsing needs no login)")
    void filter_getArenas_public() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        MockServerWebExchange exchange = exchange("/arenas", null);
        filter.filter(exchange, chain).block();

        verify(chain).filter(any());
    }

    @Test
    @DisplayName("POST /arenas still needs a token")
    void filter_postArenas_requiresToken() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/arenas").build());
        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(chain, never()).filter(any());
    }

    @Test
    @DisplayName("A tampered token returns 401")
    void filter_tamperedToken_returns401() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);

        String token = validToken(7L, "PLAYER");
        String tampered = token.substring(0, token.length() - 1)
                + (token.charAt(token.length() - 1) == 'a' ? 'b' : 'a');

        MockServerWebExchange exchange = exchange("/bookings/my", "Bearer " + tampered);
        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(chain, never()).filter(any());
    }


    @Test
    @DisplayName("Razorpay webhook is public (signature-verified downstream), identity stripped")
    void filter_webhook_publicAndStripped() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        MockServerHttpRequest request = MockServerHttpRequest.post("/bookings/payments/webhook")
                .header("X-User-Id", "999")
                .header("X-Razorpay-Signature", "sig")
                .build();
        filter.filter(MockServerWebExchange.from(request), chain).block();
        ArgumentCaptor<ServerWebExchange> captor =
                ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        assertThat(captor.getValue().getRequest().getHeaders().get("X-User-Id")).isNull();
        assertThat(captor.getValue().getRequest().getHeaders()
                .getFirst("X-Razorpay-Signature")).isEqualTo("sig");
    }

    @Test
    @DisplayName("GET /arenas/mine is NOT public (needs verified identity)")
    void filter_arenasMine_requiresToken() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        MockServerWebExchange exchange = exchange("/arenas/mine", null);
        filter.filter(exchange, chain).block();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(chain, never()).filter(any());
    }

    @Test
    @DisplayName("Public arena browsing strips spoofed identity headers")
    void filter_publicArenas_stripsIdentity() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        MockServerHttpRequest request = MockServerHttpRequest.get("/arenas")
                .header("X-User-Id", "999").header("X-User-Role", "ARENA_OWNER").build();
        filter.filter(MockServerWebExchange.from(request), chain).block();
        ArgumentCaptor<ServerWebExchange> captor =
                ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        assertThat(captor.getValue().getRequest().getHeaders().get("X-User-Id")).isNull();
        assertThat(captor.getValue().getRequest().getHeaders().get("X-User-Role")).isNull();
    }


    @Test
    @DisplayName("httpOnly cookie token authenticates and injects identity")
    void filter_cookieToken_passes() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        MockServerHttpRequest request = MockServerHttpRequest.get("/bookings/my")
                .cookie(new org.springframework.http.HttpCookie("af_token", validToken(7L, "PLAYER")))
                .build();
        filter.filter(MockServerWebExchange.from(request), chain).block();
        ArgumentCaptor<ServerWebExchange> captor = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        assertThat(captor.getValue().getRequest().getHeaders().get("X-User-Id")).containsExactly("7");
    }

    @Test
    @DisplayName("Cookie-authenticated mutation without CSRF header is 403; with it passes")
    void filter_cookieMutation_requiresCsrfHeader() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        String token = validToken(7L, "PLAYER");
        MockServerWebExchange noHeader = MockServerWebExchange.from(
                MockServerHttpRequest.post("/bookings")
                        .cookie(new org.springframework.http.HttpCookie("af_token", token)).build());
        filter.filter(noHeader, chain).block();
        assertThat(noHeader.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(chain, never()).filter(any());

        MockServerWebExchange withHeader = MockServerWebExchange.from(
                MockServerHttpRequest.post("/bookings")
                        .cookie(new org.springframework.http.HttpCookie("af_token", token))
                        .header("X-CSRF-Protection", "1").build());
        filter.filter(withHeader, chain).block();
        verify(chain).filter(any());
    }

    private static void whenChain(GatewayFilterChain chain) {
        org.mockito.Mockito.when(chain.filter(any()))
                .thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("POST /ai/chat without a token passes as anonymous, identity stripped")
    void filter_aiChatAnonymous_passesStripped() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/ai/chat")
                        .header("X-User-Id", "999").build());
        filter.filter(exchange, chain).block();
        ArgumentCaptor<ServerWebExchange> captor = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        assertThat(captor.getValue().getRequest().getHeaders().getFirst("X-User-Id")).isNull();
    }

    @Test
    @DisplayName("POST /ai/chat with a valid token carries the verified identity")
    void filter_aiChatAuthenticated_setsIdentity() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        whenChain(chain);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/ai/chat")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken(7L, "PLAYER"))
                        .build());
        filter.filter(exchange, chain).block();
        ArgumentCaptor<ServerWebExchange> captor = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        assertThat(captor.getValue().getRequest().getHeaders().getFirst("X-User-Id"))
                .isEqualTo("7");
    }

    @Test
    @DisplayName("The old public compose fallback secret is forbidden")
    void requireStrongSecret_oldComposeFallback_forbidden() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                JwtAuthFilter.requireStrongSecret(
                        "dev-only-secret-change-me-before-any-real-use-0123456789"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
