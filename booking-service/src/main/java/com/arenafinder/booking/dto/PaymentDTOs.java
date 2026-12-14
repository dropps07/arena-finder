package com.arenafinder.booking.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

public class PaymentDTOs {

    /**
     * What POST /bookings/{id}/payments/order returns: everything
     * Checkout.js needs to open the payment sheet, plus the booking
     * it belongs to. amountPaise is a long in paise (₹1000.00 →
     * 100000) — the frontend passes it straight to Razorpay.
     */
    @Data
    public static class CreateOrderResponse {
        private String orderId;
        private long amountPaise;
        private String currency;
        private String keyId;
        private Long bookingId;
        private Double totalPrice;
    }

    /**
     * What Checkout.js posts back to POST /bookings/{id}/payments/verify
     * (slice 2). The signature is verified server-side against the
     * key secret before anything is confirmed.
     */
    @Data
    public static class VerifyPaymentRequest {
        @NotBlank(message = "razorpayOrderId is required")
        private String razorpayOrderId;
        @NotBlank(message = "razorpayPaymentId is required")
        private String razorpayPaymentId;
        @NotBlank(message = "razorpaySignature is required")
        private String razorpaySignature;
    }

    /** One payment attempt, as returned by the verify endpoint (slice 2). */
    @Data
    public static class PaymentResponse {
        private Long id;
        private Long bookingId;
        private String status;
        private long amountPaise;
        private String razorpayPaymentId;
        /** Booking status after verification (CONFIRMED on success). */
        private String bookingStatus;
        /** UNPAID / PAID / REFUNDED after verification. */
        private String paymentStatus;
    }
}
