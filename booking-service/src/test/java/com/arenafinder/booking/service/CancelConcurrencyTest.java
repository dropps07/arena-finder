package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arenafinder.booking.config.ClockConfig;
import com.arenafinder.booking.dto.BookingDTOs.BookingResponse;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.model.Payment;
import com.arenafinder.booking.repository.BookingRepository;
import com.arenafinder.booking.repository.PaymentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Concurrent cancels of a paid booking must refund exactly once:
 * the booking row lock serialises them and the loser re-reads
 * CANCELLED. Also proves availability includes live holds only.
 */
@DataJpaTest
@Import({BookingService.class, PaymentService.class, BookingLockManager.class,
        ClockConfig.class, CancelConcurrencyTest.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:cancel-concurrency;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.show-sql=false",
        "spring.sql.init.mode=never",
        "spring.jpa.defer-datasource-initialization=false",
        "razorpay.key-id=rzp_test_x"
})
@DisplayName("Concurrent cancel refunds once (real DB)")
class CancelConcurrencyTest {

    @TestConfiguration
    static class Config {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @Autowired private BookingService bookingService;
    @Autowired private BookingRepository bookingRepository;
    @Autowired private PaymentRepository paymentRepository;
    @MockBean private ArenaClient arenaClient;
    @MockBean private BookingEventPublisher eventPublisher;
    @MockBean private PaymentGateway paymentGateway;

    @BeforeEach
    void setUp() {
        paymentRepository.deleteAll();
        bookingRepository.deleteAll();
    }

    @Test
    void twoConcurrentCancels_refundExactlyOnce() throws Exception {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(2);
        Booking booking = bookingRepository.save(Booking.builder()
                .arenaId(1L).userId(5L).date(date)
                .startTime("10:00").endTime("12:00")
                .status(Booking.Status.CONFIRMED)
                .paymentStatus(Booking.PaymentStatus.PAID)
                .totalPrice(1000.0).build());
        paymentRepository.save(Payment.builder()
                .bookingId(booking.getId()).razorpayOrderId("order_1")
                .razorpayPaymentId("pay_1").amountPaise(100000L)
                .status(Payment.Status.CAPTURED).build());
        when(paymentGateway.refundPayment(any(), anyLong(), any())).thenAnswer(inv -> {
            Thread.sleep(250); // widen the race window
            return "rfnd_1";
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<BookingResponse> cancel = () -> {
            go.await(10, TimeUnit.SECONDS);
            return bookingService.cancelBooking(booking.getId(), 5L);
        };
        Future<BookingResponse> f1 = pool.submit(cancel);
        Future<BookingResponse> f2 = pool.submit(cancel);
        go.countDown();
        List<BookingResponse> results = List.of(
                f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertThat(results).allMatch(r -> "CANCELLED".equals(r.getStatus()));
        verify(paymentGateway, times(1)).refundPayment(any(), anyLong(), any());
        assertThat(paymentRepository.findByBookingId(booking.getId()).get(0).getStatus())
                .isEqualTo(Payment.Status.REFUNDED);
    }

    @Test
    void availability_includesLiveHold_excludesExpiredHold() {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(1);
        LocalDateTime nowIst = LocalDateTime.now(ZoneId.of("Asia/Kolkata"));
        bookingRepository.save(Booking.builder().arenaId(1L).userId(5L).date(date)
                .startTime("10:00").endTime("11:00").status(Booking.Status.PENDING)
                .paymentStatus(Booking.PaymentStatus.UNPAID)
                .holdExpiresAt(nowIst.plusMinutes(10)).totalPrice(500.0).build());
        bookingRepository.save(Booking.builder().arenaId(1L).userId(6L).date(date)
                .startTime("12:00").endTime("13:00").status(Booking.Status.PENDING)
                .paymentStatus(Booking.PaymentStatus.UNPAID)
                .holdExpiresAt(nowIst.minusMinutes(1)).totalPrice(500.0).build());

        var slots = bookingService.getAvailability(1L, date);
        assertThat(slots).hasSize(1);
        assertThat(slots.get(0).startTime()).isEqualTo("10:00");
    }
}
