package com.arenafinder.booking.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.arenafinder.booking.config.ClockConfig;
import com.arenafinder.booking.dto.BookingDTOs.ArenaBookingSummary;
import com.arenafinder.booking.dto.BookingDTOs.BookedSlot;
import com.arenafinder.booking.dto.BookingDTOs.OwnerBookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.OwnerRevenueResponse;
import com.arenafinder.booking.dto.BookingDTOs.BookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.CreateBookingRequest;
import com.arenafinder.booking.exception.BookingException.ArenaNotFoundException;
import com.arenafinder.booking.exception.BookingException.IdempotencyKeyReuseException;
import com.arenafinder.booking.exception.BookingException.BookingNotFoundException;
import com.arenafinder.booking.exception.BookingException.SlotAlreadyBookedException;
import com.arenafinder.booking.exception.BookingException.UnauthorizedBookingAccessException;
import com.arenafinder.booking.exception.PaymentException.BookingNotPayableException;
import com.arenafinder.booking.model.Booking;
import com.arenafinder.booking.repository.BookingRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Booking rules, in order:
 * 1. Times must be valid and end after start (also enforced by @Pattern
 *    on the DTO — this is the defence in depth for direct callers).
 * 2. Idempotent replay: if the client sent an Idempotency-Key that
 *    already created a booking for this user, return that booking
 *    (same payload) or reject 422 (different payload) — a retry after
 *    a network blip must never create a second booking.
 * 3. The arena must exist, verified through the Arena Service REST API
 *    (never its database). The old code booked arena #999999 happily.
 * 4. No overlapping CONFIRMED booking — or unexpired PENDING hold —
 *    for the same arena and day. The old code only rejected an exact
 *    start-time match, so 10:00–12:00 and 11:00–13:00 both succeeded.
 * 5. Price is computed from the arena's pricePerHour × hours.
 *    The old code hardcoded totalPrice to 0.0.
 * 6. A new booking is a PENDING hold, not a confirmation: the slot
 *    is held for HOLD_MINUTES and the user must pay (PaymentService)
 *    before it expires. No BOOKING_CREATED event is published here —
 *    it is published by confirmBookingAfterPayment(), once payment
 *    succeeds (slice 2), so downstream services never hear about a
 *    booking that was never paid for.
 *
 * CONCURRENCY: the overlap check is a read followed by a write, so
 * two concurrent requests can both pass it. The old code ran at
 * SERIALIZABLE isolation, which made PostgreSQL abort the second
 * writer — correct, but it surfaced as a 500. Now createBooking
 * takes a database row lock (BookingLockManager) keyed by
 * arena+day — plus the idempotency key, when present — before
 * re-checking overlap inside the transaction. The second writer
 * waits, then sees the winner's committed booking and returns a
 * clean 409. The lock lives in the database, so it also works
 * across service instances; different arenas/days never block each
 * other. The unique (userId, idempotencyKey) constraint is the
 * backstop for duplicate retries.
 */
@Service
@Slf4j
public class BookingService {

    /** How long a PENDING booking holds its slot while the user pays. */
    static final long HOLD_MINUTES = 15;

