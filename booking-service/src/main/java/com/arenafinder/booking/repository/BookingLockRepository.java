package com.arenafinder.booking.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.arenafinder.booking.model.BookingLock;

import jakarta.persistence.LockModeType;

@Repository
public interface BookingLockRepository extends JpaRepository<BookingLock, Long> {

    Optional<BookingLock> findByLockKey(String lockKey);

    /**
     * SELECT ... FOR UPDATE: blocks until any other transaction
     * holding this lock row commits or rolls back. This is the
     * database-level mutex that serialises booking creation for one
     * arena+day (or one idempotency key) across threads AND service
     * instances — an in-JVM synchronized block could not do the
     * second part. Must be called inside a transaction; the lock is
     * released automatically at commit/rollback.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT l FROM BookingLock l WHERE l.lockKey = :lockKey")
    Optional<BookingLock> findByLockKeyForUpdate(@Param("lockKey") String lockKey);
}
