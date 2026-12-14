package com.arenafinder.booking.service;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.arenafinder.booking.model.Booking;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Publishes booking events to Kafka so other services (Notification)
 * can react without Booking Service knowing about them.
 *
 * This is what "Phase 6 — Kafka + Notifications" was supposed to be.
 * The old code had spring-kafka on the classpath and a Kafka topic in
 * docker-compose, but nothing ever published or consumed anything —
 * the whole event flow was decorative. This publisher + the listener
 * in notification-service make it real.
 *
 * The event is a plain JSON string (no shared schema jar — each
 * service owns its own copy of the shape, documented here):
 *   {"bookingId":1,"arenaId":2,"userId":3,"date":"2026-06-01",
 *    "startTime":"10:00","endTime":"12:00","totalPrice":1000.0,"event":"BOOKING_CREATED"}
 */
public interface BookingEventPublisher {
    void publishBookingCreated(Booking booking);

    /** Slice 2: signature/webhook verified, money captured. */
    void publishPaymentSucceeded(Booking booking, String razorpayPaymentId);

    /** Slice 2: Razorpay reported the payment failed; the booking
     *  stays PENDING until its hold expires (user may retry). */
    void publishPaymentFailed(Booking booking, String razorpayPaymentId);

    /** Slice 5: booking cancelled (paid or unpaid). */
    void publishBookingCancelled(Booking booking);

    /** Slice 5: refund issued for a cancelled paid booking. */
    void publishPaymentRefunded(Booking booking, String razorpayPaymentId,
                                long refundAmountPaise);
}

@Component
@Slf4j
class KafkaBookingEventPublisher implements BookingEventPublisher {

    static final String TOPIC = "booking-events";

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    KafkaBookingEventPublisher(KafkaTemplate<String, String> kafkaTemplate, ObjectMapper objectMapper) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void publishBookingCreated(Booking booking) {
        publish(booking, "BOOKING_CREATED", null);
    }

    @Override
    public void publishPaymentSucceeded(Booking booking, String razorpayPaymentId) {
        publish(booking, "PAYMENT_SUCCEEDED", razorpayPaymentId);
    }

    @Override
    public void publishPaymentFailed(Booking booking, String razorpayPaymentId) {
        publish(booking, "PAYMENT_FAILED", razorpayPaymentId);
    }

    @Override
    public void publishBookingCancelled(Booking booking) {
        publish(booking, "BOOKING_CANCELLED", null);
    }

    @Override
    public void publishPaymentRefunded(Booking booking, String razorpayPaymentId,
                                       long refundAmountPaise) {
        publish(booking, "PAYMENT_REFUNDED", razorpayPaymentId, refundAmountPaise);
    }

    private void publish(Booking booking, String event, String razorpayPaymentId) {
        publish(booking, event, razorpayPaymentId, null);
    }

    private void publish(Booking booking, String event, String razorpayPaymentId,
                         Long refundAmountPaise) {
        try {
            String payload = objectMapper.writeValueAsString(new BookingEvent(
                    booking.getId(),
                    booking.getArenaId(),
                    booking.getUserId(),
                    booking.getDate().toString(),
                    booking.getStartTime(),
                    booking.getEndTime(),
                    booking.getTotalPrice(),
                    event,
                    razorpayPaymentId,
                    refundAmountPaise));
            // Keyed by arena id so events for one arena stay ordered.
            kafkaTemplate.send(TOPIC, String.valueOf(booking.getArenaId()), payload);
            log.info("Published {} event for booking {}", event, booking.getId());
        } catch (JsonProcessingException e) {
            // Serialisation of our own event must never break a booking
            // that is already saved — log it and move on.
            log.error("Failed to serialise {} event for booking {}", event, booking.getId(), e);
        }
    }

    record BookingEvent(
            Long bookingId,
            Long arenaId,
            Long userId,
            String date,
            String startTime,
            String endTime,
            Double totalPrice,
            String event,
            String razorpayPaymentId,
            Long refundAmountPaise) {
    }
}
