package com.arenafinder.booking.config;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * All booking wall-clock logic (holds, refund windows, past-slot
 * checks) is in Asia/Kolkata: slots are booked in IST, so "now"
 * must be IST even when the container runs in UTC (Docker default).
 * Injecting a Clock also makes boundary tests deterministic.
 */
@Configuration
public class ClockConfig {

    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    @Bean
    public Clock clock() {
        return Clock.system(ZONE);
    }
}
