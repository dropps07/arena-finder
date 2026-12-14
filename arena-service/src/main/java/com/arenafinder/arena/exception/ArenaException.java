package com.arenafinder.arena.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

public class ArenaException {
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public static class ArenaNotFoundException extends RuntimeException {
        public ArenaNotFoundException(Long id) {
            super("Arena not found with id: " + id); // 404: Resource doesnt exist, 409: conflict (duplicate)
        }
    }

    @ResponseStatus(HttpStatus.FORBIDDEN) // 401: Unauthorized, 403: Forbidden
    public static class UnauthorizedArenaAccessException extends RuntimeException {
        public UnauthorizedArenaAccessException() {
            super("Not Authorized");
        }
    }

    /** Slice 3 delete guard: arena still has future bookings. */
    @ResponseStatus(HttpStatus.CONFLICT)
    public static class ArenaHasFutureBookingsException extends RuntimeException {
        public ArenaHasFutureBookingsException(Long id, long upcomingCount) {
            super("Arena " + id + " has " + upcomingCount
                    + " upcoming booking(s) — it cannot be deleted until they pass or are cancelled");
        }
    }

    /** Booking Service unreachable during the delete guard — fail
     *  closed (refuse delete) rather than orphan paid bookings. */
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public static class BookingServiceUnavailableException extends RuntimeException {
        public BookingServiceUnavailableException(Throwable cause) {
            super("Booking Service is unavailable — arena not deleted", cause);
        }
    }
}
