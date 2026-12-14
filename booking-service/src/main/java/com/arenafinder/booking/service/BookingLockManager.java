package com.arenafinder.booking.service;

import java.util.Collection;
import java.util.TreeSet;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.arenafinder.booking.model.BookingLock;
import com.arenafinder.booking.repository.BookingLockRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Two-phase named locking on top of {@link BookingLock} rows.
 *
 * Phase 1 — ensureLocks(): create the lock rows if they do not exist
 * yet, each in its own short REQUIRES_NEW transaction, BEFORE the
 * booking transaction starts. Doing it before (not inside) matters:
 * a nested transaction would need a second connection from the pool
 * while the outer one holds the first, and enough concurrent
 * creators could exhaust the pool and deadlock. Concurrent
 * first-creation is safe because lockKey is unique — the loser gets
 * a constraint violation, which simply means "the row exists now".
 *
 * Phase 2 — acquireLocks(): inside the booking transaction, take
 * SELECT ... FOR UPDATE on each row. Keys are always taken in
 * sorted order, so two requests needing the same pair of locks can
 * never deadlock each other (classic lock-ordering).
 *
 * Why not SERIALIZABLE (the old approach)? It made PostgreSQL abort
 * the second writer with a serialization failure that surfaced as a
 * 500. A row lock makes the second writer wait a few milliseconds,
 * then re-run the overlap check against committed data and return a
 * clean 409. It also only serialises the same arena+day — bookings
 * for different arenas or days still run fully in parallel.
 */
@Component
@Slf4j
public class BookingLockManager {

    private final BookingLockRepository lockRepository;
    private final TransactionTemplate requiresNew;

    public BookingLockManager(BookingLockRepository lockRepository,
                              PlatformTransactionManager transactionManager) {
        this.lockRepository = lockRepository;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Creates any missing lock rows. Call before starting the booking transaction. */
    public void ensureLocks(Collection<String> lockKeys) {
        for (String key : new TreeSet<>(lockKeys)) {
            if (lockRepository.findByLockKey(key).isPresent()) {
                continue;
            }
            try {
                requiresNew.executeWithoutResult(status ->
                        lockRepository.saveAndFlush(
                                BookingLock.builder().lockKey(key).build()));
            } catch (DataIntegrityViolationException e) {
                // Another request created this lock row first — that
                // is exactly the outcome we wanted.
                log.debug("Lock row {} already created concurrently", key);
            }
        }
    }

    /**
     * Locks the rows (sorted order) for the rest of the caller's
     * transaction. Call inside the booking transaction, before the
     * overlap / idempotency re-checks.
     */
    public void acquireLocks(Collection<String> lockKeys) {
        for (String key : new TreeSet<>(lockKeys)) {
            lockRepository.findByLockKeyForUpdate(key)
                    .orElseThrow(() -> new IllegalStateException(
                            "Lock row missing for key " + key
                                    + " — ensureLocks must run first"));
        }
    }
}
