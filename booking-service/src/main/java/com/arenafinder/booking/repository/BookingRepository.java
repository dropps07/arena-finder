package com.arenafinder.booking.repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.arenafinder.booking.model.Booking;

@Repository
public interface BookingRepository extends JpaRepository<Booking, Long> {

    List<Booking> findByUserId(Long userId);

    /** Row lock for state transitions that move money (cancel/refund,
     *  confirm, late-capture auto-refund): concurrent requests for the
     *  same booking serialise here, so a refund can only be issued by
     *  the transaction that wins the lock and flips the state. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b WHERE b.id = :id")
    Optional<Booking> findByIdForUpdate(@Param("id") Long id);

    /** Availability: CONFIRMED bookings plus live (unexpired) PENDING
     *  holds. Held slots are not free — offering one just produces a
     *  409 at booking time. Expired holds block nothing. */
    @Query("SELECT b FROM Booking b WHERE b.arenaId = :arenaId AND b.date = :date "
            + "AND (b.status = :confirmed OR (b.status = :pending AND b.holdExpiresAt > :now)) "
            + "ORDER BY b.startTime")
    List<Booking> findBlockingBookings(@Param("arenaId") Long arenaId,
            @Param("date") LocalDate date,
            @Param("confirmed") Booking.Status confirmed,
            @Param("pending") Booking.Status pending,
            @Param("now") LocalDateTime now);

    /** The booking a given Idempotency-Key already created for this
     *  user, if any — the replay lookup. Keys are scoped per user,
     *  so two users may reuse the same key value independently. */
    Optional<Booking> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    List<Booking> findByArenaId(Long arenaId);

    /** Booked (CONFIRMED) intervals for one arena on one day — the
     *  read side of availability. Cancelled bookings do not block a
     *  slot, and other arenas/days are never returned. Used by the
     *  AI service (GET /bookings/availability) to check a slot
     *  before it books; it returns times only, no user data. */
    List<Booking> findByArenaIdAndDateAndStatus(
            Long arenaId, LocalDate date, Booking.Status status);

    /**
     * OVERLAP check — the fix for double-booking, extended for
     * payment holds (slice 1).
     *
     * The old code only checked for an exact start-time match, so
     * 10:00–12:00 and 11:00–13:00 on the same arena and day both
     * succeeded. Two bookings overlap when:
     *   existing.startTime < new.endTime AND existing.endTime > new.startTime
     *
     * Times are zero-padded "HH:mm" strings (enforced by validation on
     * the DTO), so lexicographic comparison is chronological comparison.
     *
     * A slot is blocked by a CONFIRMED booking, or by a PENDING
     * booking whose 15-minute hold has not expired yet — otherwise two
     * users could hold the same slot and both pay. An expired PENDING
     * hold (holdExpiresAt in the past) blocks nothing, so the check
     * stays correct even if the 5-minute sweeper has not run yet.
     *
     * This check alone is not enough under concurrency: two requests can
     * both pass it and then both save. createBooking() therefore also
     * runs at SERIALIZABLE isolation, so the database rejects the second
     * concurrent writer. See BookingService.
     */
    @Query("SELECT COUNT(b) > 0 FROM Booking b WHERE b.arenaId = :arenaId "
            + "AND b.date = :date "
            + "AND ((b.status = :confirmed) "
            + "OR (b.status = :pending AND b.holdExpiresAt > :now)) "
            + "AND b.startTime < :endTime AND b.endTime > :startTime")
    boolean existsOverlappingBookingIncludingHolds(
            @Param("arenaId") Long arenaId,
            @Param("date") LocalDate date,
            @Param("confirmed") Booking.Status confirmed,
            @Param("pending") Booking.Status pending,
            @Param("now") LocalDateTime now,
            @Param("startTime") String startTime,
            @Param("endTime") String endTime);

    /**
     * PENDING bookings whose hold has expired — the input to the
     * 5-minute sweeper (PaymentService.expireHolds). CONFIRMED
     * bookings never have a live hold, so only PENDING rows are
     * ever returned.
     */
    /** Slice 4: bookings across all arenas an owner owns, in a
     *  date range, chronological. Caller must pass a non-empty list
     *  (empty IN lists are not portable SQL). */
    List<Booking> findByArenaIdInAndDateBetweenOrderByDateAscStartTimeAsc(
            List<Long> arenaIds, LocalDate from, LocalDate to);

    List<Booking> findByHoldExpiresAtBeforeAndStatus(
            LocalDateTime holdExpiresAt, Booking.Status status);
}
