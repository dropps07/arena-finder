package com.arenafinder.booking.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arenafinder.booking.config.ClockConfig;
import com.arenafinder.booking.dto.PaymentDTOs.CreateOrderResponse;
import com.arenafinder.booking.dto.PaymentDTOs.PaymentResponse;
import com.arenafinder.booking.dto.PaymentDTOs.VerifyPaymentRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.arenafinder.booking.exception.BookingException.BookingNotFoundException;
import com.arenafinder.booking.exception.BookingException.UnauthorizedBookingAccessException;
import com.arenafinder.booking.exception.PaymentException.BookingNotPayableException;
import com.arenafinder.booking.exception.PaymentException.PaymentFailedException;
import com.arenafinder.booking.exception.PaymentException.PaymentNotFoundException;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.model.Payment;
import com.arenafinder.booking.repository.BookingRepository;
import com.arenafinder.booking.repository.PaymentRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Payment rules, in order:
 * 1. Only the booking's owner can pay for it (X-User-Id from the
 *    verified JWT, via the gateway — never trusted from the client).
 * 2. Only a PENDING booking with a live (unexpired) hold can be
 *    paid for. CONFIRMED / CANCELLED / expired-hold bookings are a
 *    409, not a second charge.
 * 3. Idempotency: one open Razorpay order per booking. If a CREATED
 *    payment already exists for the booking, it is returned instead
 *    of creating a second order — a retry after a network blip must
 *    not double-charge, and the frontend can safely re-request the
 *    order for a PENDING booking.
 * 4. Money is converted once, here: totalPrice (Double, rupees) →
 *    paise (long), rounded. The gateway never sees a double.
 * 5. Confirmation (slice 2) happens ONLY on a verified signature —
 *    synchronous Checkout verify, or a signature-verified webhook
 *    as reconciliation. Amount/currency are re-checked server-side
 *    against the booking total; an expired hold can never confirm,
 *    even with a valid signature. Confirm is idempotent: replaying
 *    the same verified payment returns current state, no duplicate
 *    events, no error.
 * 6. Expired holds are swept every 5 minutes: a PENDING booking
 *    whose holdExpiresAt has passed becomes CANCELLED and frees the
 *    slot. The sweep is the only writer of that transition besides
 *    an explicit cancel.
 *
 * This service never calls the Razorpay SDK directly — all gateway
 * access goes through {@link PaymentGateway}, so tests mock the
 * interface and no test ever touches the network.
 */
@Service
@Slf4j
public class PaymentService {

    static final String CURRENCY_INR = "INR";

    /** How often the expired-hold sweeper runs (5 minutes). */
    static final long HOLD_SWEEP_INTERVAL_MS = 5 * 60 * 1000L;

    private final PaymentRepository paymentRepository;
    private final BookingRepository bookingRepository;
    private final PaymentGateway paymentGateway;
    private final BookingEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /** Publishable key id — safe to send to the browser (config endpoint). */
    private final String keyId;

    @Autowired
    public PaymentService(PaymentRepository paymentRepository,
                          BookingRepository bookingRepository,
                          PaymentGateway paymentGateway,
                          BookingEventPublisher eventPublisher,
                          ObjectMapper objectMapper,
                          @Value("${razorpay.key-id:}") String keyId,
                          Clock clock) {
        this.paymentRepository = paymentRepository;
        this.bookingRepository = bookingRepository;
        this.paymentGateway = paymentGateway;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.keyId = keyId;
        this.clock = clock;
    }

    /** Test/manual constructor: IST clock, as production. */
    public PaymentService(PaymentRepository paymentRepository,
                          BookingRepository bookingRepository,
                          PaymentGateway paymentGateway,
                          BookingEventPublisher eventPublisher,
                          ObjectMapper objectMapper,
                          String keyId) {
        this(paymentRepository, bookingRepository, paymentGateway,
                eventPublisher, objectMapper, keyId, Clock.system(ClockConfig.ZONE));
    }

    public String getKeyId() {
        return keyId;
    }

    @Transactional
    public CreateOrderResponse createOrderForBooking(Long bookingId, Long userId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new BookingNotFoundException(bookingId));

        if (!booking.getUserId().equals(userId)) {
            throw new UnauthorizedBookingAccessException();
        }
        if (booking.getStatus() != Booking.Status.PENDING) {
            throw new BookingNotPayableException(bookingId, booking.getStatus());
        }
        if (booking.getHoldExpiresAt() != null
                && booking.getHoldExpiresAt().isBefore(now())) {
            throw new BookingNotPayableException(
                    "Booking " + bookingId + " hold has expired — the slot was released, "
                            + "please book it again");
        }

