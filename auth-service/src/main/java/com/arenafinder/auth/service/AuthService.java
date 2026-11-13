package com.arenafinder.auth.service;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arenafinder.auth.dto.AuthDTOs.LoginRequest;
import com.arenafinder.auth.dto.AuthDTOs.LoginResponse;
import com.arenafinder.auth.dto.AuthDTOs.RegisterRequest;
import com.arenafinder.auth.dto.AuthDTOs.ValidateResponse;
import com.arenafinder.auth.exception.AuthException;
import com.arenafinder.auth.model.User;
import com.arenafinder.auth.repository.UserRepository;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * All authentication business logic lives here.
 *
 * LAYERED ARCHITECTURE RULE:
 * Controller → Service → Repository
 * Each layer only talks to the layer directly below it.
 * The controller never touches the repository directly.
 * This makes it easy to test the service in isolation (mock the repository).
 *
 * @Slf4j — injects a Logger field named 'log'. Use log.info(), log.error() etc.
 * @RequiredArgsConstructor — generates a constructor for all 'final' fields.
 *                          This is how Spring injects dependencies (constructor
 *                          injection).
 *                          It's preferred over @Autowired because:
 *                          1. Dependencies are immutable (final)
 *                          2. Makes missing deps a compile error, not a runtime
 *                          crash
 *                          3. Easier to test (just call new
 *                          AuthService(mockRepo, mockEncoder, mockJwt))
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;

    /**
     * Authenticates a user and returns a JWT.
     *
     * We deliberately give the SAME error message for wrong email
     * AND wrong password. This is a security practice called
     * "username enumeration prevention" — if we said "email not found"
     * vs "wrong password", an attacker could enumerate valid emails.
     */
    public LoginResponse login(LoginRequest request) {
        // Step 1: find user by email (normalised the same way as at registration)
        User user = userRepository.findByEmail(normaliseEmail(request.getEmail()))
                .orElseThrow(() -> {
                    log.warn("Login failed — email not found: {}", request.getEmail());
                    // Same message as wrong password — intentional
                    return new AuthException.InvalidCredentialsException();
                });

        // Step 2: verify password against stored BCrypt hash
        // passwordEncoder.matches(rawPassword, hashedPassword)
        // BCrypt is slow by design — makes brute-force attacks expensive.
        // Call matches() exactly once: it is deliberately expensive, and
        // logging the boolean result (as the old code did) leaks
        // authentication outcomes into the logs.
        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            log.warn("Login failed — wrong password for: {}", request.getEmail());
            throw new AuthException.InvalidCredentialsException();
        }

        // Step 3: generate JWT
        String token = jwtUtil.generateToken(user);
        log.info("Login successful for: {}", request.getEmail());

        return LoginResponse.of(
                user.getId(),
                token,
                user.getEmail(),
                user.getName(),
                user.getRole().name(),
                jwtUtil.getExpirationMs());
    }

    /**
     * Registers a new user and returns a JWT (auto-login after register).
     *
     * @Transactional — if anything fails after userRepository.save(),
     *                the entire operation rolls back. The user isn't half-created.
     */
    @Transactional
    public LoginResponse register(RegisterRequest request) {
        log.info("Registration attempt for email: {}", request.getEmail());
        String email = normaliseEmail(request.getEmail());

        // Check for duplicate email BEFORE trying to save
        // (the DB would also reject it, but this gives a cleaner error message)
        if (userRepository.existsByEmail(email)) {
            throw new AuthException.EmailAlreadyExistsException(email);
        }

        // Parse role — default to PLAYER if missing or unrecognised.
        // The old code called request.getRole().toUpperCase() unguarded,
        // so an explicit JSON null role threw a NullPointerException (500).
        User.Role role = parseRole(request.getRole());

        // Build and save the user
        // NEVER save the raw password — always hash it first
        User user = User.builder()
                .email(email)
                .password(passwordEncoder.encode(request.getPassword()))
                .name(request.getName())
                .role(role)
                .build();

        user = userRepository.save(user);
        log.info("User registered successfully: {}", user.getEmail());

        // Generate JWT and return (user is now logged in)
        String token = jwtUtil.generateToken(user);
        return LoginResponse.of(
                user.getId(),
                token,
                user.getEmail(),
                user.getName(),
                user.getRole().name(),
                jwtUtil.getExpirationMs());
    }

    /**
     * Validates a JWT and returns the user info inside it.
     * Called by the API Gateway on every protected request.
     */
    public ValidateResponse validate(String token) {
        try {
            Claims claims = jwtUtil.validateAndExtract(token);

            return ValidateResponse.of(
                    Long.parseLong(claims.getSubject()),
                    claims.get("email", String.class),
                    claims.get("role", String.class));
        } catch (JwtException | NumberFormatException e) {
            // NumberFormatException: a token whose "sub" claim is not a
            // number is malformed, not a server error — treat it as an
            // invalid token (401), not a 500.
            log.warn("Token validation failed: {}", e.getMessage());
            throw new AuthException.InvalidTokenException();
        }
    }

    /**
     * Emails are case-insensitive, so store and look them up in one
     * canonical form. Without this, "Player@Arena.com" and
     * "player@arena.com" are two different accounts and login fails
     * for one of them.
     */
    static String normaliseEmail(String email) {
        return email == null ? null : email.trim().toLowerCase();
    }

    /** Missing or unrecognised role → PLAYER (the safe default). */
    static User.Role parseRole(String role) {
        if (role == null || role.isBlank()) {
            return User.Role.PLAYER;
        }
        try {
            return User.Role.valueOf(role.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return User.Role.PLAYER;
        }
    }
}
