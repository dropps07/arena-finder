package com.arenafinder.notification.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Unit tests for NotificationService — no Kafka, no mail server.
 */
@DisplayName("NotificationService Unit Tests")
class NotificationServiceTest {

    private final NotificationService service = new NotificationService(new ObjectMapper());

    @Test
    @DisplayName("A valid BOOKING_CREATED event produces a summary")
    void handleBookingCreated_valid_returnsSummary() {
        String payload = """
                {"event":"BOOKING_CREATED","bookingId":42,"arenaId":1,
                 "userId":5,"date":"2026-12-20","startTime":"10:00",
                 "endTime":"12:00","totalPrice":1000.0}""";

        String summary = service.handleBookingCreated(payload);

        assertThat(summary).contains("42", "2026-12-20", "10:00", "1000.00");
    }

    @Test
    @DisplayName("A non-booking event is ignored")
    void handleBookingCreated_otherEvent_returnsNull() {
        assertThat(service.handleBookingCreated("{\"event\":\"SOMETHING_ELSE\"}")).isNull();
    }

    @Test
    @DisplayName("Malformed JSON does not throw (poison messages must not kill the consumer)")
    void handleBookingCreated_malformed_returnsNull() {
        assertThat(service.handleBookingCreated("this is not json")).isNull();
        assertThat(service.handleBookingCreated("")).isNull();
    }

    @Test
    @DisplayName("PAYMENT_SUCCEEDED / REFUNDED / BOOKING_CANCELLED produce summaries")
    void handlePaymentEvents_summaries() {
        String base = "\"bookingId\":7,\"arenaId\":1,\"userId\":5,"
                + "\"date\":\"2026-12-20\",\"startTime\":\"10:00\","
                + "\"endTime\":\"12:00\",\"totalPrice\":1000.0,"
                + "\"razorpayPaymentId\":\"pay_XYZ\"";
        assertThat(service.handleBookingCreated(
                "{" + base + ",\"event\":\"PAYMENT_SUCCEEDED\"}"))
                .contains("Payment succeeded").contains("pay_XYZ");
        assertThat(service.handleBookingCreated(
                "{" + base + ",\"event\":\"PAYMENT_REFUNDED\",\"refundAmountPaise\":50000}"))
                .contains("Refund issued").contains("500.00");
        assertThat(service.handleBookingCreated(
                "{" + base + ",\"event\":\"BOOKING_CANCELLED\"}"))
                .contains("cancelled");
        assertThat(service.handleBookingCreated(
                "{" + base + ",\"event\":\"PAYMENT_FAILED\"}"))
                .contains("Payment failed");
    }
}