    /** Longest accepted Idempotency-Key (UUIDs are 36 chars). */
    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final BookingRepository bookingRepository;
    private final ArenaClient arenaClient;
    private final BookingEventPublisher eventPublisher;
    private final BookingLockManager lockManager;
    private final PaymentService paymentService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    @Autowired
    public BookingService(BookingRepository bookingRepository,
                          ArenaClient arenaClient,
                          BookingEventPublisher eventPublisher,
                          BookingLockManager lockManager,
                          PaymentService paymentService,
                          PlatformTransactionManager transactionManager,
                          Clock clock) {
        this.bookingRepository = bookingRepository;
        this.arenaClient = arenaClient;
        this.eventPublisher = eventPublisher;
        this.lockManager = lockManager;
        this.paymentService = paymentService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** Keyless create — kept for callers that send no Idempotency-Key. */
    public BookingResponse createBooking(CreateBookingRequest request, Long userId) {
        return createBooking(request, userId, null);
    }

    /**
     * Creates a PENDING hold, concurrency-safely and idempotently.
     *
     * Deliberately NOT @Transactional as a whole: lock rows are
     * ensured first (their own short transactions), then the actual
     * check-and-insert runs in one transaction that holds the row
     * locks. One connection at a time — no pool-exhaustion deadlock.
     */
    public BookingResponse createBooking(CreateBookingRequest request, Long userId,
                                         String idempotencyKey) {
        log.info("Creating booking for arena: {} by user: {}", request.getArenaId(), userId);

        LocalTime start = parseTime(request.getStartTime(), "startTime");
        LocalTime end = parseTime(request.getEndTime(), "endTime");
        if (!end.isAfter(start)) {
            throw new IllegalArgumentException("endTime must be after startTime");
        }

        String key = normalizeIdempotencyKey(idempotencyKey);
        String fingerprint = fingerprint(request);

        // Fast-path replay: no lock, no arena call. The authoritative
        // re-check happens again under the lock below, because a
        // concurrent identical retry may not have committed yet.
        if (key != null) {
            Optional<BookingResponse> replay = replayIfPresent(userId, key, fingerprint);
            if (replay.isPresent()) {
                return replay.get();
            }
        }

        // The arena must exist, and we need its price. Fail closed if
        // the Arena Service is down (see ArenaClient). Done before
        // locking so a slow arena call never holds the slot lock.
        ArenaClient.ArenaInfo arena = arenaClient.getArena(request.getArenaId())
                .orElseThrow(() -> new ArenaNotFoundException(request.getArenaId()));
        validateSlot(request, arena, start, end);

        Set<String> lockKeys = new LinkedHashSet<>();
        lockKeys.add("arena:" + request.getArenaId() + ":" + request.getDate());
        if (key != null) {
            lockKeys.add("idem:" + userId + ":" + key);
        }
        lockManager.ensureLocks(lockKeys);

        return transactionTemplate.execute(status -> {
            // Serialise per arena+day (and per idempotency key) in
            // the database. From here to commit, no other creator
            // for this slot can interleave its check and insert.
            lockManager.acquireLocks(lockKeys);

            if (key != null) {
                Optional<BookingResponse> replay = replayIfPresent(userId, key, fingerprint);
                if (replay.isPresent()) {
                    return replay.get();
                }
            }

            boolean slotTaken = bookingRepository.existsOverlappingBookingIncludingHolds(
                    request.getArenaId(),
                    request.getDate(),
                    Booking.Status.CONFIRMED,
                    Booking.Status.PENDING,
                    now(),
                    request.getStartTime(),
                    request.getEndTime());

            if (slotTaken) {
                throw new SlotAlreadyBookedException();
            }

            double hours = Duration.between(start, end).toMinutes() / 60.0;
            double totalPrice = Math.round(arena.pricePerHour() * hours * 100.0) / 100.0;

            Booking booking = Booking.builder()
                    .arenaId(request.getArenaId())
                    .userId(userId)
                    .date(request.getDate())
                    .startTime(request.getStartTime())
                    .endTime(request.getEndTime())
                    .status(Booking.Status.PENDING)
                    .paymentStatus(Booking.PaymentStatus.UNPAID)
                    .holdExpiresAt(now().plusMinutes(HOLD_MINUTES))
                    .totalPrice(totalPrice)
                    .idempotencyKey(key)
                    .requestFingerprint(key == null ? null : fingerprint)
                    .build();

            // Flush inside the transaction so a unique-constraint
            // violation (the idempotency backstop) surfaces here,
            // not as an opaque commit failure after we return.
            booking = bookingRepository.saveAndFlush(booking);
            log.info("Booking {} created as PENDING hold ({} INR, hold until {})",
                    booking.getId(), totalPrice, booking.getHoldExpiresAt());

            // No event here: BOOKING_CREATED is published by
            // confirmBookingAfterPayment() once payment succeeds.
            return mapToResponse(booking);
        });
    }

    /**
     * Slot sanity against IST now and the arena's hours. Past slots
     * and closed-venue slots are rejected before any hold is created.
     * Hours in the data are same-day (24x7 venues are 00:00-23:59);
     * a close at/before open is treated as overnight (e.g. 18:00-02:00
     * allows evening starts and after-midnight ends).
     */
    void validateSlot(CreateBookingRequest request, ArenaClient.ArenaInfo arena,
                      LocalTime start, LocalTime end) {
        LocalDateTime slotStart = LocalDateTime.of(request.getDate(), start);
        if (!slotStart.isAfter(now())) {
            throw new IllegalArgumentException(
                    "Cannot book a slot in the past: " + request.getDate() + " " + start
                            + " IST has already started");
        }
        if (arena.openTime() == null || arena.closeTime() == null) {
            return;
        }
        LocalTime open = parseTime(arena.openTime(), "openTime");
        LocalTime close = parseTime(arena.closeTime(), "closeTime");
        boolean within;
        if (close.isAfter(open)) {
            within = !start.isBefore(open) && !end.isAfter(close);
        } else {
            // Overnight venue: slot must sit in [open, 24:00) or [00:00, close].
            within = (!start.isBefore(open) && end.isAfter(start))
                    || (!end.isAfter(close) && start.isBefore(close));
        }
        if (!within) {
            throw new IllegalArgumentException(
                    arena.name() + " is open " + arena.openTime() + "-" + arena.closeTime()
                            + " — slot " + request.getStartTime() + "-" + request.getEndTime()
                            + " is outside opening hours");
        }
    }

    /**
     * If this user already used the key: same payload → the original
     * booking; different payload → 422. Empty if the key is new.
     */
    private Optional<BookingResponse> replayIfPresent(Long userId, String key,
                                                      String fingerprint) {
        return bookingRepository.findByUserIdAndIdempotencyKey(userId, key)
                .map(existing -> {
                    if (!fingerprint.equals(existing.getRequestFingerprint())) {
                        throw new IdempotencyKeyReuseException();
                    }
                    log.info("Idempotent replay of booking {} for user {}",
                            existing.getId(), userId);
                    return mapToResponse(existing);
                });
    }

    /** Blank header = no key (backwards compatible); over-long = 400. */
    static String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String key = idempotencyKey.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "Idempotency-Key must be at most "
                            + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return key;
    }

