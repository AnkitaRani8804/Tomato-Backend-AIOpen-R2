package com.tomato.live.dispatch;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.DelayReason;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Dispatch orchestration using atomic conditional SQL UPDATEs inside @Transactional methods.
 * Zero Java synchronized blocks; all expirations and scheduling use PostgreSQL NOW().
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final int MAX_OFFERS_PER_ORDER_WAVE = 3;
    private static final double MAX_WIDENED_RADIUS_KM = 50.0;

    private final JdbcTemplate jdbc;
    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final RiderLocationStore locationStore;
    private final DispatchRecoveryService recoveryService;
    private final TransactionTemplate txTemplate;
    private final AppProperties.Dispatch dispatchProps;

    public DispatchService(
            JdbcTemplate jdbc,
            OrderRepository orderRepository,
            OrderService orderService,
            RiderLocationStore locationStore,
            DispatchRecoveryService recoveryService,
            PlatformTransactionManager txManager,
            AppProperties properties
    ) {
        this.jdbc = jdbc;
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.locationStore = locationStore;
        this.recoveryService = recoveryService;
        this.txTemplate = new TransactionTemplate(txManager);
        this.dispatchProps = properties.dispatch();
    }

    @Transactional(readOnly = true)
    public DispatchDtos.RiderOffersResponse getActiveOffersForRider(UUID riderId) {
        List<DispatchDtos.OfferSummary> offers = jdbc.query("""
                SELECT id, order_id
                  FROM dispatch_offers
                 WHERE rider_id = ?
                   AND status = 'OFFERED'
                   AND expires_at > NOW()
                 ORDER BY created_at ASC
                """,
                (rs, rowNum) -> new DispatchDtos.OfferSummary(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class)
                ),
                riderId
        );
        return new DispatchDtos.RiderOffersResponse(offers);
    }

    /**
     * Executes all THREE conditional SQL UPDATEs in a single transaction using PostgreSQL NOW():
     * 1) offer status = 'OFFERED' AND expires_at > NOW() -> 'ACCEPTED'
     * 2) order rider_id IS NULL AND status = 'READY' -> assign rider
     * 3) rider active_load < capacity -> active_load + 1
     *
     * If rider is full (#3 returns 0), rolls back and then in a REQUIRES_NEW transaction
     * marks the offer REJECTED and re-enqueues DISPATCH.
     */
    public DispatchDtos.AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId) {
        try {
            return txTemplate.execute(status -> doAcceptOfferAtomically(riderId, offerId));
        } catch (RiderAtCapacityException ex) {
            recoveryService.rejectOfferAndRequeueDispatch(offerId, ex.orderId);
            throw ApiException.conflict(
                    "RIDER_AT_CAPACITY",
                    "Rider has reached maximum active load; offer rejected and order re-queued for dispatch"
            );
        }
    }

    private DispatchDtos.AcceptOfferResponse doAcceptOfferAtomically(UUID riderId, UUID offerId) {
        // Step 1: Read order_id for offerId without taking a row lock and verify ownership.
        List<UUID> orderIds = jdbc.query(
                "SELECT order_id FROM dispatch_offers WHERE id = ? AND rider_id = ?",
                (rs, rowNum) -> rs.getObject("order_id", UUID.class),
                offerId, riderId
        );
        if (orderIds.isEmpty()) {
            throw ApiException.conflict(
                    "OFFER_EXPIRED_OR_INVALID",
                    "Offer does not exist or does not belong to this rider"
            );
        }
        UUID orderId = orderIds.getFirst();

        // Step 2: Acquire lock on orders(id) FIRST to guarantee deterministic lock ordering
        // and eliminate AB-BA deadlocks between concurrent accepts and offer superseding.
        int orderUpdated = orderRepository.assignRiderAtomically(orderId, riderId);
        if (orderUpdated == 0) {
            throw ApiException.conflict(
                    "ORDER_ALREADY_ASSIGNED",
                    "Order was already assigned or is not in READY status"
            );
        }

        // Step 3: Atomically mark this offer ACCEPTED only if OFFERED and unexpired per PostgreSQL NOW().
        List<AcceptedOfferRow> accepted = jdbc.query("""
                UPDATE dispatch_offers
                   SET status = 'ACCEPTED',
                       accepted_at = NOW(),
                       responded_at = NOW()
                 WHERE id = ?
                   AND rider_id = ?
                   AND status = 'OFFERED'
                   AND expires_at > NOW()
                RETURNING id, order_id, accepted_at
                """,
                (rs, rowNum) -> new AcceptedOfferRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("accepted_at", OffsetDateTime.class)
                ),
                offerId, riderId
        );
        if (accepted.isEmpty()) {
            throw ApiException.conflict(
                    "OFFER_EXPIRED_OR_INVALID",
                    "Offer has expired or is no longer in OFFERED status"
            );
        }
        AcceptedOfferRow offer = accepted.getFirst();

        // Step 4: Atomically increment rider active_load ONLY if active_load < capacity.
        int riderUpdated = jdbc.update("""
                UPDATE riders
                   SET active_load = active_load + 1,
                       updated_at = NOW()
                 WHERE id = ?
                   AND active_load < capacity
                """,
                riderId
        );
        if (riderUpdated == 0) {
            // Triggers rollback of Steps 2 and 3, then outer catch runs REQUIRES_NEW recovery.
            throw new RiderAtCapacityException(orderId);
        }

        // Step 5: Supersede competing OFFERED offers & mark dispatch job assigned.
        jdbc.update("""
                UPDATE dispatch_offers
                   SET status = 'SUPERSEDED',
                       responded_at = NOW()
                 WHERE order_id = ?
                   AND id <> ?
                   AND status = 'OFFERED'
                """,
                orderId, offerId
        );
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'ASSIGNED',
                       updated_at = NOW()
                 WHERE order_id = ?
                """,
                orderId
        );

        orderRepository.appendStatusHistory(orderId, OrderStatus.READY, OrderStatus.READY, riderId, "Rider assigned via offer " + offerId);
        locationStore.setActiveOrder(riderId, orderId);

        OrderDtos.OrderResponse order = orderService.getOrder(orderId);
        orderService.publishStatusEvent(order, "order.assigned");

        return new DispatchDtos.AcceptOfferResponse(offer.id(), orderId, riderId, order.status().name(), offer.acceptedAt());
    }

    /**
     * Sweeps expired offers using PostgreSQL NOW().
     */
    @Transactional
    public int expireStaleOffers() {
        return jdbc.update("""
                UPDATE dispatch_offers
                   SET status = 'EXPIRED',
                       responded_at = NOW()
                 WHERE status = 'OFFERED'
                   AND expires_at <= NOW()
                """);
    }

    /**
     * Marks stale riders OFFLINE in PostgreSQL and expires all their pending OFFERED offers.
     */
    @Transactional
    public int markRidersOfflineAndExpireOffers(List<UUID> staleRiderIds) {
        if (staleRiderIds == null || staleRiderIds.isEmpty()) {
            return 0;
        }
        int markedOffline = 0;
        for (UUID riderId : staleRiderIds) {
            markedOffline += jdbc.update("""
                    UPDATE riders
                       SET status = 'OFFLINE',
                           updated_at = NOW()
                     WHERE id = ?
                       AND status = 'ONLINE'
                    """,
                    riderId
            );
            jdbc.update("""
                    UPDATE dispatch_offers
                       SET status = 'EXPIRED',
                           responded_at = NOW()
                     WHERE rider_id = ?
                       AND status = 'OFFERED'
                    """,
                    riderId
            );
        }
        return markedOffline;
    }

    /**
     * Claims due DISPATCH jobs using FOR UPDATE SKIP LOCKED and PostgreSQL NOW().
     * When 0 riders are found after >= 3 attempts, sets orders.delay_reason = 'NO_RIDER_AVAILABLE'
     * and keeps retrying with a widening search radius.
     */
    @Transactional
    public int processDueJobs(int batchSize) {
        List<DispatchJobRow> jobs = jdbc.query("""
                SELECT j.id, j.order_id, j.attempts, o.pickup_lat, o.pickup_lng
                  FROM dispatch_jobs j
                  JOIN orders o ON o.id = j.order_id
                 WHERE j.status = 'PENDING'
                   AND j.next_attempt_at <= NOW()
                   AND o.rider_id IS NULL
                   AND o.status = 'READY'
                 ORDER BY j.next_attempt_at ASC
                 LIMIT ?
                   FOR UPDATE OF j SKIP LOCKED
                """,
                (rs, rowNum) -> new DispatchJobRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getInt("attempts"),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng")
                ),
                batchSize
        );

        int createdOffers = 0;
        int offerTtl = Math.max(10, dispatchProps.offerTtlSeconds());
        double baseRadiusKm = Math.max(1.0, dispatchProps.maxRadiusKm());

        for (DispatchJobRow job : jobs) {
            double widenedRadiusKm = Math.min(MAX_WIDENED_RADIUS_KM, baseRadiusKm * (1.0 + 0.5 * job.attempts()));
            List<RiderLocationStore.NearbyRider> nearby = locationStore.findNearbyRiders(
                    job.pickupLat(), job.pickupLng(), widenedRadiusKm, MAX_OFFERS_PER_ORDER_WAVE * 2
            );

            int offersForJob = 0;
            for (RiderLocationStore.NearbyRider candidate : nearby) {
                if (offersForJob >= MAX_OFFERS_PER_ORDER_WAVE) {
                    break;
                }
                int inserted = jdbc.update("""
                        INSERT INTO dispatch_offers (
                            id, order_id, rider_id, status, distance_km, expires_at, created_at
                        )
                        SELECT ?, ?, r.id, 'OFFERED', ?, NOW() + make_interval(secs => ?), NOW()
                          FROM riders r
                         WHERE r.id = ?
                           AND r.status = 'ONLINE'
                           AND r.active_load < r.capacity
                        ON CONFLICT DO NOTHING
                        """,
                        UUID.randomUUID(),
                        job.orderId(),
                        candidate.distanceKm(),
                        offerTtl,
                        candidate.riderId()
                );
                offersForJob += inserted;
            }
            createdOffers += offersForJob;

            int newAttempts = job.attempts() + 1;
            if (offersForJob == 0 && newAttempts >= 3) {
                orderRepository.setDelayReason(job.orderId(), DelayReason.NO_RIDER_AVAILABLE);
                log.info("Order {} marked NO_RIDER_AVAILABLE after {} attempts (radius={}km)",
                        job.orderId(), newAttempts, widenedRadiusKm);
            }

            int backoffSeconds = offersForJob == 0
                    ? Math.min(30, 5 * newAttempts)
                    : Math.min(60, offerTtl + (job.attempts() * 5));

            jdbc.update("""
                    UPDATE dispatch_jobs
                       SET attempts = ?,
                           next_attempt_at = NOW() + make_interval(secs => ?),
                           updated_at = NOW()
                     WHERE id = ?
                    """,
                    newAttempts, backoffSeconds, job.id()
            );
        }
        return createdOffers;
    }

    private record AcceptedOfferRow(UUID id, UUID orderId, OffsetDateTime acceptedAt) {}

    private record DispatchJobRow(UUID id, UUID orderId, int attempts, double pickupLat, double pickupLng) {}

    private static final class RiderAtCapacityException extends RuntimeException {
        private final UUID orderId;

        private RiderAtCapacityException(UUID orderId) {
            super("Rider active_load reached capacity");
            this.orderId = orderId;
        }
    }
}
