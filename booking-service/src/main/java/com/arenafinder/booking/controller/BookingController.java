package com.arenafinder.booking.controller;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.arenafinder.booking.dto.BookingDTOs.ArenaBookingSummary;
import com.arenafinder.booking.dto.BookingDTOs.BookedSlot;
import com.arenafinder.booking.dto.BookingDTOs.OwnerBookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.OwnerRevenueResponse;
import com.arenafinder.booking.dto.BookingDTOs.BookingResponse;
import com.arenafinder.booking.dto.BookingDTOs.CreateBookingRequest;
import com.arenafinder.booking.dto.PaymentDTOs.CreateOrderResponse;
import com.arenafinder.booking.dto.PaymentDTOs.PaymentResponse;
import com.arenafinder.booking.dto.PaymentDTOs.VerifyPaymentRequest;
import com.arenafinder.booking.service.BookingService;
import com.arenafinder.booking.service.PaymentService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/bookings")
@RequiredArgsConstructor
public class BookingController {

    private final BookingService bookingService;
    private final PaymentService paymentService;

    /**
     * Creates a PENDING hold. The optional Idempotency-Key header
     * makes retries safe: same key + same payload returns the
     * original booking instead of creating a duplicate; same key +
     * different payload is a 422. Clients should send a fresh UUID
     * per booking attempt and reuse it only when retrying that same
     * attempt. Omitting the header keeps the old behaviour.
     * Overlapping concurrent creates: exactly one wins, the rest
     * get a clean 409 (database row lock per arena+day).
     */
    @PostMapping
    public ResponseEntity<BookingResponse> createBooking(
            @Valid @RequestBody CreateBookingRequest request,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(bookingService.createBooking(request, userId, idempotencyKey));
    }

    @GetMapping("/{id}")
    public ResponseEntity<BookingResponse> getBookingById(
            @PathVariable Long id,
            @RequestHeader("X-User-Id") Long userId) {
        return ResponseEntity.ok(bookingService.getBookingById(id, userId));
    }

    /**
     * Availability: the CONFIRMED bookings for one arena on one day,
     * as plain {startTime, endTime} intervals. No X-User-Id is
     * required — the response contains no user data — and the AI
     * service calls this directly (service-to-service) to check a
     * slot before booking. Note: "/availability" is a literal path,
     * so it is matched before "/{id}".
     */
    @GetMapping("/availability")
    public ResponseEntity<List<BookedSlot>> getAvailability(
            @RequestParam Long arenaId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ResponseEntity.ok(bookingService.getAvailability(arenaId, date));
    }

    @GetMapping("/my")
    public ResponseEntity<List<BookingResponse>> getMyBookings(
            @RequestHeader("X-User-Id") Long userId) {
        return ResponseEntity.ok(bookingService.getMyBookings(userId));
    }

    @PutMapping("/{id}/cancel")
    public ResponseEntity<BookingResponse> cancelBooking(
            @PathVariable Long id,
            @RequestHeader("X-User-Id") Long userId) {
        return ResponseEntity.ok(bookingService.cancelBooking(id, userId));
    }

    /**
     * Creates a Razorpay order for a PENDING booking so the frontend
     * can open Checkout.js. 404 unknown booking, 403 not your
     * booking, 409 already CONFIRMED / CANCELLED / hold expired.
     * Idempotent: a booking with an open (CREATED) order gets that
     * order back instead of a second one.
     */
    @PostMapping("/{id}/payments/order")
    public ResponseEntity<CreateOrderResponse> createPaymentOrder(
            @PathVariable Long id,
            @RequestHeader("X-User-Id") Long userId) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(paymentService.createOrderForBooking(id, userId));
    }

    /**
     * The publishable Razorpay key id for Checkout.js. The key id is
     * public by design — the key SECRET never leaves the server.
     * Note: "/payments/config" is a literal path, so it is matched
     * before "/{id}" (and it has two segments, "/{id}" has one).
     */
    @GetMapping("/payments/config")
    public ResponseEntity<Map<String, String>> getPaymentConfig() {
        return ResponseEntity.ok(Map.of("keyId", paymentService.getKeyId()));
    }

    /**
     * Slice 2: Checkout.js posts the Razorpay ids + signature here.
     * The booking confirms ONLY if the HMAC verifies server-side.
     * Idempotent: replaying the same verified payment returns the
     * confirmed state instead of erroring.
     */
    @PostMapping("/{id}/payments/verify")
    public ResponseEntity<PaymentResponse> verifyPayment(
            @PathVariable Long id,
            @Valid @RequestBody VerifyPaymentRequest request,
            @RequestHeader("X-User-Id") Long userId) {
        return ResponseEntity.ok(paymentService.verifyAndConfirm(id, userId, request));
    }

    /**
     * Slice 2: Razorpay webhook (reconciliation). PUBLIC at the
     * gateway — Razorpay has no JWT; security is the
     * X-Razorpay-Signature HMAC over the raw body, verified in
     * PaymentService. 200 for every verified webhook (even ignored
     * events) so Razorpay stops retrying; 400 on a bad signature.
     */
    @PostMapping("/payments/webhook")
    public ResponseEntity<Map<String, String>> paymentWebhook(
            @RequestBody String payload,
            @RequestHeader(value = "X-Razorpay-Signature", required = false)
                    String signature) {
        String status = paymentService.handleWebhook(payload, signature);
        return ResponseEntity.ok(Map.of("status", status));
    }

    /** Slice 3: internal counts for arena-service's delete guard.
     *  Service-to-service (direct port), like /availability. */
    @GetMapping("/arena/{arenaId}")
    public ResponseEntity<ArenaBookingSummary> getArenaBookingSummary(
            @PathVariable Long arenaId) {
        return ResponseEntity.ok(bookingService.getArenaBookingSummary(arenaId));
    }

    /** Slice 4: bookings across the caller's own arenas. */
    @GetMapping("/owner")
    public ResponseEntity<List<OwnerBookingResponse>> getOwnerBookings(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(bookingService.getOwnerBookings(userId, role, from, to));
    }

    /** Slice 4: revenue summary (CONFIRMED + PAID only). */
    @GetMapping("/owner/revenue")
    public ResponseEntity<OwnerRevenueResponse> getOwnerRevenue(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(bookingService.getOwnerRevenue(userId, role, from, to));
    }
}