package com.arenafinder.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arenafinder.booking.dto.BookingDTOs.BookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.CreateBookingRequest;
import com.arenafinder.booking.exception.BookingException.IdempotencyKeyReuseException;
import com.arenafinder.booking.exception.BookingException.SlotAlreadyBookedException;
import com.arenafinder.booking.repository.BookingLockRepository;
import com.arenafinder.booking.repository.BookingRepository;

/**
 * Integration proof for concurrency-safe booking + idempotency.
 *
 * Unlike BookingServiceTest (all mocks), this runs the real
 * BookingService + BookingLockManager against a real database (H2
 * in-memory; production is PostgreSQL — both honour
 * SELECT ... FOR UPDATE and unique constraints, which is all this
 * design relies on). Only the arena lookup and the Kafka publisher
 * are mocked.
 *
 * NOT_SUPPORTED: each thread must run in its own real transaction
 * and see the others' commits — a test-managed transaction would
 * hide exactly the race this test exists to prove.
 */
@DataJpaTest
@Import({BookingService.class, BookingLockManager.class, com.arenafinder.booking.config.ClockConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-concurrency;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.show-sql=false",
        "spring.sql.init.mode=never",
        "spring.jpa.defer-datasource-initialization=false"
})
@DisplayName("Booking concurrency + idempotency (real DB)")
class BookingConcurrencyIdempotencyTest {

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private BookingLockRepository lockRepository;

    @MockBean
    private ArenaClient arenaClient;

    @MockBean
    private BookingEventPublisher eventPublisher;

    @MockBean
    private PaymentService paymentService;

    private final LocalDate date = LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).plusDays(7);

    @BeforeEach
    void setUp() {
        bookingRepository.deleteAll();
        lockRepository.deleteAll();
        when(arenaClient.getArena(1L)).thenReturn(Optional.of(
                new ArenaClient.ArenaInfo(1L, "Sunrise Turf", 500.0, "06:00", "22:00")));
    }

    private CreateBookingRequest request(String start, String end) {
        CreateBookingRequest r = new CreateBookingRequest();
        r.setArenaId(1L);
        r.setDate(date);
        r.setStartTime(start);
        r.setEndTime(end);
        return r;
    }

    /** Runs all tasks from a common starting latch so they truly race. */
    private List<Object> race(List<Callable<BookingResponse>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<BookingResponse> task : tasks) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                try {
                    return (Object) task.call();
                } catch (Exception e) {
                    return e;
                }
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        List<Object> results = new ArrayList<>();
        for (Future<Object> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        return results;
    }

    @Test
    @DisplayName("8 concurrent overlapping bookings: exactly one wins, seven get 409")
    void concurrentOverlapping_exactlyOneWins() throws Exception {
        List<Callable<BookingResponse>> tasks = new ArrayList<>();
        for (long user = 1; user <= 8; user++) {
            long userId = user;
            // Overlapping but not identical windows, like real users.
            String start = user % 2 == 0 ? "10:00" : "11:00";
            String end = user % 2 == 0 ? "12:00" : "13:00";
            tasks.add(() -> bookingService.createBooking(request(start, end), userId));
        }

        List<Object> results = race(tasks);

        long wins = results.stream().filter(r -> r instanceof BookingResponse).count();
        long conflicts = results.stream()
                .filter(r -> r instanceof SlotAlreadyBookedException).count();
        assertThat(wins).as("exactly one concurrent booking succeeds").isEqualTo(1);
        assertThat(conflicts).as("every loser gets a clean 409, not a 500").isEqualTo(7);
        assertThat(bookingRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Concurrent non-overlapping bookings both succeed (lock is per arena+day, check is exact)")
    void concurrentAdjacent_bothWin() throws Exception {
        List<Object> results = race(List.of(
                () -> bookingService.createBooking(request("10:00", "12:00"), 1L),
                () -> bookingService.createBooking(request("12:00", "14:00"), 2L)));

        assertThat(results).allMatch(r -> r instanceof BookingResponse);
        assertThat(bookingRepository.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("4 concurrent retries with the same Idempotency-Key create one booking, all return it")
    void concurrentSameKey_oneBookingSameId() throws Exception {
        List<Callable<BookingResponse>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> bookingService.createBooking(
                    request("10:00", "12:00"), 5L, "retry-key-1"));
        }

        List<Object> results = race(tasks);

        assertThat(results).allMatch(r -> r instanceof BookingResponse);
        List<Long> ids = results.stream()
                .map(r -> ((BookingResponse) r).getId()).distinct().toList();
        assertThat(ids).as("every retry returns the original booking").hasSize(1);
        assertThat(bookingRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Sequential replay returns the original booking; no second row")
    void replaySameKeySamePayload_returnsOriginal() {
        BookingResponse first = bookingService.createBooking(
                request("10:00", "12:00"), 5L, "key-abc");
        BookingResponse replay = bookingService.createBooking(
                request("10:00", "12:00"), 5L, "key-abc");

        assertThat(replay.getId()).isEqualTo(first.getId());
        assertThat(replay.getStatus()).isEqualTo("PENDING");
        assertThat(bookingRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Same key with a different payload is rejected 422")
    void sameKeyDifferentPayload_rejected() {
        bookingService.createBooking(request("10:00", "12:00"), 5L, "key-xyz");

        assertThatThrownBy(() -> bookingService.createBooking(
                request("14:00", "16:00"), 5L, "key-xyz"))
                .isInstanceOf(IdempotencyKeyReuseException.class);
        assertThat(bookingRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Keys are scoped per user: another user may reuse the same key value")
    void sameKeyDifferentUser_independent() {
        BookingResponse mine = bookingService.createBooking(
                request("10:00", "12:00"), 5L, "shared-key");
        BookingResponse theirs = bookingService.createBooking(
                request("14:00", "16:00"), 6L, "shared-key");

        assertThat(theirs.getId()).isNotEqualTo(mine.getId());
        assertThat(bookingRepository.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Expired PENDING hold does not block a new booking (payments slice 1 still holds)")
    void expiredHold_freesSlot() {
        BookingResponse hold = bookingService.createBooking(request("10:00", "12:00"), 5L);
        // Simulate the hold expiring before the sweeper runs.
        bookingRepository.findById(hold.getId()).ifPresent(b -> {
            b.setHoldExpiresAt(java.time.LocalDateTime.now().minusMinutes(1));
            bookingRepository.saveAndFlush(b);
        });

        BookingResponse next = bookingService.createBooking(request("10:00", "12:00"), 6L);
        assertThat(next.getStatus()).isEqualTo("PENDING");
        assertThat(next.getId()).isNotEqualTo(hold.getId());
    }
}
