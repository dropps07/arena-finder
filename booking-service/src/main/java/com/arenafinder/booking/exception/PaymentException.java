package com.arenafinder.booking.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import com.arenafinder.booking.model.Booking;

public class PaymentException {

    /** The gateway call failed (order creation, refund). A payment
     *  problem is the client's problem to retry, not a 500 — hence
     *  402 rather than the catch-all 500. */
    @ResponseStatus(HttpStatus.PAYMENT_REQUIRED)
    public static class PaymentFailedException extends RuntimeException {
        public PaymentFailedException(String message) {
            super(message);
        }

        public PaymentFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** No payment with this id / order id exists (verify + webhook
     *  lookups, slice 2). */
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public static class PaymentNotFoundException extends RuntimeException {
        public PaymentNotFoundException(String razorpayOrderId) {
            super("Payment not found for Razorpay order: " + razorpayOrderId);
        }
    }

    /**
     * The booking cannot be paid for (or confirmed after payment) in
     * its current state — only a PENDING booking with a live hold can
     * be paid for. A CONFIRMED/CANCELLED booking, or a PENDING hold
     * that already expired, is a conflict (409), not a success.
     */
    @ResponseStatus(HttpStatus.CONFLICT)
    public static class BookingNotPayableException extends RuntimeException {
        public BookingNotPayableException(Long bookingId, Booking.Status status) {
            super("Booking " + bookingId + " is " + status
                    + " — only a PENDING booking can be paid for");
        }

        public BookingNotPayableException(String message) {
            super(message);
        }
    }
}
