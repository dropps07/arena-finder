package com.arenafinder.booking.service;

/**
 * The ONLY way the rest of the booking service talks to Razorpay.
 *
 * All gateway access goes through this interface so unit tests mock
 * it and never touch the network — no test may call the real Razorpay
 * API. The production implementation is {@link RazorpayPaymentGateway};
 * the key secret never leaves the server (only the publishable key id
 * is ever sent to a browser, via GET /bookings/payments/config).
 *
 * Amounts are longs in paise (₹500.00 → 50000) — never doubles —
 * so there is no floating-point rounding anywhere near the gateway.
 */
public interface PaymentGateway {

    /**
     * Creates an order with the gateway for the given amount.
     *
     * @param amountPaise amount in paise, e.g. 100000 for ₹1000.00
     * @param receipt     our reference, "booking-&lt;id&gt;"
     * @return the gateway order id (e.g. "order_N...")
     * @throws com.arenafinder.booking.exception.PaymentException.PaymentFailedException
     *         if the gateway call fails
     */
    String createOrder(long amountPaise, String receipt);

    /**
     * Refunds a captured payment (slice 5 — Ajey's policy:
     * cancelled >=12h before slot start = full refund, <12h = 50%,
     * after start = no refund; amount computed by PaymentService).
     *
     * @param razorpayPaymentId the gateway payment id ("pay_...")
     * @param amountPaise       amount in paise to refund
     * @return the gateway refund id ("rfnd_...")
     * @throws com.arenafinder.booking.exception.PaymentException.PaymentFailedException
     *         if the gateway call fails
     */
    String refundPayment(String razorpayPaymentId, long amountPaise);

    /**
     * Refund with a stable idempotency reference (e.g.
     * "cancel-booking-42"). The reference is sent to Razorpay as the
     * refund receipt + notes so a duplicate refund is identifiable in
     * the dashboard; the primary guard against double refunds is the
     * booking row lock + state transition in PaymentService, which
     * ensures this is only ever called once per booking transition.
     */
    default String refundPayment(String razorpayPaymentId, long amountPaise,
                                 String idempotencyReference) {
        return refundPayment(razorpayPaymentId, amountPaise);
    }

    /**
     * Verifies the HMAC-SHA256 signature Checkout returns — the
     * source of truth that a payment really happened. The signature
     * is computed over "order_id|payment_id" with the key secret.
     *
     * @return true only if the signature matches; false on any
     *         mismatch or malformed input (never throws for a bad
     *         signature — a bad signature is an expected failure)
     */
    boolean verifySignature(String orderId, String paymentId, String signature);

    /**
     * Verifies a Razorpay webhook: HMAC-SHA256 over the RAW request
     * body with the webhook secret (a different secret from the API
     * key secret). The body must be verified exactly as received —
     * re-serialising parsed JSON would change the bytes and break
     * the signature.
     *
     * @return true only if the signature matches and a webhook
     *         secret is configured; false otherwise (never throws)
     */
    boolean verifyWebhookSignature(String payload, String signature);
}
