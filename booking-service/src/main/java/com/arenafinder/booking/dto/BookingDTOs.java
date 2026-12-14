package com.arenafinder.booking.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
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
        @Positive(message = "Arena ID must be positive")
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
        /** When the 15-minute payment hold expires; null once the
         *  booking is CONFIRMED or CANCELLED, or for rows created
         *  before holds existed. */
        private LocalDateTime holdExpiresAt;
        /** UNPAID / PAID / REFUNDED / PARTIALLY_REFUNDED. */
        private String paymentStatus;
        /** Refunded rupees after a paid cancellation (slice 5);
         *  null when nothing was refunded. Set by cancel flow via
         *  PaymentService — not stored on the booking row itself. */
        private Double refundAmount;
    }

    /**
     * One booked interval, as returned by GET /bookings/availability.
     * Times only — no user id, no booking id — so the endpoint
     * exposes nothing personal about who booked.
     */
    public record BookedSlot(String startTime, String endTime) {
    }

    /** Slice 3: booking counts for one arena — the delete guard in
     *  arena-service refuses to delete an arena with future bookings. */
    @Data
    public static class ArenaBookingSummary {
        private Long arenaId;
        private long confirmedCount;
        private long upcomingConfirmedCount;
        private long upcomingPendingHoldCount;
        /** Future CONFIRMED + unexpired PENDING holds. >0 blocks delete. */
        private long upcomingCount;
    }

    /** Slice 4: one booking on an arena the caller owns. */
    @Data
    public static class OwnerBookingResponse {
        private Long id;
        private Long arenaId;
        private String arenaName;
        private Long userId;
        private LocalDate date;
        private String startTime;
        private String endTime;
        private String status;
        private Double totalPrice;
        private String paymentStatus;
    }

    /** Slice 4: revenue over a period. totalRevenue sums only
     *  CONFIRMED + PAID bookings; refundedAmount is reported
     *  separately (refunded bookings are CANCELLED, so they are
     *  already excluded — subtracting again would double-count). */
    @Data
    public static class OwnerRevenueResponse {
        private LocalDate from;
        private LocalDate to;
        private String currency;
        private double totalRevenue;
        private long bookingCount;
        private long paidCount;
        private double refundedAmount;
        private java.util.List<ArenaRevenue> perArena;

        @Data
        public static class ArenaRevenue {
            private Long arenaId;
            private String arenaName;
            private double revenue;
            private long paidCount;
        }
    }
}
