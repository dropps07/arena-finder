package com.arenafinder.ai.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;

/**
 * Talks to the Booking Service — the ONLY way the AI learns whether
 * a slot is free, or creates a booking. It never touches the
 * booking database, and it never invents a booking.
 *
 * Two calls:
 * - GET /bookings/availability?arenaId=&date= — the CONFIRMED
 *   bookings for that arena/day, as {startTime, endTime} intervals.
 *   (That endpoint is new in CHANGES.md §13; before it, there was
 *   no way to check a slot without trying to book it.)
 * - POST /bookings — creates the booking. The X-User-Id header is
 *   set from the user id the gateway derived from the verified JWT
 *   (AiController receives it as a header); a client-supplied user
 *   id is never trusted — the gateway strips it before the request
 *   reaches this service.
 */
@Component
public class BookingClient {

    private final WebClient bookingClient;

    public BookingClient(WebClient.Builder webClientBuilder,
            @org.springframework.beans.factory.annotation.Value(
                    "${booking-service.url:http://localhost:8083}") String bookingServiceUrl) {
        this.bookingClient = webClientBuilder.baseUrl(bookingServiceUrl).build();
    }

    /** Booked intervals for one arena on one day (empty = fully free). */
    public Mono<List<BookedSlot>> getBookedSlots(Long arenaId, LocalDate date) {
        return bookingClient.get()
                .uri(uriBuilder -> uriBuilder.path("/bookings/availability")
                        .queryParam("arenaId", arenaId)
                        .queryParam("date", date.format(DateTimeFormatter.ISO_LOCAL_DATE))
                        .build())
                .retrieve()
                .bodyToFlux(BookedSlot.class)
                .collectList()
                .timeout(java.time.Duration.ofSeconds(3))
                .onErrorMap(e -> !(e instanceof BookingServiceUnavailableException),
                        e -> new BookingServiceUnavailableException(e));
    }

    /**
     * The user's own bookings, most recent last (the caller sorts).
     * Reuses the existing GET /bookings/my — no new endpoint. The
     * X-User-Id header is set from the id the gateway derived from
     * the verified JWT, exactly as createBooking does; a
     * client-supplied user id is never trusted.
     */
    public Mono<List<PastBooking>> getMyBookings(Long userId) {
        return bookingClient.get()
                .uri("/bookings/my")
                .header("X-User-Id", String.valueOf(userId))
                .retrieve()
                .bodyToFlux(PastBooking.class)
                .collectList()
                .timeout(java.time.Duration.ofSeconds(3))
                .onErrorMap(e -> !(e instanceof BookingServiceUnavailableException),
                        e -> new BookingServiceUnavailableException(e));
    }

    /**
     * Creates a real booking. 409 from the Booking Service (the slot
     * was taken between the availability check and this call) becomes
     * a SlotTakenException so the caller can offer the next free slot
     * instead of claiming success.
     */
    public Mono<CreatedBooking> createBooking(
            Long arenaId, LocalDate date, LocalTime start, LocalTime end, Long userId) {
        return bookingClient.post()
                .uri("/bookings")
                .header("X-User-Id", String.valueOf(userId))
                // Fresh key per booking attempt: if this call is ever
                // retried at the HTTP layer, the booking service
                // returns the original booking instead of duplicating.
                .header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                .bodyValue(Map.of(
                        "arenaId", arenaId,
                        "date", date.format(DateTimeFormatter.ISO_LOCAL_DATE),
                        "startTime", start.format(DateTimeFormatter.ofPattern("HH:mm")),
                        "endTime", end.format(DateTimeFormatter.ofPattern("HH:mm"))))
                .retrieve()
                .onStatus(s -> s.value() == HttpStatus.CONFLICT.value(),
                        r -> Mono.error(new SlotTakenException()))
                .onStatus(s -> s.is4xxClientError() || s.is5xxServerError(),
                        r -> Mono.error(new BookingServiceUnavailableException(
                                new IllegalStateException("Booking Service returned " + r.statusCode()))))
                .bodyToMono(CreatedBooking.class)
                .timeout(java.time.Duration.ofSeconds(5));
    }

    /** One booked interval, as returned by GET /bookings/availability. */
    public record BookedSlot(String startTime, String endTime) {
    }

    /**
     * What POST /bookings returns (BookingResponse). Since slice 1 a
     * new booking is a PENDING hold, not a confirmation: status is
     * "PENDING", paymentStatus "UNPAID", and holdExpiresAt is when
     * the 15-minute hold ends. Unknown/missing fields stay null —
     * Jackson tolerates them — so this record keeps working if the
     * booking service adds more fields.
     */
    public record CreatedBooking(
            Long id, Long arenaId, Long userId, String date,
            String startTime, String endTime, String status, Double totalPrice,
            String paymentStatus, String holdExpiresAt) {
    }

    /** One of the user's own bookings, as returned by GET /bookings/my. */
    public record PastBooking(
            Long id, Long arenaId, Long userId, String date,
            String startTime, String endTime, String status, Double totalPrice) {
    }

    /** The Booking Service could not be reached, or answered 4xx/5xx (other than 409). */
    public static class BookingServiceUnavailableException extends RuntimeException {
        public BookingServiceUnavailableException(Throwable cause) {
            super("Booking Service unavailable: " + cause.getMessage(), cause);
        }
    }

    /** The slot was taken between the availability check and the booking call. */
    public static class SlotTakenException extends RuntimeException {
        public SlotTakenException() {
            super("Slot already booked");
        }
    }
}
