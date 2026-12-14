package com.arenafinder.booking.service;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.arenafinder.booking.exception.BookingException.ArenaServiceUnavailableException;

import lombok.extern.slf4j.Slf4j;

/**
 * Talks to the Arena Service — the ONLY way Booking Service learns
 * anything about an arena.
 *
 * Microservice rule: never query another service's database directly.
 * The old code broke this rule by omission in the other direction: it
 * never checked the arena at all, so you could book arena #999999,
 * and every booking cost 0.0 (totalPrice was hardcoded to 0).
 *
 * This client is an interface-shaped class with a single method so
 * BookingService can be unit-tested with a stub instead of a live
 * Arena Service.
 */
public interface ArenaClient {

    /** Empty when the arena does not exist. */
    Optional<ArenaInfo> getArena(Long arenaId);

    /** Slice 4: arenas owned by this user (GET /arenas/mine with the
     *  caller's identity headers forwarded service-to-service).
     *  Ownership for owner bookings/revenue is enforced by
     *  construction: booking-service only ever queries bookings for
     *  arena ids this call returns. */
    List<ArenaInfo> getMyArenas(Long ownerId, String role);

    /** The fields Booking Service actually needs — nothing more. */
    record ArenaInfo(Long id, String name, double pricePerHour, String openTime, String closeTime) {
    }
}

/**
 * REST implementation, using Spring's RestClient (built into
 * spring-boot-starter-web, no extra dependency).
 */
@Component
@Slf4j
class RestArenaClient implements ArenaClient {

    private final RestClient restClient;

    RestArenaClient(@Value("${arena-service.url:http://localhost:8082}") String arenaServiceUrl) {
        this.restClient = RestClient.builder().baseUrl(arenaServiceUrl).build();
    }

    @Override
    public Optional<ArenaInfo> getArena(Long arenaId) {
        try {
            ArenaInfo arena = restClient.get()
                    .uri("/arenas/{id}", arenaId)
                    .retrieve()
                    .body(ArenaInfo.class);
            return Optional.ofNullable(arena);
        } catch (HttpClientErrorException.NotFound e) {
            // 404 = no such arena.
            log.debug("Arena {} not found", arenaId);
            return Optional.empty();
        } catch (RestClientException e) {
            // Anything else (connection refused, 500, timeout) means the
            // Arena Service is unreachable — fail closed, do not book blind.
            log.warn("Arena Service call failed for arena {}: {}", arenaId, e.getMessage());
            throw new ArenaServiceUnavailableException(e);
        }
    }

    @Override
    public List<ArenaInfo> getMyArenas(Long ownerId, String role) {
        try {
            ArenaInfo[] arenas = restClient.get()
                    .uri("/arenas/mine")
                    .header("X-User-Id", String.valueOf(ownerId))
                    .header("X-User-Role", role == null ? "" : role)
                    .retrieve()
                    .body(ArenaInfo[].class);
            return arenas == null ? List.of() : List.of(arenas);
        } catch (RestClientException e) {
            log.warn("Arena Service /arenas/mine call failed for owner {}: {}",
                    ownerId, e.getMessage());
            throw new ArenaServiceUnavailableException(e);
        }
    }
}
