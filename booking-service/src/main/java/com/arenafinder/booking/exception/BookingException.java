package com.arenafinder.booking.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

public class BookingException {

    @ResponseStatus(HttpStatus.NOT_FOUND)
    public static class BookingNotFoundException extends RuntimeException {
        public BookingNotFoundException(Long id) {
            super("Booking not found with id: " + id);
        }
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    public static class SlotAlreadyBookedException extends RuntimeException {
        public SlotAlreadyBookedException() {
            super("This slot is already booked");
        }
    }

    @ResponseStatus(HttpStatus.FORBIDDEN)
    public static class UnauthorizedBookingAccessException extends RuntimeException {
        public UnauthorizedBookingAccessException() {
            super("You don't have permission to modify this booking");
        }
    }

    /** No arena with this id exists (verified via the Arena Service). */
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public static class ArenaNotFoundException extends RuntimeException {
        public ArenaNotFoundException(Long arenaId) {
            super("Arena not found with id: " + arenaId);
        }
    }

    /** Cancelling a booking that is already cancelled is a conflict, not a success. */
    @ResponseStatus(HttpStatus.CONFLICT)
    public static class BookingAlreadyCancelledException extends RuntimeException {
        public BookingAlreadyCancelledException(Long id) {
            super("Booking " + id + " is already cancelled");
        }
    }

    /**
     * An Idempotency-Key was reused with a different payload than it
     * first created a booking for. 422 (not 409): the request is
     * well-formed, but it conflicts with what the key already means.
     * The client must generate a fresh key for a new booking.
     */
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public static class IdempotencyKeyReuseException extends RuntimeException {
        public IdempotencyKeyReuseException() {
            super("Idempotency-Key was already used with a different booking request");
        }
    }

    /** The Arena Service could not be reached, so the booking cannot be verified. */
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public static class ArenaServiceUnavailableException extends RuntimeException {
        public ArenaServiceUnavailableException(Throwable cause) {
            super("Arena Service is unavailable — booking cannot be verified right now", cause);
        }
    }
}