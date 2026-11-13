package com.arenafinder.booking.repository;

import java.time.LocalDate;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.arenafinder.booking.model.Booking;

@Repository
public interface BookingRepository extends JpaRepository<Booking, Long> {

    List<Booking> findByUserId(Long userId);

    List<Booking> findByArenaId(Long arenaId);

    /** Booked (CONFIRMED) intervals for one arena on one day — the
     *  read side of availability. Cancelled bookings do not block a
     *  slot, and other arenas/days are never returned. Used by the
     *  AI service (GET /bookings/availability) to check a slot
     *  before it books; it returns times only, no user data. */
    List<Booking> findByArenaIdAndDateAndStatus(
            Long arenaId, LocalDate date, Booking.Status status);

    /**
     * OVERLAP check — the fix for double-booking.
     *
     * The old code only checked for an exact start-time match, so
     * 10:00–12:00 and 11:00–13:00 on the same arena and day both
     * succeeded. Two bookings overlap when:
     *   existing.startTime < new.endTime AND existing.endTime > new.startTime
     *
     * Times are zero-padded "HH:mm" strings (enforced by validation on
     * the DTO), so lexicographic comparison is chronological comparison.
     *
     * This check alone is not enough under concurrency: two requests can
     * both pass it and then both save. createBooking() therefore also
     * runs at SERIALIZABLE isolation, so the database rejects the second
     * concurrent writer. See BookingService.
     */
    @Query("SELECT COUNT(b) > 0 FROM Booking b WHERE b.arenaId = :arenaId "
            + "AND b.date = :date AND b.status = :status "
            + "AND b.startTime < :endTime AND b.endTime > :startTime")
    boolean existsOverlappingBooking(
            @Param("arenaId") Long arenaId,
            @Param("date") LocalDate date,
            @Param("status") Booking.Status status,
            @Param("startTime") String startTime,
            @Param("endTime") String endTime);
}
