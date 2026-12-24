package com.tomato.live.dispatch;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * G1 Concurrency Integration Tests against real PostgreSQL 16 and Redis 7 via Testcontainers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers(disabledWithoutDocker = true)
class DispatchRaceIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_live_test")
            .withUsername("postgres")
            .withPassword("postgres");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", POSTGRES::getJdbcUrl);
        registry.add("DB_USER", POSTGRES::getUsername);
        registry.add("DB_PASSWORD", POSTGRES::getPassword);
        registry.add("REDIS_URL", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("JWT_SECRET", () -> "integration-test-jwt-secret-must-be-at-least-32-bytes!");
        registry.add("PAYMENT_WEBHOOK_SECRET", () -> "whsec_integration_test_only");
        registry.add("ENABLE_EVAL_HOOKS", () -> "false");
        registry.add("app.dispatch.sweep-interval-ms", () -> "600000");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private OrderService orderService;

    @BeforeEach
    void resetTables() {
        jdbc.execute("TRUNCATE TABLE dispatch_offers, dispatch_jobs, processed_webhooks, order_status_history, orders, riders, users CASCADE");
    }

    @Test
    void doubleAssignmentRaceAllowsExactlyOneWinner() throws Exception {
        UUID orderId = createReadyOrder();
        int riderCount = 10;
        List<UUID> riderIds = new ArrayList<>();
        List<UUID> offerIds = new ArrayList<>();
        List<String> tokens = new ArrayList<>();

        for (int i = 0; i < riderCount; i++) {
            UUID riderId = createRider(2);
            riderIds.add(riderId);
            offerIds.add(createOffer(orderId, riderId, 60));
            tokens.add(jwtService.issueToken(riderId, "rider-" + i + "@test.local", Role.RIDER));
        }

        List<Integer> statuses = runSimultaneously(riderCount, i ->
                acceptOfferHttp(riderIds.get(i), offerIds.get(i), tokens.get(i)).getStatusCode().value()
        );

        long okCount = statuses.stream().filter(s -> s == HttpStatus.OK.value()).count();
        long conflictCount = statuses.stream().filter(s -> s == HttpStatus.CONFLICT.value()).count();

        assertEquals(1, okCount, "Expected exactly 1 winner, got statuses: " + statuses);
        assertEquals(9, conflictCount, "Expected exactly 9 conflicts, got statuses: " + statuses);

        UUID assignedRider = jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderId);
        assertNotNull(assignedRider);
        Integer totalLoad = jdbc.queryForObject("SELECT COALESCE(SUM(active_load), 0) FROM riders", Integer.class);
        assertEquals(1, totalLoad);
    }

    @Test
    void capacityOverflowRaceCapsActiveLoadAtTwo() throws Exception {
        UUID riderId = createRider(2);
        String token = jwtService.issueToken(riderId, "cap-rider@test.local", Role.RIDER);

        int offerCount = 5;
        List<UUID> orderIds = new ArrayList<>();
        List<UUID> offerIds = new ArrayList<>();
        for (int i = 0; i < offerCount; i++) {
            UUID orderId = createReadyOrder();
            orderIds.add(orderId);
            offerIds.add(createOffer(orderId, riderId, 60));
        }

        List<Integer> statuses = runSimultaneously(offerCount, i ->
                acceptOfferHttp(riderId, offerIds.get(i), token).getStatusCode().value()
        );

        long okCount = statuses.stream().filter(s -> s == HttpStatus.OK.value()).count();
        long conflictCount = statuses.stream().filter(s -> s == HttpStatus.CONFLICT.value()).count();

        assertEquals(2, okCount, "Expected exactly 2 accepted offers, got statuses: " + statuses);
        assertEquals(3, conflictCount, "Expected exactly 3 rejected/409 offers, got statuses: " + statuses);

        Integer activeLoad = jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, riderId);
        assertEquals(2, activeLoad);
    }

    @Test
    void lateAcceptBeforeSweeperReturnsConflict() {
        UUID orderId = createReadyOrder();
        UUID riderId = createRider(2);
        UUID expiredOfferId = createOffer(orderId, riderId, -15);
        String token = jwtService.issueToken(riderId, "late-rider@test.local", Role.RIDER);

        ResponseEntity<String> res = acceptOfferHttp(riderId, expiredOfferId, token);
        assertEquals(HttpStatus.CONFLICT, res.getStatusCode());

        Integer activeLoad = jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, riderId);
        assertEquals(0, activeLoad);
    }

    @Test
    void deliveringOneOrderReleasesCapacityForThirdOrder() {
        UUID riderId = createRider(2);
        String riderToken = jwtService.issueToken(riderId, "rel-rider@test.local", Role.RIDER);
        AuthenticatedUser riderActor = new AuthenticatedUser(riderId, "rel-rider@test.local", Role.RIDER);

        UUID order1 = createReadyOrder();
        UUID order2 = createReadyOrder();
        UUID order3 = createReadyOrder();

        UUID offer1 = createOffer(order1, riderId, 60);
        UUID offer2 = createOffer(order2, riderId, 60);
        UUID offer3 = createOffer(order3, riderId, 60);

        assertEquals(HttpStatus.OK, acceptOfferHttp(riderId, offer1, riderToken).getStatusCode());
        assertEquals(HttpStatus.OK, acceptOfferHttp(riderId, offer2, riderToken).getStatusCode());
        assertEquals(2, jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, riderId));

        // Transition order1: READY -> PICKED_UP -> DELIVERED
        orderService.updateStatus(order1, new OrderDtos.UpdateOrderStatusRequest(OrderStatus.PICKED_UP, "picked"), riderActor);
        orderService.updateStatus(order1, new OrderDtos.UpdateOrderStatusRequest(OrderStatus.DELIVERED, "delivered"), riderActor);

        assertEquals(1, jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, riderId));

        // Rider can now accept the 3rd order
        assertEquals(HttpStatus.OK, acceptOfferHttp(riderId, offer3, riderToken).getStatusCode());
        assertEquals(2, jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, riderId));
    }

    private ResponseEntity<String> acceptOfferHttp(UUID riderId, UUID offerId, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(
                "/api/riders/" + riderId + "/offers/" + offerId + "/accept",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                String.class
        );
    }

    private UUID createRider(int capacity) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, email, full_name, role, password_hash, created_at)
                VALUES (?, ?, ?, 'RIDER', 'hash', NOW())
                """,
                id, "rider-" + id + "@test.local", "Rider " + id.toString().substring(0, 8)
        );
        jdbc.update("""
                INSERT INTO riders (id, user_id, display_name, status, capacity, active_load, created_at, updated_at)
                VALUES (?, ?, ?, 'ONLINE', ?, 0, NOW(), NOW())
                """,
                id, id, "Rider " + id.toString().substring(0, 8), capacity
        );
        return id;
    }

    private UUID createReadyOrder() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (
                    id, customer_id, restaurant_id, idempotency_key, request_hash,
                    status, payment_status, delay_reason, total, currency,
                    pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, items_json, version, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?, 'READY', 'PAID', 'ON_TRACK', ?, 'INR', 12.9716, 77.5946, 12.9816, 77.6046, '[]'::jsonb, 0, NOW(), NOW())
                """,
                id,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "idem-" + id,
                "0".repeat(64),
                new BigDecimal("199.00")
        );
        return id;
    }

    private UUID createOffer(UUID orderId, UUID riderId, int expiresInSeconds) {
        UUID offerId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_km, expires_at, created_at)
                VALUES (?, ?, ?, 'OFFERED', 1.2, NOW() + make_interval(secs => ?), NOW())
                """,
                offerId, orderId, riderId, expiresInSeconds
        );
        return offerId;
    }

    private List<Integer> runSimultaneously(int count, IndexedTask task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            final int index = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                return task.run(index);
            }));
        }

        ready.await(10, TimeUnit.SECONDS);
        start.countDown();

        List<Integer> results = new ArrayList<>(count);
        for (Future<Integer> f : futures) {
            results.add(f.get(15, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        return results;
    }

    @FunctionalInterface
    private interface IndexedTask {
        int run(int index) throws Exception;
    }
}
