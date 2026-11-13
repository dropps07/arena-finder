package com.arenafinder.booking.dto;

import java.time.LocalDate;

import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

public class BookingDTOs {

    /**
     * Times are "HH:mm" strings (24-hour clock, zero-padded).
     * The pattern matters: the overlap check in the repository compares
     * times lexicographically, which is only correct for zero-padded
     * 24-hour times ("09:00" < "10:00"). "9:00" would break it.
     */
    static final String TIME_PATTERN = "^([01]\\d|2[0-3]):[0-5]\\d$";

    @Data
    public static class CreateBookingRequest {

        @NotNull(message = "Arena ID is required")
        private Long arenaId;

        @NotNull(message = "Date is required")
        @FutureOrPresent(message = "Date must be today or in the future")
        private LocalDate date;

        @NotNull(message = "Start time is required")
        @Pattern(regexp = TIME_PATTERN, message = "Start time must be HH:mm (24-hour)")
        private String startTime;

        @NotNull(message = "End time is required")
        @Pattern(regexp = TIME_PATTERN, message = "End time must be HH:mm (24-hour)")
        private String endTime;
    }

    @Data
    public static class BookingResponse {
        private Long id;
        private Long arenaId;
        private Long userId;
        private LocalDate date;
        private String startTime;
        private String endTime;
        private String status;
        private Double totalPrice;
    }

    /**
     * One booked interval, as returned by GET /bookings/availability.
     * Times only — no user id, no booking id — so the endpoint
     * exposes nothing personal about who booked.
     */
    public record BookedSlot(String startTime, String endTime) {
    }
}
