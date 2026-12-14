package com.arenafinder.booking.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.arenafinder.booking.model.Payment;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long> {

    /** All payment attempts for one booking, oldest first (insertion order). */
    List<Payment> findByBookingId(Long bookingId);

    /** Lookup by the Razorpay order id — the webhook path (slice 2). */
    Optional<Payment> findByRazorpayOrderId(String razorpayOrderId);

    /** Lookup by the Razorpay payment id — webhook idempotency (slice 2). */
    Optional<Payment> findByRazorpayPaymentId(String razorpayPaymentId);
}
