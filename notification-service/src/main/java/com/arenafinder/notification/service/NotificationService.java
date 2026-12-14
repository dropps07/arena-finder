package com.arenafinder.notification.service;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Turns a booking event into a notification.
 *
 * What this service actually does today: it logs a structured
 * confirmation for the booking (who, which arena, when, how much).
 * That is the honest baseline — the old service had no listener, no
 * mail code, and no config at all, despite the README claiming
 * "Phase 6 — Kafka + Notifications" was done.
 *
 * EMAIL: spring-boot-starter-mail is on the classpath and a
 * JavaMailSender bean is auto-configured when spring.mail.* properties
 * are set. Sending real email is intentionally NOT wired up here:
 * there are no SMTP credentials in this repo, and inventing them
 * would be worse than logging. To add email, set spring.mail.host /
 * username / password in .env and inject JavaMailSender here.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class NotificationService {

    private final ObjectMapper objectMapper;

    /**
     * Handles one raw event payload from the "booking-events" topic.
     * Never throws for a malformed payload — a poison message must
     * not kill the consumer loop.
     *
     * @return a human-readable summary of the notification, or null
     *         when the payload could not be understood
     */
    public String handleBookingCreated(String payload) {
        try {
            JsonNode event = objectMapper.readTree(payload);
            String type = event.path("event").asText();
            if ("PAYMENT_SUCCEEDED".equals(type) || "PAYMENT_FAILED".equals(type)
                    || "PAYMENT_REFUNDED".equals(type) || "BOOKING_CANCELLED".equals(type)) {
                String summary = switch (type) {
                    case "PAYMENT_SUCCEEDED" -> "Payment succeeded — booking #%d, payment %s, %.2f INR"
                            .formatted(event.path("bookingId").asLong(),
                                    event.path("razorpayPaymentId").asText(),
                                    event.path("totalPrice").asDouble());
                    case "PAYMENT_FAILED" -> "Payment failed — booking #%d, payment %s (hold kept until expiry)"
                            .formatted(event.path("bookingId").asLong(),
                                    event.path("razorpayPaymentId").asText());
                    case "PAYMENT_REFUNDED" -> "Refund issued — booking #%d, payment %s, %.2f INR refunded"
                            .formatted(event.path("bookingId").asLong(),
                                    event.path("razorpayPaymentId").asText(),
                                    event.path("refundAmountPaise").asLong() / 100.0);
                    default -> "Booking #%d cancelled — arena %d, user %d, %s %s–%s"
                            .formatted(event.path("bookingId").asLong(),
                                    event.path("arenaId").asLong(),
                                    event.path("userId").asLong(),
                                    event.path("date").asText(),
                                    event.path("startTime").asText(),
                                    event.path("endTime").asText());
                };
                log.info("NOTIFY: {}", summary);
                return summary;
            }
            if (!"BOOKING_CREATED".equals(type)) {
                log.debug("Ignoring non-booking event: {}", type);
                return null;
            }
            String summary = "Booking #%d confirmed — arena %d, user %d, %s %s–%s, %.2f INR".formatted(
                    event.path("bookingId").asLong(),
                    event.path("arenaId").asLong(),
                    event.path("userId").asLong(),
                    event.path("date").asText(),
                    event.path("startTime").asText(),
                    event.path("endTime").asText(),
                    event.path("totalPrice").asDouble());
            // This log line IS the notification for now (see class Javadoc).
            log.info("NOTIFY: {}", summary);
            return summary;
        } catch (Exception e) {
            log.warn("Could not parse booking event, skipping: {}", e.getMessage());
            return null;
        }
    }
}
