package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.arenafinder.booking.dto.PaymentDTOs.PaymentResponse;
import com.arenafinder.booking.dto.PaymentDTOs.VerifyPaymentRequest;
import com.arenafinder.booking.exception.PaymentException.BookingNotPayableException;
import com.arenafinder.booking.exception.PaymentException.PaymentFailedException;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.model.Payment;
import com.arenafinder.booking.repository.BookingRepository;
import com.arenafinder.booking.repository.PaymentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Slices 2 + 5: signature verification, webhook reconciliation and
 * the 12h/50% refund policy. Gateway mocked at the interface — no
 * test touches Razorpay.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Payment verify + webhook + refund (slices 2 and 5)")
class PaymentVerifyWebhookRefundTest {

    @Mock private PaymentRepository paymentRepository;
    @Mock private BookingRepository bookingRepository;
    @Mock private PaymentGateway paymentGateway;
    @Mock private BookingEventPublisher eventPublisher;

    private PaymentService service;

    @BeforeEach
    void setUp() {
        service = new PaymentService(paymentRepository, bookingRepository,
                paymentGateway, eventPublisher, new ObjectMapper(), "rzp_test_key");
    }

    private Booking pendingBooking() {
        return Booking.builder()
                .id(7L).arenaId(1L).userId(5L)
                .date(LocalDate.now().plusDays(2))
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.PENDING)
                .paymentStatus(Booking.PaymentStatus.UNPAID)
                .holdExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).plusMinutes(15))
                .totalPrice(1000.0)
                .build();
    }

    private Payment createdPayment() {
        return Payment.builder()
                .id(99L).bookingId(7L).razorpayOrderId("order_ABC")
                .amountPaise(100000L).currency("INR")
                .status(Payment.Status.CREATED)
                .build();
    }

    private VerifyPaymentRequest verifyRequest() {
        VerifyPaymentRequest r = new VerifyPaymentRequest();
        r.setRazorpayOrderId("order_ABC");
        r.setRazorpayPaymentId("pay_XYZ");
        r.setRazorpaySignature("sig");
        return r;
    }

    private String webhookPayload(String event, long amountPaise) {
        return "{\"event\":\"" + event + "\",\"payload\":{\"payment\":{\"entity\":{"
                + "\"id\":\"pay_XYZ\",\"order_id\":\"order_ABC\",\"amount\":" + amountPaise
                + ",\"currency\":\"INR\",\"status\":\"captured\"}}}}";
    }

    // ── Slice 2: synchronous verify ──────────────────────────────

    @Test
    @DisplayName("Valid signature confirms booking + PAID and publishes both events")
    void verify_validSignature_confirms() {
        Booking booking = pendingBooking();
        Payment payment = createdPayment();
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));
        when(paymentGateway.verifySignature("order_ABC", "pay_XYZ", "sig")).thenReturn(true);

        PaymentResponse response = service.verifyAndConfirm(7L, 5L, verifyRequest());

        assertThat(response.getBookingStatus()).isEqualTo("CONFIRMED");
        assertThat(response.getPaymentStatus()).isEqualTo("PAID");
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.CONFIRMED);
        assertThat(payment.getStatus()).isEqualTo(Payment.Status.CAPTURED);
        assertThat(payment.getRazorpayPaymentId()).isEqualTo("pay_XYZ");
        verify(eventPublisher).publishPaymentSucceeded(booking, "pay_XYZ");
        verify(eventPublisher).publishBookingCreated(booking);
    }

    @Test
    @DisplayName("Invalid signature: 402, booking stays PENDING, no events")
    void verify_invalidSignature_doesNotConfirm() {
        Booking booking = pendingBooking();
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(createdPayment()));
        when(paymentGateway.verifySignature("order_ABC", "pay_XYZ", "sig")).thenReturn(false);

        assertThatThrownBy(() -> service.verifyAndConfirm(7L, 5L, verifyRequest()))
                .isInstanceOf(PaymentFailedException.class);
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.PENDING);
        verify(eventPublisher, never()).publishBookingCreated(any());
        verify(eventPublisher, never()).publishPaymentSucceeded(any(), any());
    }

    @Test
    @DisplayName("Amount mismatch: order amount != booking total never confirms")
    void verify_amountMismatch_doesNotConfirm() {
        Booking booking = pendingBooking();
        Payment payment = createdPayment();
        payment.setAmountPaise(50000L); // half the booking total
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));

        assertThatThrownBy(() -> service.verifyAndConfirm(7L, 5L, verifyRequest()))
                .isInstanceOf(PaymentFailedException.class);
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.PENDING);
        verify(paymentGateway, never()).verifySignature(any(), any(), any());
    }

    @Test
    @DisplayName("Expired hold + valid signature: no confirm, full auto-refund")
    void verify_expiredHold_autoRefunds() {
        Booking booking = pendingBooking();
        booking.setHoldExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).minusMinutes(1));
        Payment payment = createdPayment();
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));
        when(paymentGateway.verifySignature(any(), any(), any())).thenReturn(true);
        when(paymentGateway.refundPayment(eq("pay_XYZ"), eq(100000L), any()))
                .thenReturn("rfnd_late");

        PaymentResponse response = service.verifyAndConfirm(7L, 5L, verifyRequest());

        assertThat(response.getStatus()).isEqualTo("REFUNDED");
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.CANCELLED);
        assertThat(booking.getPaymentStatus()).isEqualTo(Booking.PaymentStatus.REFUNDED);
        assertThat(payment.getRefundAmountPaise()).isEqualTo(100000L);
        verify(eventPublisher).publishPaymentRefunded(booking, "pay_XYZ", 100000L);
        verify(eventPublisher, never()).publishBookingCreated(any());
    }

    @Test
    @DisplayName("Webhook captured after hold expiry auto-refunds; replay does not refund twice")
    void webhook_lateCapture_autoRefundsIdempotently() {
        Booking booking = pendingBooking();
        booking.setHoldExpiresAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).minusMinutes(1));
        Payment payment = createdPayment();
        when(paymentGateway.verifyWebhookSignature(any(), eq("whsig"))).thenReturn(true);
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));
        when(paymentGateway.refundPayment(eq("pay_XYZ"), eq(100000L), any()))
                .thenReturn("rfnd_late");

        assertThat(service.handleWebhook(webhookPayload("payment.captured", 100000), "whsig"))
                .isEqualTo("auto-refunded");
        assertThat(payment.getStatus()).isEqualTo(Payment.Status.REFUNDED);
        assertThat(service.handleWebhook(webhookPayload("payment.captured", 100000), "whsig"))
                .isEqualTo("already-refunded");
        verify(paymentGateway, org.mockito.Mockito.times(1))
                .refundPayment(any(), anyLong(), any());
    }

    @Test
    @DisplayName("Idempotent replay: same verified payment returns CONFIRMED, no duplicate events")
    void verify_replay_idempotent() {
        Booking booking = pendingBooking();
        booking.setStatus(Booking.Status.CONFIRMED);
        booking.setPaymentStatus(Booking.PaymentStatus.PAID);
        Payment payment = createdPayment();
        payment.setStatus(Payment.Status.CAPTURED);
        payment.setRazorpayPaymentId("pay_XYZ");
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));

        PaymentResponse response = service.verifyAndConfirm(7L, 5L, verifyRequest());

        assertThat(response.getBookingStatus()).isEqualTo("CONFIRMED");
        verify(eventPublisher, never()).publishBookingCreated(any());
        verify(paymentGateway, never()).verifySignature(any(), any(), any());
    }

    @Test
    @DisplayName("Another user cannot verify someone else's booking")
    void verify_otherUser_throws() {
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(pendingBooking()));
        assertThatThrownBy(() -> service.verifyAndConfirm(7L, 999L, verifyRequest()))
                .isInstanceOf(com.arenafinder.booking.exception.BookingException
                        .UnauthorizedBookingAccessException.class);
    }

    // ── Slice 2: webhook ─────────────────────────────────────────

    @Test
    @DisplayName("Webhook payment.captured confirms (browser-closed reconciliation)")
    void webhook_captured_confirms() {
        Booking booking = pendingBooking();
        Payment payment = createdPayment();
        when(paymentGateway.verifyWebhookSignature(any(), eq("whsig"))).thenReturn(true);
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));

        String status = service.handleWebhook(webhookPayload("payment.captured", 100000), "whsig");

        assertThat(status).isEqualTo("confirmed");
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.CONFIRMED);
        assertThat(booking.getPaymentStatus()).isEqualTo(Booking.PaymentStatus.PAID);
        verify(eventPublisher).publishPaymentSucceeded(booking, "pay_XYZ");
        verify(eventPublisher).publishBookingCreated(booking);
    }

    @Test
    @DisplayName("Webhook with bad signature is rejected and changes nothing")
    void webhook_badSignature_rejected() {
        when(paymentGateway.verifyWebhookSignature(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> service.handleWebhook(
                webhookPayload("payment.captured", 100000), "bad"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(paymentRepository, never()).save(any());
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Webhook payment.failed marks payment FAILED, booking stays PENDING for retry")
    void webhook_failed_keepsHold() {
        Booking booking = pendingBooking();
        Payment payment = createdPayment();
        when(paymentGateway.verifyWebhookSignature(any(), eq("whsig"))).thenReturn(true);
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));

        String status = service.handleWebhook(webhookPayload("payment.failed", 100000), "whsig");

        assertThat(status).isEqualTo("failed-recorded");
        assertThat(payment.getStatus()).isEqualTo(Payment.Status.FAILED);
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.PENDING);
        verify(eventPublisher).publishPaymentFailed(booking, "pay_XYZ");
    }

    @Test
    @DisplayName("Webhook captured with wrong amount does not confirm")
    void webhook_amountMismatch_doesNotConfirm() {
        Booking booking = pendingBooking();
        when(paymentGateway.verifyWebhookSignature(any(), eq("whsig"))).thenReturn(true);
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(createdPayment()));
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));

        String status = service.handleWebhook(webhookPayload("payment.captured", 1), "whsig");

        assertThat(status).isEqualTo("amount-mismatch");
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.PENDING);
    }

    @Test
    @DisplayName("Webhook replay after confirm is idempotent")
    void webhook_replay_idempotent() {
        Booking booking = pendingBooking();
        booking.setStatus(Booking.Status.CONFIRMED);
        booking.setPaymentStatus(Booking.PaymentStatus.PAID);
        Payment payment = createdPayment();
        payment.setStatus(Payment.Status.CAPTURED);
        payment.setRazorpayPaymentId("pay_XYZ");
        when(paymentGateway.verifyWebhookSignature(any(), eq("whsig"))).thenReturn(true);
        when(paymentRepository.findByRazorpayOrderId("order_ABC"))
                .thenReturn(Optional.of(payment));
        when(bookingRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(booking));

        assertThat(service.handleWebhook(webhookPayload("payment.captured", 100000), "whsig"))
                .isEqualTo("already-confirmed");
        verify(eventPublisher, never()).publishBookingCreated(any());
    }

    @Test
    @DisplayName("Unknown webhook event is ignored (200, no state change)")
    void webhook_unknownEvent_ignored() {
        when(paymentGateway.verifyWebhookSignature(any(), eq("whsig"))).thenReturn(true);
        assertThat(service.handleWebhook("{\"event\":\"order.paid\"}", "whsig"))
                .isEqualTo("ignored");
    }

    // ── Slice 5: refund policy ───────────────────────────────────

    private Booking paidBookingStartingInHours(long hoursFromNow) {
        LocalDateTime start = LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")).plusHours(hoursFromNow);
        return Booking.builder()
                .id(7L).arenaId(1L).userId(5L)
                .date(start.toLocalDate())
                .startTime(String.format("%02d:%02d", start.getHour(), start.getMinute()))
                .endTime("23:59")
                .status(Booking.Status.CONFIRMED)
                .paymentStatus(Booking.PaymentStatus.PAID)
                .totalPrice(1000.0)
                .build();
    }

    private Payment capturedPayment() {
        Payment p = createdPayment();
        p.setStatus(Payment.Status.CAPTURED);
        p.setRazorpayPaymentId("pay_XYZ");
        return p;
    }

    @Test
    @DisplayName("Policy: >=12h before slot = full refund, <12h = 50%, started = cannot cancel")
    void refundPolicy_boundaries() {
        Booking booking = paidBookingStartingInHours(24);
        LocalDateTime slotStart = LocalDateTime.of(booking.getDate(),
                java.time.LocalTime.parse(booking.getStartTime()));
        assertThat(PaymentService.refundPaiseFor(booking, 100000, slotStart.minusHours(13)))
                .isEqualTo(100000);
        assertThat(PaymentService.refundPaiseFor(booking, 100000, slotStart.minusHours(12)))
                .isEqualTo(100000);
        assertThat(PaymentService.refundPaiseFor(booking, 100000, slotStart.minusHours(11)))
                .isEqualTo(50000);
        assertThatThrownBy(() -> PaymentService.refundPaiseFor(booking, 100000, slotStart))
                .isInstanceOf(BookingNotPayableException.class);
    }

    @Test
    @DisplayName("Cancel >=12h before slot: full refund, CANCELLED + REFUNDED, events published")
    void refundAndCancel_fullRefund() {
        Booking booking = paidBookingStartingInHours(48);
        Payment payment = capturedPayment();
        when(paymentRepository.findByBookingId(7L)).thenReturn(List.of(payment));
        when(paymentGateway.refundPayment(eq("pay_XYZ"), eq(100000L), any())).thenReturn("rfnd_1");

        double refunded = service.refundAndCancel(booking);

        assertThat(refunded).isEqualTo(1000.0);
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.CANCELLED);
        assertThat(booking.getPaymentStatus()).isEqualTo(Booking.PaymentStatus.REFUNDED);
        assertThat(payment.getStatus()).isEqualTo(Payment.Status.REFUNDED);
        assertThat(payment.getRefundId()).isEqualTo("rfnd_1");
        verify(eventPublisher).publishPaymentRefunded(booking, "pay_XYZ", 100000L);
        verify(eventPublisher).publishBookingCancelled(booking);
    }

    @Test
    @DisplayName("Cancel <12h before slot: 50% refund, PARTIALLY_REFUNDED")
    void refundAndCancel_halfRefund() {
        Booking booking = paidBookingStartingInHours(3);
        Payment payment = capturedPayment();
        when(paymentRepository.findByBookingId(7L)).thenReturn(List.of(payment));
        when(paymentGateway.refundPayment(eq("pay_XYZ"), eq(50000L), any())).thenReturn("rfnd_2");

        double refunded = service.refundAndCancel(booking);

        assertThat(refunded).isEqualTo(500.0);
        assertThat(booking.getPaymentStatus())
                .isEqualTo(Booking.PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(payment.getRefundAmountPaise()).isEqualTo(50000L);
    }

    @Test
    @DisplayName("Refund gateway failure leaves booking CONFIRMED (no silent cancel)")
    void refundAndCancel_gatewayFails_bookingUntouched() {
        Booking booking = paidBookingStartingInHours(48);
        when(paymentRepository.findByBookingId(7L)).thenReturn(List.of(capturedPayment()));
        when(paymentGateway.refundPayment(any(), anyLong(), any()))
                .thenThrow(new PaymentFailedException("gateway down"));

        assertThatThrownBy(() -> service.refundAndCancel(booking))
                .isInstanceOf(PaymentFailedException.class);
        assertThat(booking.getStatus()).isEqualTo(Booking.Status.CONFIRMED);
        assertThat(booking.getPaymentStatus()).isEqualTo(Booking.PaymentStatus.PAID);
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Refund window is IST: cancelling after slot start IST throws, even though UTC is earlier")
    void refundPaiseFor_istBoundary() {
        Booking booking = Booking.builder().id(7L).arenaId(1L).userId(5L)
                .date(LocalDate.of(2026, 12, 15)).startTime("18:00").endTime("19:00")
                .status(Booking.Status.CONFIRMED).totalPrice(1000.0).build();
        // 19:00 IST = 13:30 UTC. With a UTC clock this looked like
        // "before the slot" and paid 50%; in IST the game is over.
        assertThatThrownBy(() -> PaymentService.refundPaiseFor(
                booking, 100000L, LocalDateTime.of(2026, 12, 15, 19, 0)))
                .isInstanceOf(BookingNotPayableException.class);
        // Exactly 12h before start IST = full refund boundary.
        assertThat(PaymentService.refundPaiseFor(
                booking, 100000L, LocalDateTime.of(2026, 12, 15, 6, 0)))
                .isEqualTo(100000L);
    }
}
