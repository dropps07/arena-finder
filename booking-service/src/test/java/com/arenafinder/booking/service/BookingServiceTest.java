package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.arenafinder.booking.dto.BookingDTOs.BookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.CreateBookingRequest;
import com.arenafinder.booking.exception.BookingException.ArenaNotFoundException;
import com.arenafinder.booking.exception.BookingException.BookingAlreadyCancelledException;
import com.arenafinder.booking.exception.BookingException.SlotAlreadyBookedException;
import com.arenafinder.booking.exception.BookingException.UnauthorizedBookingAccessException;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.repository.BookingRepository;

/**
 * Unit tests for BookingService — repository, arena client, and event
 * publisher are all mocked; no database, no Kafka, no Arena Service.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BookingService Unit Tests")
class BookingServiceTest {

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private ArenaClient arenaClient;

    @Mock
    private BookingEventPublisher eventPublisher;

    @InjectMocks
    private BookingService bookingService;

    private CreateBookingRequest request(String start, String end) {
        CreateBookingRequest r = new CreateBookingRequest();
        r.setArenaId(1L);
        r.setDate(LocalDate.of(2026, 12, 20));
        r.setStartTime(start);
        r.setEndTime(end);
        return r;
    }

    private void arenaExists(double pricePerHour) {
        when(arenaClient.getArena(1L)).thenReturn(Optional.of(
                new ArenaClient.ArenaInfo(1L, "Sunrise Turf", pricePerHour, "06:00", "22:00")));
    }

    private void noOverlap() {
        when(bookingRepository.existsOverlappingBooking(
                any(), any(), any(), any(), any())).thenReturn(false);
    }

    @Test
    @DisplayName("Overlapping slot is rejected (11:00-13:00 after 10:00-12:00)")
    void createBooking_overlappingSlot_throws() {
        // The old code only checked for an exact start-time match, so
        // 10:00–12:00 and 11:00–13:00 on the same arena both succeeded.
        arenaExists(500.0);
        when(bookingRepository.existsOverlappingBooking(
                any(), any(), any(), any(), any())).thenReturn(true);

        assertThatThrownBy(() -> bookingService.createBooking(request("11:00", "13:00"), 5L))
                .isInstanceOf(SlotAlreadyBookedException.class);
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Exact duplicate slot is rejected")
    void createBooking_exactDuplicate_throws() {
        arenaExists(500.0);
        when(bookingRepository.existsOverlappingBooking(
                any(), any(), any(), any(), any())).thenReturn(true);

        assertThatThrownBy(() -> bookingService.createBooking(request("10:00", "12:00"), 5L))
                .isInstanceOf(SlotAlreadyBookedException.class);
    }

    @Test
    @DisplayName("End before start is rejected")
    void createBooking_endBeforeStart_throws() {
        assertThatThrownBy(() -> bookingService.createBooking(request("12:00", "10:00"), 5L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("endTime");
        verify(arenaClient, never()).getArena(any());
    }

    @Test
    @DisplayName("Booking a non-existent arena is rejected (404)")
    void createBooking_unknownArena_throws() {
        when(arenaClient.getArena(1L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> bookingService.createBooking(request("10:00", "12:00"), 5L))
                .isInstanceOf(ArenaNotFoundException.class);
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Valid booking prices from the arena rate and publishes an event")
    void createBooking_valid_computesPriceAndPublishes() {
        // The old code hardcoded totalPrice to 0.0 and never published
        // any Kafka event.
        arenaExists(500.0);
        noOverlap();
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> {
            Booking saved = inv.getArgument(0);
            saved.setId(42L);
            return saved;
        });

        BookingResponse response = bookingService.createBooking(request("10:00", "12:00"), 5L);

        assertThat(response.getTotalPrice()).isEqualTo(1000.0); // 500 × 2 hours
        assertThat(response.getStatus()).isEqualTo("CONFIRMED");
        verify(eventPublisher).publishBookingCreated(any(Booking.class));
    }

    @Test
    @DisplayName("A half-hour booking is priced pro-rata")
    void createBooking_halfHour_pricedProRata() {
        arenaExists(500.0);
        noOverlap();
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> {
            Booking saved = inv.getArgument(0);
            saved.setId(43L);
            return saved;
        });

        BookingResponse response = bookingService.createBooking(request("10:00", "10:30"), 5L);

        assertThat(response.getTotalPrice()).isEqualTo(250.0);
    }

    @Test
    @DisplayName("Cancelling an already-cancelled booking returns 409")
    void cancelBooking_alreadyCancelled_throws() {
        Booking cancelled = Booking.builder()
                .id(1L).arenaId(1L).userId(5L)
                .date(LocalDate.of(2026, 12, 20))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CANCELLED)
                .totalPrice(1000.0)
                .build();
        when(bookingRepository.findById(1L)).thenReturn(Optional.of(cancelled));

        assertThatThrownBy(() -> bookingService.cancelBooking(1L, 5L))
                .isInstanceOf(BookingAlreadyCancelledException.class);
    }

    @Test
    @DisplayName("A booking cannot be read by another user")
    void getBookingById_otherUser_throws() {
        Booking booking = Booking.builder()
                .id(1L).arenaId(1L).userId(5L)
                .date(LocalDate.of(2026, 12, 20))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CONFIRMED)
                .totalPrice(1000.0)
                .build();
        when(bookingRepository.findById(1L)).thenReturn(Optional.of(booking));

        assertThatThrownBy(() -> bookingService.getBookingById(1L, 99L))
                .isInstanceOf(UnauthorizedBookingAccessException.class);
    }

    // ------------------------------------------------------------------
    // Availability (§13) — the read side the AI checks before booking.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Availability returns the CONFIRMED bookings for that arena and day")
    void getAvailability_confirmedOnlyForArenaAndDay() {
        LocalDate date = LocalDate.of(2026, 12, 20);
        Booking first = Booking.builder()
                .id(1L).arenaId(1L).userId(5L).date(date)
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CONFIRMED).totalPrice(1000.0).build();
        Booking second = Booking.builder()
                .id(2L).arenaId(1L).userId(6L).date(date)
                .startTime("18:00").endTime("20:00")
                .status(Booking.Status.CONFIRMED).totalPrice(1000.0).build();
        when(bookingRepository.findByArenaIdAndDateAndStatus(1L, date, Booking.Status.CONFIRMED))
                .thenReturn(List.of(first, second));

        List<com.arenafinder.booking.dto.BookingDTOs.BookedSlot> slots =
                bookingService.getAvailability(1L, date);

        assertThat(slots).containsExactly(
                new com.arenafinder.booking.dto.BookingDTOs.BookedSlot("10:00", "12:00"),
                new com.arenafinder.booking.dto.BookingDTOs.BookedSlot("18:00", "20:00"));
        verify(bookingRepository).findByArenaIdAndDateAndStatus(1L, date, Booking.Status.CONFIRMED);
    }

    @Test
    @DisplayName("Availability is empty when nothing is booked that day")
    void getAvailability_noneBooked_empty() {
        LocalDate date = LocalDate.of(2026, 12, 20);
        when(bookingRepository.findByArenaIdAndDateAndStatus(1L, date, Booking.Status.CONFIRMED))
                .thenReturn(List.of());

        assertThat(bookingService.getAvailability(1L, date)).isEmpty();
    }
}
