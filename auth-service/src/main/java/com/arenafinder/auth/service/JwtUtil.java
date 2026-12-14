package com.arenafinder.auth.service;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Set;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.arenafinder.auth.model.User;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * Handles all JWT operations: generation and validation.
 *
 * A JWT (JSON Web Token) has 3 parts separated by dots:
 * header.payload.signature
 *
 * The signature is what makes it secure. Anyone can READ the payload
 * but cannot FORGE a new token without the secret key.
 * That is why the secret must never be committed to git, and why this
 * class refuses to start with a short or well-known placeholder secret.
 *
 * STATELESS AUTH:
 * The server never stores tokens. When a token arrives, we just verify
 * the signature. If valid, we trust the claims inside it.
 */
@Component
public class JwtUtil {

    /**
     * Secrets that must never be used in production (or anywhere).
     * These are the placeholder values that used to ship in the
     * application.yml defaults and docker-compose — anyone who has
     * read this repo can forge tokens with them.
     */
    static final Set<String> FORBIDDEN_SECRETS = Set.of(
            "local-dev-secret-must-be-at-least-32-characters-long",
            "dev-only-secret-change-me-before-any-real-use-0123456789",
            "dev-secret-change-me-in-production",
            "change-me",
            "secret");

    private final SecretKey secretKey;
    private final long expirationMs;

    /**
     * @Value injects values from application.properties / environment variables.
     *        "jwt.secret" maps to the JWT_SECRET env var we set in docker-compose.
     */
    public JwtUtil(
            @Value("${jwt.secret}") String secret,
            @Value("${jwt.expiration-ms}") long expirationMs) {
        this.secretKey = Keys.hmacShaKeyFor(requireStrongSecret(secret).getBytes(StandardCharsets.UTF_8));
        if (expirationMs <= 0) {
            throw new IllegalArgumentException("jwt.expiration-ms must be positive, got: " + expirationMs);
        }
        this.expirationMs = expirationMs;
    }

    /**
     * Fail fast on a weak or placeholder secret instead of silently
     * signing tokens that anyone can forge.
     *
     * @return the secret unchanged, so the constructor stays a one-liner
     * @throws IllegalArgumentException if the secret is null, shorter
     *         than 32 bytes (the HS256 minimum), or a known placeholder
     */
    static String requireStrongSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(
                    "jwt.secret is not set. Set JWT_SECRET (at least 32 characters, "
                            + "e.g. from `openssl rand -hex 32`) in .env or the environment.");
        }
        if (FORBIDDEN_SECRETS.contains(secret)) {
            throw new IllegalArgumentException(
                    "jwt.secret uses a well-known placeholder value from this repo. "
                            + "Generate a fresh secret with `openssl rand -hex 32` and set JWT_SECRET.");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(
                    "jwt.secret must be at least 32 bytes for HS256, got "
                            + secret.getBytes(StandardCharsets.UTF_8).length + " bytes.");
        }
        return secret;
    }

    /**
     * Generates a signed JWT for a given user.
     * Called after successful login or registration.
     */
    public String generateToken(User user) {
        Date now = new Date();
        Date expiry = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .subject(user.getId().toString()) // "sub" claim — who this token is for
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .claim("name", user.getName())
                .issuedAt(now) // "iat" — when issued
                .expiration(expiry) // "exp" — when it expires
                .signWith(secretKey) // signs with HMAC-SHA256
                .compact(); // builds the final string
    }

    /**
     * Validates a token and returns all claims inside it.
     * Throws JwtException if the token is expired, tampered, or malformed.
     *
     * We return Claims (not boolean) so the caller gets user info
     * without needing to call another method.
     */
    public Claims validateAndExtract(String token) {
        // parseSignedClaims verifies the signature AND checks expiry.
        // If anything is wrong it throws — we catch in the controller.
        return Jwts.parser()
                .verifyWith(secretKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /**
     * Convenience method — extracts just the user ID from a token.
     * Used by other services when they receive a userId from the gateway.
     */
    public Long extractUserId(String token) {
        Claims claims = validateAndExtract(token);
        return Long.parseLong(claims.getSubject());
    }

    public long getExpirationMs() {
        return expirationMs;
    }
}
