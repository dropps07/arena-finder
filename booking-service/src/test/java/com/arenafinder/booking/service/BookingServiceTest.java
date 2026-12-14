package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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

    @Mock
    private BookingLockManager lockManager;

    @Mock
    private PaymentService paymentService;

    @Mock
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @org.mockito.Spy
    private java.time.Clock clock = java.time.Clock.fixed(
            java.time.LocalDateTime.of(2026, 12, 15, 10, 0)
                    .atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant(),
            java.time.ZoneId.of("Asia/Kolkata"));

    @InjectMocks
    private BookingService bookingService;

    @org.junit.jupiter.api.BeforeEach
    void stubTransactionTemplate() {
        // BookingService runs check-and-insert through a
        // TransactionTemplate; give it a mock transaction so the
        // callback executes exactly as it would in production.
        org.mockito.Mockito.lenient()
                .when(transactionManager.getTransaction(any()))
                .thenReturn(mock(org.springframework.transaction.TransactionStatus.class));
    }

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
        when(bookingRepository.existsOverlappingBookingIncludingHolds(
                any(), any(), any(), any(), any(), any(), any())).thenReturn(false);
    }

    @Test
    @DisplayName("Overlapping slot is rejected (11:00-13:00 after 10:00-12:00)")
    void createBooking_overlappingSlot_throws() {
        // The old code only checked for an exact start-time match, so
        // 10:00–12:00 and 11:00–13:00 on the same arena both succeeded.
        arenaExists(500.0);
        when(bookingRepository.existsOverlappingBookingIncludingHolds(
                any(), any(), any(), any(), any(), any(), any())).thenReturn(true);

        assertThatThrownBy(() -> bookingService.createBooking(request("11:00", "13:00"), 5L))
                .isInstanceOf(SlotAlreadyBookedException.class);
        verify(bookingRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("Exact duplicate slot is rejected")
    void createBooking_exactDuplicate_throws() {
        arenaExists(500.0);
        when(bookingRepository.existsOverlappingBookingIncludingHolds(
                any(), any(), any(), any(), any(), any(), any())).thenReturn(true);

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
        verify(bookingRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("Valid booking prices from the arena rate and creates a PENDING hold, no event yet")
    void createBooking_valid_createsPendingHoldWithoutPublishing() {
        // The old code hardcoded totalPrice to 0.0, confirmed the
        // booking immediately, and published BOOKING_CREATED here.
        // Since slice 1 a new booking is a 15-minute PENDING hold:
        // the event is published only by confirmBookingAfterPayment(),
        // once payment succeeds — downstream services never hear
        // about a booking that was never paid for.
        arenaExists(500.0);
        noOverlap();
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenAnswer(inv -> {
            Booking saved = inv.getArgument(0);
            saved.setId(42L);
            return saved;
        });

        BookingResponse response = bookingService.createBooking(request("10:00", "12:00"), 5L);

        assertThat(response.getTotalPrice()).isEqualTo(1000.0); // 500 × 2 hours
        assertThat(response.getStatus()).isEqualTo("PENDING");
        assertThat(response.getPaymentStatus()).isEqualTo("UNPAID");
        assertThat(response.getHoldExpiresAt()).isNotNull()
                .isAfter(java.time.LocalDateTime.of(2026,12,15,10,0).plusMinutes(14))
                .isBefore(java.time.LocalDateTime.of(2026,12,15,10,0).plusMinutes(16));
        verify(eventPublisher, never()).publishBookingCreated(any(Booking.class));
    }

    @Test
    @DisplayName("A slot held by an unexpired PENDING booking is rejected")
    void createBooking_unexpiredPendingHold_blocksSlot() {
        // The overlap check counts CONFIRMED bookings plus PENDING
        // holds whose holdExpiresAt is in the future, so two users
        // cannot hold the same slot and both pay.
        arenaExists(500.0);
        when(bookingRepository.existsOverlappingBookingIncludingHolds(
                any(), any(), any(), any(), any(), any(), any())).thenReturn(true);

        assertThatThrownBy(() -> bookingService.createBooking(request("10:00", "12:00"), 5L))
                .isInstanceOf(SlotAlreadyBookedException.class);
        verify(bookingRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("A half-hour booking is priced pro-rata")
    void createBooking_halfHour_pricedProRata() {
        arenaExists(500.0);
        noOverlap();
        when(bookingRepository.saveAndFlush(any(Booking.class))).thenAnswer(inv -> {
            Booking saved = inv.getArgument(0);
            saved.setId(43L);
            return saved;
        });

        BookingResponse response = bookingService.createBooking(request("10:00", "10:30"), 5L);

        assertThat(response.getTotalPrice()).isEqualTo(250.0);
        assertThat(response.getStatus()).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------
    // confirmBookingAfterPayment (§ slice 1) — the only place a
    // booking becomes CONFIRMED now, and the only place
    // BOOKING_CREATED is published.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Confirming a PENDING booking flips it to CONFIRMED + PAID and publishes")
    void confirmBookingAfterPayment_pending_confirmsAndPublishes() {
        Booking pending = Booking.builder()
                .id(1L).arenaId(1L).userId(5L)
                .date(LocalDate.of(2026, 12, 20))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.PENDING)
                .paymentStatus(Booking.PaymentStatus.UNPAID)
                .holdExpiresAt(java.time.LocalDateTime.of(2026,12,15,10,0).plusMinutes(15))
                .totalPrice(1000.0)
                .build();
        when(bookingRepository.findById(1L)).thenReturn(Optional.of(pending));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        BookingResponse response = bookingService.confirmBookingAfterPayment(1L);

        assertThat(response.getStatus()).isEqualTo("CONFIRMED");
        assertThat(response.getPaymentStatus()).isEqualTo("PAID");
        verify(eventPublisher).publishBookingCreated(any(Booking.class));
    }

    @Test
    @DisplayName("Confirming an already-CONFIRMED booking is a 409 and publishes nothing")
    void confirmBookingAfterPayment_alreadyConfirmed_throws() {
        Booking confirmed = Booking.builder()
                .id(1L).arenaId(1L).userId(5L)
                .date(LocalDate.of(2026, 12, 20))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CONFIRMED)
                .paymentStatus(Booking.PaymentStatus.PAID)
                .totalPrice(1000.0)
                .build();
        when(bookingRepository.findById(1L)).thenReturn(Optional.of(confirmed));

        assertThatThrownBy(() -> bookingService.confirmBookingAfterPayment(1L))
                .isInstanceOf(com.arenafinder.booking.exception.PaymentException
                        .BookingNotPayableException.class);
        verify(eventPublisher, never()).publishBookingCreated(any(Booking.class));
    }

    @Test
    @DisplayName("Cancelling an already-cancelled booking is idempotent (slice 5)")
    void cancelBooking_alreadyCancelled_idempotent() {
        Booking cancelled = Booking.builder()
                .id(1L).arenaId(1L).userId(5L)
                .date(LocalDate.of(2026, 12, 20))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CANCELLED)
                .totalPrice(1000.0)
                .build();
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(cancelled));

        BookingResponse response = bookingService.cancelBooking(1L, 5L);

        assertThat(response.getStatus()).isEqualTo("CANCELLED");
        verify(paymentService, never()).refundAndCancel(any(Booking.class));
        verify(eventPublisher, never()).publishBookingCancelled(any(Booking.class));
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
    @DisplayName("Availability returns CONFIRMED bookings and live holds for that arena and day")
    void getAvailability_confirmedAndLiveHoldsForArenaAndDay() {
        LocalDate date = LocalDate.of(2026, 12, 20);
        Booking first = Booking.builder()
                .id(1L).arenaId(1L).userId(5L).date(date)
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CONFIRMED).totalPrice(1000.0).build();
        Booking second = Booking.builder()
                .id(2L).arenaId(1L).userId(6L).date(date)
                .startTime("18:00").endTime("20:00")
                .status(Booking.Status.CONFIRMED).totalPrice(1000.0).build();
        when(bookingRepository.findBlockingBookings(eq(1L), eq(date),
                eq(Booking.Status.CONFIRMED), eq(Booking.Status.PENDING), any()))
                .thenReturn(List.of(first, second));

        List<com.arenafinder.booking.dto.BookingDTOs.BookedSlot> slots =
                bookingService.getAvailability(1L, date);

        assertThat(slots).containsExactly(
                new com.arenafinder.booking.dto.BookingDTOs.BookedSlot("10:00", "12:00"),
                new com.arenafinder.booking.dto.BookingDTOs.BookedSlot("18:00", "20:00"));
        verify(bookingRepository).findBlockingBookings(eq(1L), eq(date),
                eq(Booking.Status.CONFIRMED), eq(Booking.Status.PENDING), any());
    }

    @Test
    @DisplayName("Availability is empty when nothing is booked that day")
    void getAvailability_noneBooked_empty() {
        LocalDate date = LocalDate.of(2026, 12, 20);
        when(bookingRepository.findBlockingBookings(any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        assertThat(bookingService.getAvailability(1L, date)).isEmpty();
    }

    // ── Slices 3-5: owner view, delete-guard counts, paid cancel ──

    private Booking bookingOn(Long id, Long arenaId, Booking.Status status,
                              Booking.PaymentStatus pay, double price,
                              java.time.LocalDate date) {
        return Booking.builder().id(id).arenaId(arenaId).userId(5L)
                .date(date).startTime("10:00").endTime("12:00")
                .status(status).paymentStatus(pay).totalPrice(price)
                .holdExpiresAt(status == Booking.Status.PENDING
                        ? java.time.LocalDateTime.of(2026,12,15,10,0).plusMinutes(10) : null)
                .build();
    }

    @Test
    @DisplayName("Owner bookings: only own arenas, arena name mapped")
    void getOwnerBookings_onlyOwnArenas() {
        java.time.LocalDate from = java.time.LocalDate.of(2026, 12, 1);
        java.time.LocalDate to = java.time.LocalDate.of(2026, 12, 31);
        when(arenaClient.getMyArenas(10L, "ARENA_OWNER")).thenReturn(List.of(
                new ArenaClient.ArenaInfo(1L, "Mine Turf", 500.0, "06:00", "22:00")));
        when(bookingRepository.findByArenaIdInAndDateBetweenOrderByDateAscStartTimeAsc(
                any(), eq(from), eq(to)))
                .thenReturn(List.of(bookingOn(1L, 1L, Booking.Status.CONFIRMED,
                        Booking.PaymentStatus.PAID, 1000.0, from.plusDays(2))));

        var result = bookingService.getOwnerBookings(10L, "ARENA_OWNER", from, to);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getArenaName()).isEqualTo("Mine Turf");
        // Repository is queried with ONLY the owner's arena ids.
        org.mockito.ArgumentCaptor<List<Long>> ids =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(bookingRepository).findByArenaIdInAndDateBetweenOrderByDateAscStartTimeAsc(
                ids.capture(), eq(from), eq(to));
        assertThat(ids.getValue()).containsExactly(1L);
    }

    @Test
    @DisplayName("Player role gets empty owner bookings/revenue, no arena call")
    void ownerViews_player_empty() {
        assertThat(bookingService.getOwnerBookings(5L, "PLAYER", null, null)).isEmpty();
        var revenue = bookingService.getOwnerRevenue(5L, "PLAYER", null, null);
        assertThat(revenue.getTotalRevenue()).isEqualTo(0.0);
        assertThat(revenue.getPerArena()).isEmpty();
        verify(arenaClient, never()).getMyArenas(any(), any());
    }

    @Test
    @DisplayName("Revenue sums only CONFIRMED+PAID, per arena, refunded reported separately")
    void getOwnerRevenue_onlyPaidConfirmed() {
        java.time.LocalDate from = java.time.LocalDate.of(2026, 12, 1);
        java.time.LocalDate to = java.time.LocalDate.of(2026, 12, 31);
        when(arenaClient.getMyArenas(10L, "ARENA_OWNER")).thenReturn(List.of(
                new ArenaClient.ArenaInfo(1L, "A", 500.0, "06:00", "22:00"),
                new ArenaClient.ArenaInfo(2L, "B", 500.0, "06:00", "22:00")));
        when(bookingRepository.findByArenaIdInAndDateBetweenOrderByDateAscStartTimeAsc(
                any(), eq(from), eq(to))).thenReturn(List.of(
                bookingOn(1L, 1L, Booking.Status.CONFIRMED, Booking.PaymentStatus.PAID, 1000.0, from),
                bookingOn(2L, 2L, Booking.Status.CONFIRMED, Booking.PaymentStatus.PAID, 500.0, from),
                bookingOn(3L, 1L, Booking.Status.PENDING, Booking.PaymentStatus.UNPAID, 1000.0, from),
                bookingOn(4L, 1L, Booking.Status.CANCELLED, Booking.PaymentStatus.REFUNDED, 800.0, from),
                bookingOn(5L, 1L, Booking.Status.CANCELLED, Booking.PaymentStatus.PARTIALLY_REFUNDED, 600.0, from)));

        var revenue = bookingService.getOwnerRevenue(10L, "ARENA_OWNER", from, to);

        assertThat(revenue.getTotalRevenue()).isEqualTo(1500.0);
        assertThat(revenue.getPaidCount()).isEqualTo(2);
        assertThat(revenue.getBookingCount()).isEqualTo(5);
        assertThat(revenue.getRefundedAmount()).isEqualTo(1100.0);
        assertThat(revenue.getPerArena()).hasSize(2);
        assertThat(revenue.getPerArena().get(0).getRevenue()).isEqualTo(1000.0);
        assertThat(revenue.getPerArena().get(1).getRevenue()).isEqualTo(500.0);
    }

    @Test
    @DisplayName("Owner with no arenas: empty bookings, zero revenue")
    void ownerViews_noArenas_empty() {
        when(arenaClient.getMyArenas(10L, "ARENA_OWNER")).thenReturn(List.of());
        assertThat(bookingService.getOwnerBookings(10L, "ARENA_OWNER", null, null)).isEmpty();
        assertThat(bookingService.getOwnerRevenue(10L, "ARENA_OWNER", null, null)
                .getTotalRevenue()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("Delete-guard summary counts upcoming confirmed + live holds only")
    void getArenaBookingSummary_countsUpcoming() {
        java.time.LocalDate future = java.time.LocalDate.of(2026,12,15).plusDays(3);
        java.time.LocalDate past = java.time.LocalDate.of(2026,12,15).minusDays(3);
        when(bookingRepository.findByArenaId(1L)).thenReturn(List.of(
                bookingOn(1L, 1L, Booking.Status.CONFIRMED, Booking.PaymentStatus.PAID, 1000.0, future),
                bookingOn(2L, 1L, Booking.Status.CONFIRMED, Booking.PaymentStatus.PAID, 1000.0, past),
                bookingOn(3L, 1L, Booking.Status.PENDING, Booking.PaymentStatus.UNPAID, 1000.0, future),
                bookingOn(4L, 1L, Booking.Status.CANCELLED, Booking.PaymentStatus.UNPAID, 1000.0, future)));

        var summary = bookingService.getArenaBookingSummary(1L);

        assertThat(summary.getConfirmedCount()).isEqualTo(2);
        assertThat(summary.getUpcomingConfirmedCount()).isEqualTo(1);
        assertThat(summary.getUpcomingPendingHoldCount()).isEqualTo(1);
        assertThat(summary.getUpcomingCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("Cancelling a PAID booking goes through refund and reports the amount")
    void cancelBooking_paid_refunds() {
        Booking paid = bookingOn(1L, 1L, Booking.Status.CONFIRMED,
                Booking.PaymentStatus.PAID, 1000.0, java.time.LocalDate.of(2026,12,15).plusDays(2));
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(paid));
        when(paymentService.refundAndCancel(paid)).thenAnswer(inv -> {
            paid.setStatus(Booking.Status.CANCELLED);
            paid.setPaymentStatus(Booking.PaymentStatus.REFUNDED);
            return 1000.0;
        });

        BookingResponse response = bookingService.cancelBooking(1L, 5L);

        assertThat(response.getStatus()).isEqualTo("CANCELLED");
        assertThat(response.getRefundAmount()).isEqualTo(1000.0);
        verify(paymentService).refundAndCancel(paid);
    }

    @Test
    @DisplayName("Cancelling an unpaid hold frees the slot, no refund call")
    void cancelBooking_unpaidHold_noRefund() {
        Booking hold = bookingOn(1L, 1L, Booking.Status.PENDING,
                Booking.PaymentStatus.UNPAID, 1000.0, java.time.LocalDate.of(2026,12,15).plusDays(2));
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hold));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        BookingResponse response = bookingService.cancelBooking(1L, 5L);

        assertThat(response.getStatus()).isEqualTo("CANCELLED");
        assertThat(response.getRefundAmount()).isNull();
        verify(paymentService, never()).refundAndCancel(any());
        verify(eventPublisher).publishBookingCancelled(hold);
    }

    @Test
    @DisplayName("Booking a slot earlier today (IST) is rejected as past")
    void createBooking_pastSlotToday_rejected() {
        arenaExists(500.0);
        CreateBookingRequest r = request("08:00", "09:00");
        r.setDate(LocalDate.of(2026, 12, 15)); // clock is 10:00 IST
        assertThatThrownBy(() -> bookingService.createBooking(r, 5L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("in the past");
    }

    @Test
    @DisplayName("Booking outside opening hours is rejected")
    void createBooking_closedVenue_rejected() {
        arenaExists(500.0); // open 06:00-22:00
        assertThatThrownBy(() -> bookingService.createBooking(request("23:00", "23:59"), 5L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside opening hours");
        assertThatThrownBy(() -> bookingService.createBooking(request("05:00", "06:00"), 5L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside opening hours");
    }
}
