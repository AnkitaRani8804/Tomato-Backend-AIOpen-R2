package com.tomato.live.dispatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Separate bean so Spring's proxy enforces REQUIRES_NEW transaction propagation
 * after a rider-capacity rollback in {@link DispatchService#acceptOffer}.
 */
@Service
public class DispatchRecoveryService {

    private final JdbcTemplate jdbc;

    public DispatchRecoveryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void rejectOfferAndRequeueDispatch(UUID offerId, UUID orderId) {
        jdbc.update("""
                UPDATE dispatch_offers
                   SET status = 'REJECTED',
                       responded_at = NOW()
                 WHERE id = ?
                   AND status = 'OFFERED'
                """,
                offerId
        );

        jdbc.update("""
                INSERT INTO dispatch_jobs (id, order_id, job_type, status, attempts, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, 'DISPATCH', 'PENDING', 0, NOW(), NOW(), NOW())
                ON CONFLICT (order_id) DO UPDATE
                    SET status = 'PENDING',
                        next_attempt_at = NOW(),
                        updated_at = NOW()
                WHERE dispatch_jobs.status <> 'ASSIGNED'
                """,
                UUID.randomUUID(), orderId
        );
    }
}
