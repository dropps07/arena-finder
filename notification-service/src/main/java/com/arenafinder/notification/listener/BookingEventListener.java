package com.arenafinder.notification.listener;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.arenafinder.notification.service.NotificationService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Kafka consumer for the "booking-events" topic.
 *
 * The old notification-service had no listener at all — it started,
 * did nothing, and exited nothing. The topic, the producer (see
 * BookingEventPublisher in booking-service), and this consumer are
 * the three parts of the event flow; before this fix, two of the
 * three were missing.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class BookingEventListener {

    private final NotificationService notificationService;

    @KafkaListener(topics = "booking-events", groupId = "notification-service")
    public void onBookingCreated(String payload) {
        log.debug("Received booking event");
        notificationService.handleBookingCreated(payload);
    }
}
