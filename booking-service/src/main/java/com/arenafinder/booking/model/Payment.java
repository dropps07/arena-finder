package com.arenafinder.booking.model;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One payment attempt against a booking, paid through Razorpay.
 *
 * A booking starts UNPAID with a PENDING hold (slice 1). When the
 * user pays, the flow is:
 *   1. POST /bookings/{id}/payments/order creates a Razorpay order
 *      and a Payment row in status CREATED (amount in paise).
 *   2. Checkout.js collects the payment; slice 2 verifies the
 *      signature and flips this row to CAPTURED, the booking to
 *      CONFIRMED and its paymentStatus to PAID.
 *
 * The row is the record of what Razorpay said, not what the frontend
 * claimed — the signature check (slice 2) is the source of truth.
 * Webhook reconciliation (slice 2) looks rows up by razorpayOrderId
 * and is idempotent on razorpayPaymentId.
 *
 * Money is stored as a long in paise (₹500.00 → 50000) so there is
 * no floating-point rounding anywhere near the gateway. The booking's
 * totalPrice (Double, rupees) is converted once, in PaymentService.
 */
@Entity
@Table(name = "payments", indexes = {
        @Index(name = "idx_payments_booking_id", columnList = "booking_id")
})
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Payment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The booking this payment is for. */
    @Column(name = "booking_id", nullable = false)
    private Long bookingId;

    /** Razorpay order id (e.g. "order_N..."), unique per order. */
    @Column(name = "razorpay_order_id", nullable = false, unique = true)
    private String razorpayOrderId;

    /** Razorpay payment id (e.g. "pay_N..."), set once the payment succeeds. */
    @Column(name = "razorpay_payment_id")
    private String razorpayPaymentId;

    /** HMAC-SHA256 signature returned by Checkout, stored for audit. */
    @Column(name = "razorpay_signature")
    private String razorpaySignature;

    /** Amount in paise (₹1000.00 → 100000). */
    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    /** Always "INR" today — a column, not a constant, so a second
     *  currency is a data change rather than a code change. */
    @Column(nullable = false)
    @Builder.Default
    private String currency = "INR";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    @Builder.Default
    private Status status = Status.CREATED;

    /** Razorpay refund id (slice 5), null until refunded. */
    @Column(name = "refund_id")
    private String refundId;

    /** Refunded amount in paise (slice 5): full amount when
     *  cancelled >=12h before the slot, half when <12h. */
    @Column(name = "refund_amount_paise")
    private Long refundAmountPaise;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public enum Status {
        /** Order created with Razorpay, not yet paid. */
        CREATED,
        /** Signature verified — money captured, booking confirmed. */
        CAPTURED,
        /** Razorpay reported the payment failed. */
        FAILED,
        /** Fully refunded (slice 5: cancelled >=12h before slot). */
        REFUNDED,
        /** Half refunded (slice 5: cancelled <12h before slot). */
        PARTIALLY_REFUNDED
    }
}
