package com.arenafinder.booking.service;

import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.arenafinder.booking.exception.PaymentException.PaymentFailedException;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import com.razorpay.Utils;

import lombok.extern.slf4j.Slf4j;

/**
 * Razorpay implementation of {@link PaymentGateway}, using the
 * official razorpay-java SDK.
 *
 * Fail-fast: like JwtUtil with the JWT secret, this bean refuses to
 * start with blank keys — a booking service that cannot talk to
 * Razorpay must say so at startup, not fail the first user who tries
 * to pay. Keys come from application.yml
 * (razorpay.key-id / razorpay.key-secret ← RAZORPAY_KEY_ID /
 * RAZORPAY_KEY_SECRET). Test-mode keys are free at razorpay.com →
 * Settings → API Keys; see .env.example.
 *
 * The key SECRET never leaves this class: only the publishable key id
 * is exposed, via PaymentService.getKeyId() → GET /bookings/payments/config.
 */
@Component
@Slf4j
public class RazorpayPaymentGateway implements PaymentGateway {

    private final String keyId;
    private final String keySecret;
    private final String webhookSecret;
    private final RazorpayClient client;

    @Autowired
    public RazorpayPaymentGateway(
            @Value("${razorpay.key-id:}") String keyId,
            @Value("${razorpay.key-secret:}") String keySecret,
            @Value("${razorpay.webhook-secret:}") String webhookSecret) {
        this.keyId = requireKeys(keyId, keySecret);
        this.keySecret = keySecret;
        // Webhook secret is NOT fail-fast: webhooks need a public URL
        // (Razorpay cannot reach localhost), so local dev legitimately
        // runs without one. verifyWebhookSignature then returns false
        // for everything — fail closed, never accept unverified.
        this.webhookSecret = webhookSecret;
        if (webhookSecret == null || webhookSecret.isBlank()) {
            log.warn("razorpay.webhook-secret is not set — webhook "
                    + "reconciliation is disabled (all webhooks rejected). "
                    + "The synchronous verify endpoint still works.");
        }
        try {
            this.client = new RazorpayClient(keyId, keySecret);
        } catch (RazorpayException e) {
            throw new IllegalStateException("Failed to initialise the Razorpay client", e);
        }
    }

    /** No-webhook-secret constructor (tests / local dev without a
     *  public URL). Webhooks are rejected until a secret is set. */
    RazorpayPaymentGateway(String keyId, String keySecret) {
        this(keyId, keySecret, "");
    }

    /** The publishable key id — safe to send to the browser. */
    public String getKeyId() {
        return keyId;
    }

    @Override
    public String createOrder(long amountPaise, String receipt) {
        try {
            JSONObject request = new JSONObject()
                    .put("amount", amountPaise)
                    .put("currency", "INR")
                    .put("receipt", receipt);
            Order order = client.orders.create(request);
            String orderId = order.get("id");
            log.info("Razorpay order {} created for receipt {}", orderId, receipt);
            return orderId;
        } catch (RazorpayException e) {
            throw new PaymentFailedException("Failed to create a Razorpay order: " + e.getMessage(), e);
        }
    }

    @Override
    public String refundPayment(String razorpayPaymentId, long amountPaise) {
        return refundPayment(razorpayPaymentId, amountPaise, null);
    }

    @Override
    public String refundPayment(String razorpayPaymentId, long amountPaise,
                                String idempotencyReference) {
        try {
            JSONObject request = new JSONObject().put("amount", amountPaise);
            if (idempotencyReference != null && !idempotencyReference.isBlank()) {
                request.put("receipt", idempotencyReference);
                request.put("notes", new JSONObject()
                        .put("idempotency_reference", idempotencyReference));
            }
            com.razorpay.Refund refund = client.payments.refund(razorpayPaymentId, request);
            String refundId = refund.get("id");
            log.info("Razorpay refund {} issued for payment {} ({} paise)",
                    refundId, razorpayPaymentId, amountPaise);
            return refundId;
        } catch (RazorpayException e) {
            throw new PaymentFailedException(
                    "Failed to refund Razorpay payment " + razorpayPaymentId + ": " + e.getMessage(), e);
        }
    }

    @Override
    public boolean verifySignature(String orderId, String paymentId, String signature) {
        try {
            JSONObject attributes = new JSONObject()
                    .put("razorpay_order_id", orderId)
                    .put("razorpay_payment_id", paymentId)
                    .put("razorpay_signature", signature);
            return Utils.verifyPaymentSignature(attributes, keySecret);
        } catch (RazorpayException e) {
            // Missing/malformed attributes — not a valid signature.
            log.warn("Razorpay signature verification failed for order {}: {}", orderId, e.getMessage());
            return false;
        } catch (RuntimeException e) {
            // org.json.JSONException: a null/missing attribute means
            // JSONObject.getString() throws instead of returning
            // false — a malformed payload is still just "not verified".
            log.warn("Razorpay signature verification failed for order {}: {}", orderId, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean verifyWebhookSignature(String payload, String signature) {
        if (webhookSecret == null || webhookSecret.isBlank()
                || payload == null || signature == null || signature.isBlank()) {
            log.warn("Webhook rejected: {}",
                    webhookSecret == null || webhookSecret.isBlank()
                            ? "no webhook secret configured"
                            : "missing payload/signature");
            return false;
        }
        try {
            return Utils.verifyWebhookSignature(payload, signature, webhookSecret);
        } catch (RazorpayException | RuntimeException e) {
            log.warn("Webhook signature verification failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Fail fast on missing keys, mirroring JwtUtil.requireStrongSecret.
     * Blank means unset — application.yml supplies no default, so a
     * missing RAZORPAY_KEY_ID / RAZORPAY_KEY_SECRET must be caught
     * here, at startup, with a message that says what to set.
     */
    static String requireKeys(String keyId, String keySecret) {
        if (keyId == null || keyId.isBlank()) {
            throw new IllegalArgumentException(
                    "razorpay.key-id is not set. Set RAZORPAY_KEY_ID in .env "
                            + "(test-mode key from razorpay.com → Settings → API Keys; "
                            + "see .env.example).");
        }
        if (keySecret == null || keySecret.isBlank()) {
            throw new IllegalArgumentException(
                    "razorpay.key-secret is not set. Set RAZORPAY_KEY_SECRET in .env "
                            + "(test-mode key from razorpay.com → Settings → API Keys; "
                            + "see .env.example). Never commit the secret.");
        }
        return keyId;
    }
}