        // Idempotency: return the open order instead of creating another.
        List<Payment> existing = paymentRepository.findByBookingId(bookingId);
        for (Payment payment : existing) {
            if (payment.getStatus() == Payment.Status.CREATED) {
                log.info("Returning existing open Razorpay order {} for booking {}",
                        payment.getRazorpayOrderId(), bookingId);
                return toOrderResponse(payment, booking);
            }
        }

        long amountPaise = Math.round(booking.getTotalPrice() * 100);
        String receipt = "booking-" + bookingId;
        String orderId = paymentGateway.createOrder(amountPaise, receipt);

        Payment payment = Payment.builder()
                .bookingId(bookingId)
                .razorpayOrderId(orderId)
                .amountPaise(amountPaise)
                .currency(CURRENCY_INR)
                .status(Payment.Status.CREATED)
                .build();
        payment = paymentRepository.save(payment);
        log.info("Razorpay order {} created for booking {} ({} paise)",
                orderId, bookingId, amountPaise);
        return toOrderResponse(payment, booking);
    }


    /**
     * Slice 5 — refund policy (picked by Ajey 2026-12-14, "12h rule
     * then 50%"; interpretation documented for correction):
     *   cancel >= 12 hours before slot start -> FULL refund
     *   cancel < 12 hours before slot start  -> 50% refund
     *   slot already started                 -> NO refund, and the
     *                                           booking cannot be cancelled
     * Returns refund paise for a paid booking, or throws
     * BookingNotPayableException when the slot has started.
     */
    static long refundPaiseFor(Booking booking, long paidPaise, LocalDateTime now) {
        LocalDateTime slotStart = LocalDateTime.of(booking.getDate(),
                java.time.LocalTime.parse(booking.getStartTime()));
        if (!now.isBefore(slotStart)) {
            throw new BookingNotPayableException(
                    "Booking " + booking.getId() + " has already started — it can no longer be cancelled");
        }
        boolean fullRefund = !now.isAfter(slotStart.minusHours(12));
        return fullRefund ? paidPaise : Math.round(paidPaise / 2.0);
    }

    /**
     * Slice 5 — cancels a PAID booking and refunds per policy.
     * Order matters: the gateway refund runs BEFORE any state
     * change, so a refund failure leaves the booking CONFIRMED
     * (exception propagates, transaction rolls back) instead of
     * silently cancelling a booking the user paid for.
     *
     * @return refunded rupees, for the API response
     */
    @Transactional
    public double refundAndCancel(Booking booking) {
        // Caller (BookingService.cancelBooking) holds the booking row
        // lock, so this transition runs at most once per booking.
        // Belt and braces: an already-refunded payment returns its
        // recorded refund instead of calling the gateway again.
        List<Payment> payments = paymentRepository.findByBookingId(booking.getId());
        for (Payment pay : payments) {
            if ((pay.getStatus() == Payment.Status.REFUNDED
                    || pay.getStatus() == Payment.Status.PARTIALLY_REFUNDED)
                    && pay.getRefundAmountPaise() != null) {
                log.info("Refund already recorded for booking {} ({} paise) — not refunding again",
                        booking.getId(), pay.getRefundAmountPaise());
                return pay.getRefundAmountPaise() / 100.0;
            }
        }
        Payment payment = payments.stream()
                .filter(pay -> pay.getStatus() == Payment.Status.CAPTURED)
                .findFirst()
                .orElseThrow(() -> new PaymentFailedException(
                        "Booking " + booking.getId() + " is marked PAID but has no captured payment"));
        long refundPaise = refundPaiseFor(booking, payment.getAmountPaise(), now());

        String refundId = paymentGateway.refundPayment(
                payment.getRazorpayPaymentId(), refundPaise,
                "cancel-booking-" + booking.getId());

        boolean full = refundPaise == payment.getAmountPaise();
        payment.setStatus(full ? Payment.Status.REFUNDED : Payment.Status.PARTIALLY_REFUNDED);
        payment.setRefundId(refundId);
        payment.setRefundAmountPaise(refundPaise);
        paymentRepository.save(payment);

        booking.setStatus(Booking.Status.CANCELLED);
        booking.setPaymentStatus(full
                ? Booking.PaymentStatus.REFUNDED
                : Booking.PaymentStatus.PARTIALLY_REFUNDED);
        booking.setHoldExpiresAt(null);
        bookingRepository.save(booking);
        log.info("Booking {} cancelled with {} refund {} paise (refund {})",
                booking.getId(), full ? "full" : "50%", refundPaise, refundId);

        eventPublisher.publishPaymentRefunded(booking, payment.getRazorpayPaymentId(), refundPaise);
        eventPublisher.publishBookingCancelled(booking);
        return refundPaise / 100.0;
    }

    /**
     * Sweeps expired PENDING holds to CANCELLED so their slots free
     * up. Runs every 5 minutes. A hold that expired but was never
     * swept still blocks nothing new — the overlap check only counts
     * PENDING rows whose holdExpiresAt is in the future — so the
     * sweeper is housekeeping, not a correctness dependency.
     */
    @Scheduled(fixedRate = HOLD_SWEEP_INTERVAL_MS)
    @Transactional
    public void expireHolds() {
        List<Booking> expired = bookingRepository.findByHoldExpiresAtBeforeAndStatus(
                now(), Booking.Status.PENDING);
        for (Booking booking : expired) {
            booking.setStatus(Booking.Status.CANCELLED);
            bookingRepository.save(booking);
            log.info("Hold expired — booking {} cancelled, slot released", booking.getId());
        }
        if (!expired.isEmpty()) {
            log.info("Expired-hold sweep cancelled {} booking(s)", expired.size());
        }
    }


    /**
     * Slice 2 — synchronous verification, the must-work path.
     * Checkout.js returns order/payment/signature; we recompute the
     * HMAC server-side and only then confirm. The frontend saying
     * "paid" proves nothing on its own.
     */
    @Transactional
    public PaymentResponse verifyAndConfirm(Long bookingId, Long userId,
                                            VerifyPaymentRequest request) {
        if (request == null || isBlank(request.getRazorpayOrderId())
                || isBlank(request.getRazorpayPaymentId())
                || isBlank(request.getRazorpaySignature())) {
            throw new IllegalArgumentException(
                    "razorpayOrderId, razorpayPaymentId and razorpaySignature are required");
        }
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new BookingNotFoundException(bookingId));
        if (!booking.getUserId().equals(userId)) {
            throw new UnauthorizedBookingAccessException();
        }
        Payment payment = paymentRepository.findByRazorpayOrderId(request.getRazorpayOrderId())
                .orElseThrow(() -> new PaymentNotFoundException(request.getRazorpayOrderId()));
        if (!payment.getBookingId().equals(bookingId)) {
            throw new IllegalArgumentException(
                    "Razorpay order does not belong to booking " + bookingId);
        }
        assertAmountMatches(payment, booking);

        // Idempotent replay: same payment already captured + booking
        // confirmed -> return current state. A double-click, a
        // retried request, or verify-after-webhook must not error
        // or publish duplicate events.
        if (payment.getStatus() == Payment.Status.CAPTURED
                && request.getRazorpayPaymentId().equals(payment.getRazorpayPaymentId())
                && booking.getStatus() == Booking.Status.CONFIRMED) {
            log.info("Idempotent verify replay for booking {} payment {}",
                    bookingId, request.getRazorpayPaymentId());
            return toPaymentResponse(payment, booking);
        }
        if (!paymentGateway.verifySignature(request.getRazorpayOrderId(),
                request.getRazorpayPaymentId(), request.getRazorpaySignature())) {
            log.warn("Invalid payment signature for booking {} order {} — not confirming",
                    bookingId, request.getRazorpayOrderId());
            throw new PaymentFailedException(
                    "Payment signature verification failed — booking not confirmed");
        }
        if (booking.getStatus() != Booking.Status.PENDING || holdExpired(booking)) {
            // Signature is valid: the customer really paid, but the
            // hold is gone. Never keep money without a booking —
            // refund in full, automatically, and say so in the reply.
            autoRefundLateCapture(payment, booking, request.getRazorpayPaymentId());
            return toPaymentResponse(payment, booking);
        }
        confirmCaptured(payment, booking, request.getRazorpayPaymentId(),
                request.getRazorpaySignature());
        return toPaymentResponse(payment, booking);
    }

    /**
     * Slice 2 — webhook reconciliation. Razorpay calls this when a
     * payment is captured/failed, including cases where the browser
     * closed before the synchronous verify ran. Security is the
     * webhook signature over the raw body (gateway route is public;
     * Razorpay has no JWT). Returns a short status word; the
     * controller answers 200 for every verified webhook so Razorpay
     * stops retrying, and 400 only for a bad signature.
     *
     * Localhost note: Razorpay cannot reach localhost, so in local
     * dev this never fires without a tunnel/deployment. That is why
     * the synchronous verify above is the primary path.
     */
    @Transactional
    public String handleWebhook(String payload, String signature) {
        if (!paymentGateway.verifyWebhookSignature(payload, signature)) {
            throw new IllegalArgumentException("Invalid webhook signature");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (Exception e) {
            log.warn("Verified webhook with unparseable body, ignoring: {}", e.getMessage());
            return "ignored";
        }
        String event = root.path("event").asText("");
        JsonNode entity = root.path("payload").path("payment").path("entity");
        String orderId = entity.path("order_id").asText(null);
        String paymentId = entity.path("id").asText(null);
        if (!"payment.captured".equals(event) && !"payment.failed".equals(event)) {
            log.info("Ignoring webhook event {}", event);
            return "ignored";
        }
        if (orderId == null || paymentId == null) {
            log.warn("Webhook {} without order/payment id, ignoring", event);
            return "ignored";
        }
        Payment payment = paymentRepository.findByRazorpayOrderId(orderId).orElse(null);
        if (payment == null) {
            // Unknown order (e.g. created by another environment).
            // 200 anyway: retrying will never make it known here.
            log.warn("Webhook for unknown Razorpay order {}, ignoring", orderId);
            return "ignored";
        }
        Booking booking = bookingRepository.findByIdForUpdate(payment.getBookingId()).orElse(null);
        if (booking == null) {
            log.warn("Webhook payment {} for missing booking {}, ignoring",
                    paymentId, payment.getBookingId());
            return "ignored";
        }

        if ("payment.failed".equals(event)) {
            if (payment.getStatus() == Payment.Status.CREATED) {
                payment.setStatus(Payment.Status.FAILED);
                payment.setRazorpayPaymentId(paymentId);
                paymentRepository.save(payment);
                eventPublisher.publishPaymentFailed(booking, paymentId);
                log.info("Payment failed for booking {} (order {}); hold stays until expiry, user may retry",
                        booking.getId(), orderId);
            }
            return "failed-recorded";
        }

        // payment.captured
        if (payment.getStatus() == Payment.Status.CAPTURED
                && paymentId.equals(payment.getRazorpayPaymentId())
                && booking.getStatus() == Booking.Status.CONFIRMED) {
            log.info("Idempotent webhook replay for booking {}", booking.getId());
            return "already-confirmed";
        }
        long webhookAmount = entity.path("amount").asLong(-1);
        String webhookCurrency = entity.path("currency").asText("");
        if (webhookAmount != payment.getAmountPaise()
                || !CURRENCY_INR.equals(webhookCurrency)
                || payment.getAmountPaise() != expectedPaise(booking)) {
            log.error("Webhook amount/currency mismatch for booking {}: webhook {} {}, payment {} {}, booking total {} — NOT confirming",
                    booking.getId(), webhookAmount, webhookCurrency,
                    payment.getAmountPaise(), payment.getCurrency(), booking.getTotalPrice());
            return "amount-mismatch";
        }
        if (booking.getStatus() != Booking.Status.PENDING || holdExpired(booking)) {
            // Money captured for a hold that already expired/was
            // cancelled. Confirming would double-book the slot, and
            // keeping the money would rob the customer — refund in
            // full, automatically and idempotently.
            boolean already = payment.getStatus() == Payment.Status.REFUNDED
                    && paymentId.equals(payment.getRazorpayPaymentId());
            autoRefundLateCapture(payment, booking, paymentId);
            return already ? "already-refunded" : "auto-refunded";
        }
        confirmCaptured(payment, booking, paymentId, null);
        return "confirmed";
    }

    /**
     * Late capture: payment completed after the 15-minute hold
     * expired (or the booking was cancelled). The slot cannot be
     * confirmed, so the full amount goes straight back. Idempotent:
     * an already-REFUNDED payment for the same payment id is a
     * replay and never refunds twice. Caller holds the booking row
     * lock (verify/webhook both fetch FOR UPDATE).
     */
    private void autoRefundLateCapture(Payment payment, Booking booking,
                                       String razorpayPaymentId) {
        if (payment.getStatus() == Payment.Status.REFUNDED
                && razorpayPaymentId.equals(payment.getRazorpayPaymentId())) {
            log.info("Late-capture refund replay for booking {} payment {} — already refunded",
                    booking.getId(), razorpayPaymentId);
            return;
        }
        String refundId = paymentGateway.refundPayment(razorpayPaymentId,
                payment.getAmountPaise(), "late-capture-booking-" + booking.getId());
        payment.setStatus(Payment.Status.REFUNDED);
        payment.setRazorpayPaymentId(razorpayPaymentId);
        payment.setRefundId(refundId);
        payment.setRefundAmountPaise(payment.getAmountPaise());
        paymentRepository.save(payment);
        if (booking.getStatus() == Booking.Status.PENDING) {
            booking.setStatus(Booking.Status.CANCELLED);
            booking.setHoldExpiresAt(null);
        }
        booking.setPaymentStatus(Booking.PaymentStatus.REFUNDED);
        bookingRepository.save(booking);
        log.warn("Late capture auto-refunded: booking {} payment {} refund {} ({} paise)",
                booking.getId(), razorpayPaymentId, refundId, payment.getAmountPaise());
        eventPublisher.publishPaymentRefunded(booking, razorpayPaymentId,
                payment.getAmountPaise());
    }

    /** Shared confirm step for verify + webhook. Caller has already
     *  verified the signature and amount. */
    private void confirmCaptured(Payment payment, Booking booking,
                                 String razorpayPaymentId, String signature) {
        payment.setStatus(Payment.Status.CAPTURED);
        payment.setRazorpayPaymentId(razorpayPaymentId);
        if (signature != null) {
            payment.setRazorpaySignature(signature);
        }
        paymentRepository.save(payment);

        booking.setStatus(Booking.Status.CONFIRMED);
        booking.setPaymentStatus(Booking.PaymentStatus.PAID);
        booking.setHoldExpiresAt(null);
        bookingRepository.save(booking);
        log.info("Booking {} CONFIRMED + PAID via payment {}", booking.getId(), razorpayPaymentId);

        eventPublisher.publishPaymentSucceeded(booking, razorpayPaymentId);
        eventPublisher.publishBookingCreated(booking);
    }

    private void assertPayable(Booking booking) {
        if (booking.getStatus() != Booking.Status.PENDING) {
            throw new BookingNotPayableException(booking.getId(), booking.getStatus());
        }
        if (holdExpired(booking)) {
            throw new BookingNotPayableException(
                    "Booking " + booking.getId() + " hold has expired — the slot was released, "
                            + "please book it again");
        }
    }

    private boolean holdExpired(Booking booking) {
        return booking.getHoldExpiresAt() != null
                && booking.getHoldExpiresAt().isBefore(now());
    }

    private long expectedPaise(Booking booking) {
        return Math.round(booking.getTotalPrice() * 100);
    }

    /** Server-side amount check: the order we created must still
     *  match the booking total and currency before any confirm. */
    private void assertAmountMatches(Payment payment, Booking booking) {
        if (payment.getAmountPaise() != expectedPaise(booking)
                || !CURRENCY_INR.equals(payment.getCurrency())) {
            throw new PaymentFailedException(
                    "Payment amount/currency does not match booking total — not confirming");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private PaymentResponse toPaymentResponse(Payment payment, Booking booking) {
        PaymentResponse response = new PaymentResponse();
        response.setId(payment.getId());
        response.setBookingId(booking.getId());
        response.setStatus(payment.getStatus().name());
        response.setAmountPaise(payment.getAmountPaise());
        response.setRazorpayPaymentId(payment.getRazorpayPaymentId());
        response.setBookingStatus(booking.getStatus().name());
        response.setPaymentStatus(booking.getPaymentStatus() == null
                ? Booking.PaymentStatus.UNPAID.name()
                : booking.getPaymentStatus().name());
        return response;
    }

    private CreateOrderResponse toOrderResponse(Payment payment, Booking booking) {
        CreateOrderResponse response = new CreateOrderResponse();
        response.setOrderId(payment.getRazorpayOrderId());
        response.setAmountPaise(payment.getAmountPaise());
        response.setCurrency(payment.getCurrency());
        response.setKeyId(keyId);
        response.setBookingId(booking.getId());
        response.setTotalPrice(booking.getTotalPrice());
        return response;
    }
}
