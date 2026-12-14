package com.arenafinder.arena.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.arenafinder.arena.exception.ArenaException.BookingServiceUnavailableException;

import lombok.extern.slf4j.Slf4j;

/**
 * Talks to the Booking Service — the ONLY way Arena Service learns
 * about bookings (slice 3 delete guard). Never query another
 * service's database.
 *
 * Fail closed: if Booking Service is unreachable, deletion is
 * refused (503). Deleting an arena with paid future bookings
 * because a check timed out would orphan those bookings.
 */
public interface BookingClient {

    /** Upcoming (future) booking count for an arena: CONFIRMED plus
     *  unexpired PENDING holds. >0 blocks deletion. */
    long upcomingBookingCount(Long arenaId);
}

@Component
@Slf4j
class RestBookingClient implements BookingClient {

    private final RestClient restClient;

    RestBookingClient(@Value("${booking-service.url:http://localhost:8083}")
                      String bookingServiceUrl) {
        this.restClient = RestClient.builder().baseUrl(bookingServiceUrl).build();
    }

    @Override
    public long upcomingBookingCount(Long arenaId) {
        try {
            ArenaBookingSummary summary = restClient.get()
                    .uri("/bookings/arena/{arenaId}", arenaId)
                    .retrieve()
                    .body(ArenaBookingSummary.class);
            if (summary == null) {
                throw new BookingServiceUnavailableException(
                        new IllegalStateException("Empty booking summary"));
            }
            return summary.upcomingCount();
        } catch (RestClientException e) {
            log.warn("Booking Service call failed for arena {}: {}", arenaId, e.getMessage());
            throw new BookingServiceUnavailableException(e);
        }
    }

    /** Mirrors booking-service ArenaBookingSummary (only the field
     *  this service needs; extra JSON fields are ignored). */
    record ArenaBookingSummary(Long arenaId, long confirmedCount,
                               long upcomingConfirmedCount,
                               long upcomingPendingHoldCount,
                               long upcomingCount) {
    }
}
