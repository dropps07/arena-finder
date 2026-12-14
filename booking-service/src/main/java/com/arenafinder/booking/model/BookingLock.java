package com.arenafinder.booking.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A named row whose only job is to be locked.
 *
 * Booking creation must serialise per arena+day (so the overlap
 * check and the insert cannot interleave across requests or service
 * instances) and per idempotency key. There is no arena row in this
 * database to lock — arenas live in arena-service — so we lock a row
 * in our own database instead: one row per lock key, e.g.
 * "arena:7:2026-12-20" or "idem:5:<uuid>".
 *
 * Rows are created on demand (BookingLockManager.ensureLocks) and
 * never deleted; they are tiny and bounded by arenas × days booked
 * plus idempotency keys used. The unique constraint on lockKey is
 * what makes concurrent first-creation safe: exactly one creator
 * wins, the others see the row.
 */
@Entity
@Table(name = "booking_locks")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BookingLock {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 200)
    private String lockKey;
}
