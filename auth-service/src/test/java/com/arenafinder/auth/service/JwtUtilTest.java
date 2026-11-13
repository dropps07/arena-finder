package com.arenafinder.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.arenafinder.auth.model.User;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;

/**
 * Unit tests for JwtUtil — no Spring context, no database.
 * The secret here is a throwaway test value, never a real secret.
 */
@DisplayName("JwtUtil Unit Tests")
class JwtUtilTest {

    // 64 chars — comfortably over the 32-byte HS256 minimum.
    private static final String TEST_SECRET =
            "test-secret-that-is-long-enough-for-hs256-0123456789abcdef";

    private User testUser() {
        return User.builder()
                .id(7L)
                .email("player@arena.com")
                .name("Test Player")
                .role(User.Role.PLAYER)
                .build();
    }

    @Test
    @DisplayName("Generated token validates and carries the right claims")
    void generateAndValidate_roundTrip() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 3_600_000L);

        String token = jwtUtil.generateToken(testUser());
        Claims claims = jwtUtil.validateAndExtract(token);

        assertThat(claims.getSubject()).isEqualTo("7");
        assertThat(claims.get("email", String.class)).isEqualTo("player@arena.com");
        assertThat(claims.get("role", String.class)).isEqualTo("PLAYER");
        assertThat(jwtUtil.extractUserId(token)).isEqualTo(7L);
    }

    @Test
    @DisplayName("Tampered token is rejected")
    void validate_tamperedToken_throws() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 3_600_000L);
        String token = jwtUtil.generateToken(testUser());

        // Flip the last character of the signature part.
        String tampered = token.substring(0, token.length() - 1)
                + (token.charAt(token.length() - 1) == 'a' ? 'b' : 'a');

        assertThatThrownBy(() -> jwtUtil.validateAndExtract(tampered))
                .isInstanceOf(JwtException.class);
    }

    @Test
    @DisplayName("Already-expired token is rejected")
    void validate_expiredToken_throws() throws InterruptedException {
        // Generate a token that lives for 1 ms, wait for it to expire,
        // then validation must fail. (A negative expiry cannot be
        // constructed — the constructor refuses it.)
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 1L);
        String token = jwtUtil.generateToken(testUser());
        Thread.sleep(50);

        assertThatThrownBy(() -> jwtUtil.validateAndExtract(token))
                .isInstanceOf(ExpiredJwtException.class);
    }

    @Test
    @DisplayName("Short secret is refused at startup, not at first login")
    void constructor_shortSecret_throws() {
        assertThatThrownBy(() -> new JwtUtil("too-short", 3_600_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    @DisplayName("Well-known placeholder secret from the repo is refused")
    void constructor_placeholderSecret_throws() {
        assertThatThrownBy(() ->
                new JwtUtil("local-dev-secret-must-be-at-least-32-characters-long", 3_600_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("placeholder");
    }

    @Test
    @DisplayName("Non-positive expiry is refused at startup")
    void constructor_nonPositiveExpiry_throws() {
        assertThatThrownBy(() -> new JwtUtil(TEST_SECRET, 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
