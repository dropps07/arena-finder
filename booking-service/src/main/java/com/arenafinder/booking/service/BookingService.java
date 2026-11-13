package com.arenafinder.booking.service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.arenafinder.booking.dto.BookingDTOs.BookedSlot;
import com.arenafinder.booking.dto.BookingDTOs.BookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.CreateBookingRequest;
import com.arenafinder.booking.exception.BookingException.ArenaNotFoundException;
import com.arenafinder.booking.exception.BookingException.BookingAlreadyCancelledException;
import com.arenafinder.booking.exception.BookingException.BookingNotFoundException;
import com.arenafinder.booking.exception.BookingException.SlotAlreadyBookedException;
import com.arenafinder.booking.exception.BookingException.UnauthorizedBookingAccessException;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.repository.BookingRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Booking rules, in order:
 * 1. Times must be valid and end after start (also enforced by @Pattern
 *    on the DTO — this is the defence in depth for direct callers).
 * 2. The arena must exist, verified through the Arena Service REST API
 *    (never its database). The old code booked arena #999999 happily.
 * 3. No overlapping CONFIRMED booking for the same arena and day.
 *    The old code only rejected an exact start-time match, so
 *    10:00–12:00 and 11:00–13:00 both succeeded.
 * 4. Price is computed from the arena's pricePerHour × hours.
 *    The old code hardcoded totalPrice to 0.0.
 * 5. A BOOKING_CREATED event is published to Kafka after the save.
 *
 * CONCURRENCY: the overlap check is a read followed by a write, so
 * two concurrent requests can both pass it. This method therefore
 * runs at SERIALIZABLE isolation — PostgreSQL rejects the second
 * concurrent writer with a serialization failure (which surfaces as
 * a 500 today; a retry policy is a known follow-up, see CHANGES.md).
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class BookingService {

    private final BookingRepository bookingRepository;
    private final ArenaClient arenaClient;
    private final BookingEventPublisher eventPublisher;

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public BookingResponse createBooking(CreateBookingRequest request, Long userId) {
        log.info("Creating booking for arena: {} by user: {}", request.getArenaId(), userId);

        LocalTime start = parseTime(request.getStartTime(), "startTime");
        LocalTime end = parseTime(request.getEndTime(), "endTime");
        if (!end.isAfter(start)) {
            throw new IllegalArgumentException("endTime must be after startTime");
        }

        // The arena must exist, and we need its price. Fail closed if
        // the Arena Service is down (see ArenaClient).
        ArenaClient.ArenaInfo arena = arenaClient.getArena(request.getArenaId())
                .orElseThrow(() -> new ArenaNotFoundException(request.getArenaId()));

        boolean slotTaken = bookingRepository.existsOverlappingBooking(
                request.getArenaId(),
                request.getDate(),
                Booking.Status.CONFIRMED,
                request.getStartTime(),
                request.getEndTime());

        if (slotTaken) {
            throw new SlotAlreadyBookedException();
        }

        double hours = Duration.between(start, end).toMinutes() / 60.0;
        double totalPrice = Math.round(arena.pricePerHour() * hours * 100.0) / 100.0;

        Booking booking = Booking.builder()
                .arenaId(request.getArenaId())
                .userId(userId)
                .date(request.getDate())
                .startTime(request.getStartTime())
                .endTime(request.getEndTime())
                .status(Booking.Status.CONFIRMED)
                .totalPrice(totalPrice)
                .build();

        booking = bookingRepository.save(booking);
        log.info("Booking created with ID: {} ({} INR)", booking.getId(), totalPrice);

        eventPublisher.publishBookingCreated(booking);
        return mapToResponse(booking);
    }

    public BookingResponse getBookingById(Long id, Long userId) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new BookingNotFoundException(id));

        if (!booking.getUserId().equals(userId)) {
            throw new UnauthorizedBookingAccessException();
        }
        return mapToResponse(booking);
    }

    public List<BookingResponse> getMyBookings(Long userId) {
        return bookingRepository.findByUserId(userId).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    /**
     * Availability for one arena on one day: the CONFIRMED bookings
     * only. Cancelled bookings free their slot (they are not
     * returned), and the caller — the AI service — computes free
     * slots from these intervals plus the arena's open/close times.
     * No user data is returned, so this is safe to call without
     * knowing who is asking.
     */
    public List<BookedSlot> getAvailability(Long arenaId, LocalDate date) {
        return bookingRepository.findByArenaIdAndDateAndStatus(
                        arenaId, date, Booking.Status.CONFIRMED).stream()
                .map(b -> new BookedSlot(b.getStartTime(), b.getEndTime()))
                .collect(Collectors.toList());
    }

    @Transactional
    public BookingResponse cancelBooking(Long id, Long userId) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new BookingNotFoundException(id));

        if (!booking.getUserId().equals(userId)) {
            throw new UnauthorizedBookingAccessException();
        }
        if (booking.getStatus() == Booking.Status.CANCELLED) {
            throw new BookingAlreadyCancelledException(id);
        }

        booking.setStatus(Booking.Status.CANCELLED);
        booking = bookingRepository.save(booking);
        log.info("Booking {} cancelled", id);
        return mapToResponse(booking);
    }

    /** Times arrive as "HH:mm" (validated by the DTO pattern); parse defensively anyway. */
    static LocalTime parseTime(String value, String field) {
        try {
            return LocalTime.parse(value);
        } catch (Exception e) {
            throw new IllegalArgumentException(field + " must be HH:mm (24-hour), got: " + value);
        }
    }

    private BookingResponse mapToResponse(Booking booking) {
        BookingResponse response = new BookingResponse();
        response.setId(booking.getId());
        response.setArenaId(booking.getArenaId());
        response.setUserId(booking.getUserId());
        response.setDate(booking.getDate());
        response.setStartTime(booking.getStartTime());
        response.setEndTime(booking.getEndTime());
        response.setStatus(booking.getStatus().name());
        response.setTotalPrice(booking.getTotalPrice());
        return response;
    }
}
