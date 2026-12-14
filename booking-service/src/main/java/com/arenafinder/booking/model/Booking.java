package com.arenafinder.booking.model;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "bookings", uniqueConstraints = @UniqueConstraint(
        name = "uq_booking_user_idempotency_key",
        columnNames = {"userId", "idempotencyKey"}))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Booking {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long arenaId;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private LocalDate date;

    @Column(nullable = false)
    private String startTime;

    @Column(nullable = false)
    private String endTime;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(nullable = false)
    private Double totalPrice;

    /**
     * When the 15-minute payment hold expires (slice 1). Null for
     * bookings created before holds existed, and for CONFIRMED
     * bookings the hold no longer matters — only PENDING rows with a
     * future holdExpiresAt block their slot.
     */
    @Column
    private LocalDateTime holdExpiresAt;

    /**
     * Whether this booking has been paid for. The column is nullable
     * on purpose: hibernate ddl-auto=update cannot add a NOT NULL
     * column to a table that already has rows, and rows created before
     * this column existed have NULL here — which reads as UNPAID (see
     * BookingService.mapToResponse). New bookings always set UNPAID.
     */
    @Enumerated(EnumType.STRING)
    @Column
    @Builder.Default
    private PaymentStatus paymentStatus = PaymentStatus.UNPAID;

    /**
     * Client-supplied Idempotency-Key for POST /bookings (nullable:
     * the header is optional, and rows created before idempotency
     * existed have NULL). Unique per user — the database backstop
     * behind the lock-row serialisation in BookingService: even if
     * two identical retries somehow raced past the lock, the second
     * insert cannot create a duplicate booking. NULL keys never
     * collide (SQL unique constraints ignore NULLs), so keyless
     * bookings are unaffected.
     */
    @Column(length = 128)
    private String idempotencyKey;

    /**
     * SHA-256 of the create payload (arena, date, start, end) that
     * the idempotency key was first used with. A replay with the
     * same key and the same fingerprint returns this booking; the
     * same key with a different fingerprint is a client bug and is
     * rejected 422 instead of silently returning the wrong booking.
     */
    @Column(length = 64)
    private String requestFingerprint;

    public enum Status {
        PENDING,
        CONFIRMED,
        CANCELLED
    }

    public enum PaymentStatus {
        UNPAID,
        PAID,
        REFUNDED,
        PARTIALLY_REFUNDED
    }
}