    /** SHA-256 of the payload fields that define the booking. */
    static String fingerprint(CreateBookingRequest request) {
        String payload = request.getArenaId() + "|" + request.getDate()
                + "|" + request.getStartTime() + "|" + request.getEndTime();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed on every JVM; this cannot happen.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Confirms a PENDING booking after its payment is verified
     * (called by PaymentService.verifyAndConfirm in slice 2).
     * Flips the booking to CONFIRMED + PAID and only then publishes
     * BOOKING_CREATED — downstream services never hear about a
     * booking that was never paid for.
     */
    @Transactional
    public BookingResponse confirmBookingAfterPayment(Long bookingId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new BookingNotFoundException(bookingId));

        if (booking.getStatus() != Booking.Status.PENDING) {
            throw new BookingNotPayableException(bookingId, booking.getStatus());
        }

        booking.setStatus(Booking.Status.CONFIRMED);
        booking.setPaymentStatus(Booking.PaymentStatus.PAID);
        booking = bookingRepository.save(booking);
        log.info("Booking {} confirmed after payment", bookingId);

        eventPublisher.publishBookingCreated(booking);
        return mapToResponse(booking);
    }

    public BookingResponse getBookingById(Long id, Long userId) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new BookingNotFoundException(id));

        if (!booking.getUserId().equals(userId)) {
            throw new UnauthorizedBookingAccessException();
        }
        return mapToResponse(booking);
    }

    public List<BookingResponse> getMyBookings(Long userId) {
        return bookingRepository.findByUserId(userId).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    /**
     * Availability for one arena on one day: CONFIRMED bookings plus
     * live PENDING holds (a held slot is not free — offering it only
     * produces a 409 when the user tries to book). Expired holds and
     * cancelled bookings block nothing. Times only, no user data.
     */
    public List<BookedSlot> getAvailability(Long arenaId, LocalDate date) {
        return bookingRepository.findBlockingBookings(arenaId, date,
                        Booking.Status.CONFIRMED, Booking.Status.PENDING, now()).stream()
                .map(b -> new BookedSlot(b.getStartTime(), b.getEndTime()))
                .collect(Collectors.toList());
    }

    /**
     * Slice 5 cancellation. Idempotent: cancelling an already
     * CANCELLED booking returns it as-is (no second refund, no
     * error) — a double-click or retry is safe.
     *  - PENDING/unpaid hold: cancel, slot freed, no refund.
     *  - CONFIRMED + PAID: refund per policy (>=12h full, <12h 50%,
     *    after start cannot cancel) via PaymentService, which calls
     *    the gateway BEFORE changing state — refund failure leaves
     *    the booking CONFIRMED.
     *  - CONFIRMED legacy unpaid: cancel, no refund.
     */
    @Transactional
    public BookingResponse cancelBooking(Long id, Long userId) {
        // Row lock first: two concurrent cancels serialise here. The
        // loser waits, then re-reads CANCELLED and returns the
        // existing result — it never reaches the refund call, so two
        // 50% refunds can never add up to 100%.
        Booking booking = bookingRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BookingNotFoundException(id));

        if (!booking.getUserId().equals(userId)) {
            throw new UnauthorizedBookingAccessException();
        }
        if (booking.getStatus() == Booking.Status.CANCELLED) {
            log.info("Idempotent cancel replay for booking {}", id);
            return mapToResponse(booking);
        }
        if (booking.getStatus() == Booking.Status.CONFIRMED
                && booking.getPaymentStatus() == Booking.PaymentStatus.PAID) {
            double refundRupees = paymentService.refundAndCancel(booking);
            BookingResponse response = mapToResponse(booking);
            response.setRefundAmount(refundRupees);
            return response;
        }
        booking.setStatus(Booking.Status.CANCELLED);
        booking.setHoldExpiresAt(null);
        booking = bookingRepository.save(booking);
        log.info("Booking {} cancelled (unpaid, slot freed)", id);
        eventPublisher.publishBookingCancelled(booking);
        return mapToResponse(booking);
    }

    /** Slice 3: counts for arena-service's delete guard. "Upcoming"
     *  = slot end still in the future. CONFIRMED plus unexpired
     *  PENDING holds block deletion. */
    public ArenaBookingSummary getArenaBookingSummary(Long arenaId) {
        LocalDateTime now = now();
        long confirmed = 0, upcomingConfirmed = 0, upcomingHolds = 0;
        for (Booking b : bookingRepository.findByArenaId(arenaId)) {
            boolean upcoming = LocalDateTime.of(b.getDate(),
                    LocalTime.parse(b.getEndTime())).isAfter(now);
            if (b.getStatus() == Booking.Status.CONFIRMED) {
                confirmed++;
                if (upcoming) upcomingConfirmed++;
            } else if (b.getStatus() == Booking.Status.PENDING && upcoming
                    && b.getHoldExpiresAt() != null && b.getHoldExpiresAt().isAfter(now)) {
                upcomingHolds++;
            }
        }
        ArenaBookingSummary summary = new ArenaBookingSummary();
        summary.setArenaId(arenaId);
        summary.setConfirmedCount(confirmed);
        summary.setUpcomingConfirmedCount(upcomingConfirmed);
        summary.setUpcomingPendingHoldCount(upcomingHolds);
        summary.setUpcomingCount(upcomingConfirmed + upcomingHolds);
        return summary;
    }

    /** Slice 4: bookings on arenas the caller owns. Ownership by
     *  construction — arena ids come from arena-service /arenas/mine
     *  for this user, so another owner's bookings can never appear.
     *  A PLAYER (or owner with no arenas) gets an empty list. */
    public List<OwnerBookingResponse> getOwnerBookings(Long ownerId, String role,
                                                       LocalDate from, LocalDate to) {
        List<ArenaClient.ArenaInfo> arenas = ownerArenas(ownerId, role);
        if (arenas.isEmpty()) return List.of();
        LocalDate[] range = normaliseRange(from, to);
        java.util.Map<Long, String> names = arenas.stream()
                .collect(Collectors.toMap(ArenaClient.ArenaInfo::id,
                        ArenaClient.ArenaInfo::name));
        return bookingRepository
                .findByArenaIdInAndDateBetweenOrderByDateAscStartTimeAsc(
                        List.copyOf(names.keySet()), range[0], range[1])
                .stream()
                .map(b -> {
                    OwnerBookingResponse r = new OwnerBookingResponse();
                    r.setId(b.getId());
                    r.setArenaId(b.getArenaId());
                    r.setArenaName(names.get(b.getArenaId()));
                    r.setUserId(b.getUserId());
                    r.setDate(b.getDate());
                    r.setStartTime(b.getStartTime());
                    r.setEndTime(b.getEndTime());
                    r.setStatus(b.getStatus().name());
                    r.setTotalPrice(b.getTotalPrice());
                    r.setPaymentStatus(b.getPaymentStatus() == null
                            ? Booking.PaymentStatus.UNPAID.name()
                            : b.getPaymentStatus().name());
                    return r;
                })
                .collect(Collectors.toList());
    }

    /** Slice 4: revenue = CONFIRMED + PAID only, per arena + total.
     *  PENDING/CANCELLED never count; refunded amount is reported
     *  separately (refunded bookings are CANCELLED, already excluded). */
    public OwnerRevenueResponse getOwnerRevenue(Long ownerId, String role,
                                                LocalDate from, LocalDate to) {
        LocalDate[] range = normaliseRange(from, to);
        OwnerRevenueResponse response = new OwnerRevenueResponse();
        response.setFrom(range[0]);
        response.setTo(range[1]);
        response.setCurrency("INR");
        List<ArenaClient.ArenaInfo> arenas = ownerArenas(ownerId, role);
        if (arenas.isEmpty()) {
            response.setTotalRevenue(0.0);
            response.setBookingCount(0);
            response.setPaidCount(0);
            response.setRefundedAmount(0.0);
            response.setPerArena(List.of());
            return response;
        }
        java.util.Map<Long, String> names = arenas.stream()
                .collect(Collectors.toMap(ArenaClient.ArenaInfo::id,
                        ArenaClient.ArenaInfo::name));
        List<Booking> bookings = bookingRepository
                .findByArenaIdInAndDateBetweenOrderByDateAscStartTimeAsc(
                        List.copyOf(names.keySet()), range[0], range[1]);
        double total = 0.0, refunded = 0.0;
        long paid = 0;
        java.util.Map<Long, OwnerRevenueResponse.ArenaRevenue> perArena =
                new java.util.LinkedHashMap<>();
        for (ArenaClient.ArenaInfo arena : arenas) {
            OwnerRevenueResponse.ArenaRevenue entry =
                    new OwnerRevenueResponse.ArenaRevenue();
            entry.setArenaId(arena.id());
            entry.setArenaName(arena.name());
            entry.setRevenue(0.0);
            entry.setPaidCount(0);
            perArena.put(arena.id(), entry);
        }
        for (Booking b : bookings) {
            if (b.getStatus() == Booking.Status.CONFIRMED
                    && b.getPaymentStatus() == Booking.PaymentStatus.PAID) {
                total += b.getTotalPrice();
                paid++;
                OwnerRevenueResponse.ArenaRevenue entry = perArena.get(b.getArenaId());
                if (entry != null) {
                    entry.setRevenue(round2(entry.getRevenue() + b.getTotalPrice()));
                    entry.setPaidCount(entry.getPaidCount() + 1);
                }
            } else if (b.getPaymentStatus() == Booking.PaymentStatus.REFUNDED
                    || b.getPaymentStatus() == Booking.PaymentStatus.PARTIALLY_REFUNDED) {
                // Informational only — see DTO javadoc. Full refund =
                // totalPrice, partial = half (policy, slice 5).
                refunded += b.getPaymentStatus() == Booking.PaymentStatus.REFUNDED
                        ? b.getTotalPrice() : b.getTotalPrice() / 2.0;
            }
        }
        response.setTotalRevenue(round2(total));
        response.setBookingCount(bookings.size());
        response.setPaidCount(paid);
        response.setRefundedAmount(round2(refunded));
        response.setPerArena(List.copyOf(perArena.values()));
        return response;
    }

    private List<ArenaClient.ArenaInfo> ownerArenas(Long ownerId, String role) {
        if (!"ARENA_OWNER".equals(role)) {
            return List.of();
        }
        List<ArenaClient.ArenaInfo> arenas = arenaClient.getMyArenas(ownerId, role);
        return arenas == null ? List.of() : arenas;
    }

    /** Default period: last 30 days ending today. One bound given:
     *  the other is 30 days away. Inverted range is a 400. */
    static LocalDate[] normaliseRange(LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now(Clock.system(ClockConfig.ZONE));
        if (from == null && to == null) {
            return new LocalDate[]{today.minusDays(30), today};
        }
        if (from == null) from = to.minusDays(30);
        if (to == null) to = from.plusDays(30);
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("from must be on or before to");
        }
        return new LocalDate[]{from, to};
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    /** Times arrive as "HH:mm" (validated by the DTO pattern); parse defensively anyway. */
    static LocalTime parseTime(String value, String field) {
        try {
            return LocalTime.parse(value);
        } catch (Exception e) {
            throw new IllegalArgumentException(field + " must be HH:mm (24-hour), got: " + value);
        }
    }

    private BookingResponse mapToResponse(Booking booking) {
        BookingResponse response = new BookingResponse();
        response.setId(booking.getId());
        response.setArenaId(booking.getArenaId());
        response.setUserId(booking.getUserId());
        response.setDate(booking.getDate());
        response.setStartTime(booking.getStartTime());
        response.setEndTime(booking.getEndTime());
        response.setStatus(booking.getStatus().name());
        response.setTotalPrice(booking.getTotalPrice());
        response.setHoldExpiresAt(booking.getHoldExpiresAt());
        // Rows created before the paymentStatus column existed have
        // NULL here — they were never paid for, so they read as UNPAID.
        response.setPaymentStatus(booking.getPaymentStatus() == null
                ? Booking.PaymentStatus.UNPAID.name()
                : booking.getPaymentStatus().name());
        return response;
    }
}
