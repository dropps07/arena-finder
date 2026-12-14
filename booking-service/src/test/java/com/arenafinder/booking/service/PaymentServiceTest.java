package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.arenafinder.booking.dto.PaymentDTOs.CreateOrderResponse;
import com.arenafinder.booking.exception.BookingException.BookingNotFoundException;
import com.arenafinder.booking.exception.BookingException.UnauthorizedBookingAccessException;
import com.arenafinder.booking.exception.PaymentException.BookingNotPayableException;
import com.arenafinder.booking.exception.PaymentException.PaymentFailedException;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.model.Payment;
import com.arenafinder.booking.repository.BookingRepository;
import com.arenafinder.booking.repository.PaymentRepository;

/**
 * Unit tests for PaymentService — repositories and the payment
 * gateway are all mocked; no database, no Razorpay network.
 * The gateway is mocked at the PaymentGateway interface, never the
 * SDK: no test here may call the real Razorpay API.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentService Unit Tests")
class PaymentServiceTest {

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private PaymentGateway paymentGateway;

    @Mock
    private BookingEventPublisher eventPublisher;

    @org.mockito.Spy
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @org.mockito.Spy
    private java.time.Clock clock =
            java.time.Clock.system(java.time.ZoneId.of("Asia/Kolkata"));

    @InjectMocks
    private PaymentService paymentService;

    /** PaymentService is constructed by hand in some tests so the
     *  key id is explicit — the @InjectMocks instance above uses
     *  Mockito's default (null) key id, which is fine for tests
     *  that never read it. */
    private PaymentService serviceWithKeyId(String keyId) {
        return new PaymentService(paymentRepository, bookingRepository, paymentGateway, eventPublisher, objectMapper, keyId);
    }

    private Booking pendingBooking(Long id, Long userId, double totalPrice) {
        return Booking.builder()
                .id(id).arenaId(1L).userId(userId)
                .date(LocalDate.of(2026, 12, 20))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.PENDING)
                .paymentStatus(Booking.PaymentStatus.UNPAID)
                .holdExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).plusMinutes(15))
                .totalPrice(totalPrice)
                .build();
    }

    private Payment payment(Long bookingId, String orderId, Payment.Status status) {
        return Payment.builder()
                .id(99L).bookingId(bookingId)
                .razorpayOrderId(orderId)
                .amountPaise(100000L).currency("INR")
                .status(status)
                .build();
    }

    @Test
    @DisplayName("Paise math: ₹1000.00 × 1 booking → 100000 paise, receipt booking-<id>")
    void createOrder_paiseMath() {
        Booking booking = pendingBooking(7L, 5L, 1000.0);
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByBookingId(7L)).thenReturn(List.of());
        when(paymentGateway.createOrder(100000L, "booking-7")).thenReturn("order_ABC");
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> {
            Payment saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        CreateOrderResponse response = serviceWithKeyId("rzp_test_keyid")
                .createOrderForBooking(7L, 5L);

        assertThat(response.getOrderId()).isEqualTo("order_ABC");
        assertThat(response.getAmountPaise()).isEqualTo(100000L);
        assertThat(response.getCurrency()).isEqualTo("INR");
        assertThat(response.getKeyId()).isEqualTo("rzp_test_keyid");
        assertThat(response.getBookingId()).isEqualTo(7L);
        assertThat(response.getTotalPrice()).isEqualTo(1000.0);

        ArgumentCaptor<Payment> saved = ArgumentCaptor.forClass(Payment.class);
        verify(paymentRepository).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(Payment.Status.CREATED);
        assertThat(saved.getValue().getRazorpayOrderId()).isEqualTo("order_ABC");
        assertThat(saved.getValue().getAmountPaise()).isEqualTo(100000L);
    }

    @Test
    @DisplayName("Fractional rupees round to paise: ₹333.33 → 33333 paise")
    void createOrder_fractionalRupees_roundsToPaise() {
        Booking booking = pendingBooking(7L, 5L, 333.33);
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByBookingId(7L)).thenReturn(List.of());
        when(paymentGateway.createOrder(33333L, "booking-7")).thenReturn("order_FRACTION");
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> {
            Payment saved = inv.getArgument(0);
            saved.setId(2L);
            return saved;
        });

        CreateOrderResponse response = paymentService.createOrderForBooking(7L, 5L);

        assertThat(response.getAmountPaise()).isEqualTo(33333L);
        assertThat(response.getOrderId()).isEqualTo("order_FRACTION");
    }

    @Test
    @DisplayName("An existing open order is returned, not recreated")
    void createOrder_existingOpenOrder_returnedNotRecreated() {
        Booking booking = pendingBooking(7L, 5L, 1000.0);
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByBookingId(7L))
                .thenReturn(List.of(payment(7L, "order_EXISTING", Payment.Status.CREATED)));

        CreateOrderResponse response = serviceWithKeyId("rzp_test_keyid")
                .createOrderForBooking(7L, 5L);

        assertThat(response.getOrderId()).isEqualTo("order_EXISTING");
        assertThat(response.getAmountPaise()).isEqualTo(100000L);
        verify(paymentGateway, never()).createOrder(any(Long.class), any());
        verify(paymentRepository, never()).save(any());
    }

    @Test
    @DisplayName("A previous CAPTURED payment does not block a fresh order")
    void createOrder_previousCapturedOrder_createsNew() {
        Booking booking = pendingBooking(7L, 5L, 1000.0);
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByBookingId(7L))
                .thenReturn(List.of(payment(7L, "order_OLD", Payment.Status.CAPTURED)));
        when(paymentGateway.createOrder(100000L, "booking-7")).thenReturn("order_NEW");
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        CreateOrderResponse response = paymentService.createOrderForBooking(7L, 5L);

        assertThat(response.getOrderId()).isEqualTo("order_NEW");
    }

    @Test
    @DisplayName("An order for a CONFIRMED booking throws 409")
    void createOrder_confirmedBooking_throws() {
        Booking confirmed = pendingBooking(7L, 5L, 1000.0);
        confirmed.setStatus(Booking.Status.CONFIRMED);
        confirmed.setPaymentStatus(Booking.PaymentStatus.PAID);
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(confirmed));

        assertThatThrownBy(() -> paymentService.createOrderForBooking(7L, 5L))
                .isInstanceOf(BookingNotPayableException.class);
        verify(paymentGateway, never()).createOrder(any(Long.class), any());
    }

    @Test
    @DisplayName("An order for a CANCELLED booking throws 409")
    void createOrder_cancelledBooking_throws() {
        Booking cancelled = pendingBooking(7L, 5L, 1000.0);
        cancelled.setStatus(Booking.Status.CANCELLED);
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(cancelled));

        assertThatThrownBy(() -> paymentService.createOrderForBooking(7L, 5L))
                .isInstanceOf(BookingNotPayableException.class);
        verify(paymentGateway, never()).createOrder(any(Long.class), any());
    }

    @Test
    @DisplayName("An order for a PENDING booking whose hold expired throws 409")
    void createOrder_expiredHold_throws() {
        Booking expired = pendingBooking(7L, 5L, 1000.0);
        expired.setHoldExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).minusMinutes(1));
        when(bookingRepository.findById(7L)).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> paymentService.createOrderForBooking(7L, 5L))
                .isInstanceOf(BookingNotPayableException.class)
                .hasMessageContaining("hold has expired");
        verify(paymentGateway, never()).createOrder(any(Long.class), any());
    }

    @Test
    @DisplayName("Another user's booking cannot be paid for (403)")
    void createOrder_otherUser_throws() {
        when(bookingRepository.findById(7L))
                .thenReturn(Optional.of(pendingBooking(7L, 5L, 1000.0)));

        assertThatThrownBy(() -> paymentService.createOrderForBooking(7L, 99L))
                .isInstanceOf(UnauthorizedBookingAccessException.class);
        verify(paymentGateway, never()).createOrder(any(Long.class), any());
    }

    @Test
    @DisplayName("An order for an unknown booking throws 404")
    void createOrder_unknownBooking_throws() {
        when(bookingRepository.findById(7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> paymentService.createOrderForBooking(7L, 5L))
                .isInstanceOf(BookingNotFoundException.class);
    }

    @Test
    @DisplayName("A gateway failure surfaces as PaymentFailedException and saves nothing")
    void createOrder_gatewayFailure_throws() {
        when(bookingRepository.findById(7L))
                .thenReturn(Optional.of(pendingBooking(7L, 5L, 1000.0)));
        when(paymentRepository.findByBookingId(7L)).thenReturn(List.of());
        when(paymentGateway.createOrder(100000L, "booking-7"))
                .thenThrow(new PaymentFailedException("gateway down"));

        assertThatThrownBy(() -> paymentService.createOrderForBooking(7L, 5L))
                .isInstanceOf(PaymentFailedException.class);
        verify(paymentRepository, never()).save(any());
    }

    // ------------------------------------------------------------------
    // Expired-hold sweeper (runs every 5 minutes in production).
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sweeper cancels expired PENDING holds and leaves live ones alone")
    void expireHolds_cancelsExpiredPendingHolds() {
        Booking expiredOne = pendingBooking(1L, 5L, 1000.0);
        expiredOne.setHoldExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).minusMinutes(1));
        Booking expiredTwo = pendingBooking(2L, 6L, 500.0);
        expiredTwo.setHoldExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).minusHours(2));
        when(bookingRepository.findByHoldExpiresAtBeforeAndStatus(
                any(LocalDateTime.class), eq(Booking.Status.PENDING)))
                .thenReturn(List.of(expiredOne, expiredTwo));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        paymentService.expireHolds();

        ArgumentCaptor<Booking> saved = ArgumentCaptor.forClass(Booking.class);
        verify(bookingRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues())
                .extracting(Booking::getStatus)
                .containsOnly(Booking.Status.CANCELLED);
        assertThat(saved.getAllValues())
                .extracting(Booking::getId)
                .containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    @DisplayName("Sweeper does nothing when no hold has expired")
    void expireHolds_nothingExpired_doesNothing() {
        when(bookingRepository.findByHoldExpiresAtBeforeAndStatus(
                any(LocalDateTime.class), eq(Booking.Status.PENDING)))
                .thenReturn(List.of());

        paymentService.expireHolds();

        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("getKeyId returns the configured publishable key id")
    void getKeyId_returnsConfiguredKey() {
        assertThat(serviceWithKeyId("rzp_test_keyid").getKeyId()).isEqualTo("rzp_test_keyid");
    }
}
