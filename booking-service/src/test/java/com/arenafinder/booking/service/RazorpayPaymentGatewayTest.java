package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for RazorpayPaymentGateway's signature verification.
 *
 * No network: the gateway is constructed with test keys and the
 * signature is checked against a known HMAC-SHA256 test vector —
 * the same computation Razorpay's own Utils performs (HMAC-SHA256
 * over "order_id|payment_id", hex-encoded, keyed by the secret).
 * The vector below was computed independently (Python hmac) so the
 * test pins the real algorithm, not the SDK's own output:
 *   secret    = "test_secret_123"
 *   payload   = "order_ABC123|pay_XYZ789"
 *   signature = HMAC-SHA256(secret, payload), hex
 *             = 90511c59f2aa7699da2a34ba3a75734d33a8a58fb5d02eedd9bda84fe5f42f99
 */
@DisplayName("RazorpayPaymentGateway Unit Tests")
class RazorpayPaymentGatewayTest {

    private static final String TEST_KEY_ID = "rzp_test_keyid";
    private static final String TEST_SECRET = "test_secret_123";
    private static final String ORDER_ID = "order_ABC123";
    private static final String PAYMENT_ID = "pay_XYZ789";
    private static final String VALID_SIGNATURE =
            "90511c59f2aa7699da2a34ba3a75734d33a8a58fb5d02eedd9bda84fe5f42f99";

    @Test
    @DisplayName("A signature from the known HMAC-SHA256 test vector verifies")
    void verifySignature_knownVector_returnsTrue() {
        RazorpayPaymentGateway gateway =
                new RazorpayPaymentGateway(TEST_KEY_ID, TEST_SECRET);

        assertThat(gateway.verifySignature(ORDER_ID, PAYMENT_ID, VALID_SIGNATURE)).isTrue();
    }

    @Test
    @DisplayName("A tampered signature does not verify")
    void verifySignature_wrongSignature_returnsFalse() {
        RazorpayPaymentGateway gateway =
                new RazorpayPaymentGateway(TEST_KEY_ID, TEST_SECRET);

        String tampered = VALID_SIGNATURE.substring(0, VALID_SIGNATURE.length() - 1) + "0";
        assertThat(gateway.verifySignature(ORDER_ID, PAYMENT_ID, tampered)).isFalse();
    }

    @Test
    @DisplayName("A signature made with a different secret does not verify")
    void verifySignature_wrongSecret_returnsFalse() {
        RazorpayPaymentGateway gateway =
                new RazorpayPaymentGateway(TEST_KEY_ID, "a_different_secret");

        assertThat(gateway.verifySignature(ORDER_ID, PAYMENT_ID, VALID_SIGNATURE)).isFalse();
    }

    @Test
    @DisplayName("A signature for a different order id does not verify")
    void verifySignature_wrongOrderId_returnsFalse() {
        RazorpayPaymentGateway gateway =
                new RazorpayPaymentGateway(TEST_KEY_ID, TEST_SECRET);

        assertThat(gateway.verifySignature("order_OTHER", PAYMENT_ID, VALID_SIGNATURE)).isFalse();
    }

    @Test
    @DisplayName("A null signature does not verify (and does not throw)")
    void verifySignature_nullSignature_returnsFalse() {
        RazorpayPaymentGateway gateway =
                new RazorpayPaymentGateway(TEST_KEY_ID, TEST_SECRET);

        assertThat(gateway.verifySignature(ORDER_ID, PAYMENT_ID, null)).isFalse();
    }

    @Test
    @DisplayName("Blank key id fails fast at construction")
    void constructor_blankKeyId_throws() {
        assertThatThrownBy(() -> new RazorpayPaymentGateway("", TEST_SECRET))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("razorpay.key-id");
    }

    @Test
    @DisplayName("Blank key secret fails fast at construction")
    void constructor_blankKeySecret_throws() {
        assertThatThrownBy(() -> new RazorpayPaymentGateway(TEST_KEY_ID, "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("razorpay.key-secret");
    }

    @Test
    @DisplayName("getKeyId exposes the publishable key id")
    void getKeyId_returnsKeyId() {
        assertThat(new RazorpayPaymentGateway(TEST_KEY_ID, TEST_SECRET).getKeyId())
                .isEqualTo(TEST_KEY_ID);
    }
}
