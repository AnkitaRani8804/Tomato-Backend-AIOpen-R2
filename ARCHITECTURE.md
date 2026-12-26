# Tomato Live — Architecture & Engineering Design

Deep technical reference grounded strictly in the implemented `com.tomato.live` codebase. For quick start, environment variables, and API walkthroughs, see [`README.md`](README.md).

---

## 1. High-Level System Architecture

```mermaid
flowchart LR
    Client["Customers / Restaurants / Riders\n& scripts/simulator.py"] -->|"HTTPS"| Render["Render Docker Web Service\n(Spring Boot 3.4.3, Java 21 VT)\nSingapore"]

    subgraph RenderApp["Inside Tomato Live Container (512MB / 0.1 CPU)"]
        Filter["JwtAuthenticationFilter\n+ RateLimitFilter (Redis Lua)"]
        Ctrl["REST & SSE Controllers"]
        Svc["Domain Services\n(Orders, Dispatch, Payments, Support)"]
        Sched["DispatchScheduler\n(5s Dispatch + 60s Offline Sweeper)"]
    end

    Render --> Filter --> Ctrl --> Svc
    Sched --> Svc

    Svc -->|"JDBC (Hikari max=10, SSL)"| Neon[("Neon.tech PostgreSQL 16\nAWS Singapore\nFlyway + State + SKIP LOCKED")]
    Svc -->|"GEO / ZSET / Hash / Lua"| Redis[("Render Key Value Redis 7\nSingapore")]
    Svc -->|"Pub/Sub"| Redis
    Redis -->|"MessageListener"| SSE["GET /api/orders/{id}/track\n(SseEmitter + 15s heartbeat)"]
    SSE -->|"text/event-stream"| Client
    Svc -->|"Optional Tool-Calling"| LLM["OpenAI-Compatible LLM\n(DB Fallback if unset)"]
    PGW["Payment Provider Webhook"] -->|"POST /api/payments/webhook\nX-Signature HMAC-SHA256"| Ctrl
```

---

## 2. Component & Package Breakdown

Modular monolith under `com.tomato.live`:

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `auth` | `SecurityConfig`, `JwtService`, `JwtAuthenticationFilter`, `AuthController`, `SeedUsersRunner`, `Role`, `AuthenticatedUser` | Stateless HS256 JWT issuance/verification (using `DbClock`), BCrypt `/api/auth/register` & `/api/auth/login`, permissive CORS, JSON 401/403 handlers, idempotent demo account seeding |
| `orders` | `OrderController`, `OrderService`, `OrderRepository`, `OrderDtos`, `OrderStatus`, `PaymentStatus`, `DelayReason` | `Idempotency-Key` SHA-256 hashing (`422` on mismatch), strict lifecycle transitions, payment gate (`PLACED → ACCEPTED`), transactional `DISPATCH` enqueue on `ACCEPTED → READY`, rider `active_load` decrement on `DELIVERED` / pre-pickup `CANCELLED` |
| `payments` | `PaymentWebhookController`, `PaymentWebhookService`, `WebhookSignatureVerifier` | Raw `@RequestBody String` HMAC-SHA256 verification (`X-Signature: t=<unix>,v1=<hex>`, constant-time compare, 5-minute tolerance against PostgreSQL `NOW()`), `processed_webhooks` dedupe, `BigDecimal.compareTo() == 0` check |
| `riders` | `RiderController`, `RiderLocationStore` | Redis-only 5s GPS pings (`riders:geo`, `riders:lastseen`, `rider:loc:{id}`), pipelined batch seeding (`seedLocationsBatch`), stale-rider eviction, `/offers` and `/accept` routing |
| `dispatch` | `DispatchService`, `DispatchRecoveryService`, `DispatchScheduler`, `DispatchDtos` | Deadlock-free atomic conditional SQL `UPDATE`s, `REQUIRES_NEW` capacity recovery, `FOR UPDATE SKIP LOCKED` job worker, widening radius + `NO_RIDER_AVAILABLE` after 3 attempts, 60s offline sweeper |
| `tracking` | `OrderTrackingController`, `OrderEventPublisher`, `EtaCalculator`, `RedisTrackingConfig` | SSE stream with ownership check, Haversine ETA (20 km/h + 5m buffer pre-pickup), 15s heartbeat, 5s per-order Redis `SET NX PX` location broadcast throttle, listener cleanup |
| `support` | `SupportController`, `SupportService`, `DelayClassifier` | OpenAI-compatible tool-calling loop (`get_order_status`, `get_order_timeline`, `get_rider_info`), deterministic `DelayClassifier`, grounded DB fallback |
| `eval` | `EvalActorController` | `ENABLE_EVAL_HOOKS`-gated (`404` when false) batch actor provisioning with single startup BCrypt hash, single DB clock fetch, `jdbc.batchUpdate()`, and pipelined Redis GEO seeding (`@Max(500)`) |
| `common` | `HealthController`, `GlobalExceptionHandler`, `ApiException`, `ApiErrorResponse`, `DbClock`, `RateLimitFilter`, `AppProperties`, `OpenApiConfig` | Trivial `GET /health`, uniform error envelope, authoritative PostgreSQL `SELECT NOW()` clock, atomic Redis Lua rate limiter (fail-open), OpenAPI config (`/docs`) |

---

## 3. Database Schema & Migrations

Flyway migration: [`src/main/resources/db/migration/V1__init_schema.sql`](src/main/resources/db/migration/V1__init_schema.sql).
JPA is configured with `ddl-auto: validate` and `open-in-view: false`; repositories execute explicit parameterized SQL via `JdbcTemplate`.

```mermaid
erDiagram
    users ||--o| riders : "user_id (unique)"
    riders ||--o{ orders : "rider_id"
    orders ||--o{ order_status_history : "order_id"
    orders ||--o{ processed_webhooks : "order_id (nullable)"
    orders ||--o| dispatch_jobs : "order_id (unique)"
    orders ||--o{ dispatch_offers : "order_id"
    riders ||--o{ dispatch_offers : "rider_id"

    users {
        uuid id PK
        varchar email UK
        varchar full_name
        varchar role "CUSTOMER|RIDER|RESTAURANT|ADMIN"
        varchar password_hash
        timestamptz created_at
    }
    riders {
        uuid id PK
        uuid user_id UK
        varchar display_name
        varchar status "OFFLINE|ONLINE"
        int capacity "CHECK >= 1"
        int active_load "CHECK 0..capacity"
        timestamptz updated_at
    }
    orders {
        uuid id PK
        uuid customer_id
        uuid restaurant_id
        uuid rider_id FK
        varchar idempotency_key UK
        char request_hash "SHA-256 hex"
        varchar status "PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED"
        varchar payment_status "PENDING|PAID"
        varchar delay_reason "ON_TRACK|PAYMENT_PENDING|RESTAURANT_SLOW|NO_RIDER_AVAILABLE|RIDER_SLOW"
        numeric total "NUMERIC(12,2)"
        double pickup_lat
        double pickup_lng
        double dropoff_lat
        double dropoff_lng
        bigint version
    }
    order_status_history {
        bigserial id PK
        uuid order_id FK
        varchar from_status
        varchar to_status
        uuid changed_by
        text note
        timestamptz created_at
    }
    processed_webhooks {
        varchar event_id PK
        varchar event_type
        uuid order_id FK
        jsonb payload_json
        timestamptz processed_at
    }
    dispatch_jobs {
        uuid id PK
        uuid order_id UK
        varchar job_type "DISPATCH"
        varchar status "PENDING|ASSIGNED|CANCELLED"
        int attempts
        timestamptz next_attempt_at
    }
    dispatch_offers {
        uuid id PK
        uuid order_id FK
        uuid rider_id FK
        varchar status "OFFERED|ACCEPTED|REJECTED|EXPIRED|SUPERSEDED"
        double distance_km
        timestamptz expires_at
        timestamptz accepted_at
        timestamptz responded_at
    }
```

### Notable Indexes & Storage-Level Invariants
- `riders`: `idx_riders_status_load (status, active_load, capacity)` and `CHECK (active_load >= 0 AND active_load <= capacity)`.
- `orders`: `UNIQUE (idempotency_key)`, `idx_orders_customer (customer_id, created_at DESC)`, `idx_orders_status`, `idx_orders_payment_status`, partial `idx_orders_rider WHERE rider_id IS NOT NULL`.
- `dispatch_jobs`: `UNIQUE (order_id)`, partial `idx_dispatch_jobs_due (status, next_attempt_at) WHERE status = 'PENDING'`.
- `dispatch_offers`: partial unique `uq_dispatch_offer_offered_pair (order_id, rider_id) WHERE status = 'OFFERED'`, partial `idx_dispatch_offers_rider_offered (rider_id, expires_at) WHERE status = 'OFFERED'`, `idx_dispatch_offers_expiring (expires_at) WHERE status = 'OFFERED'`.

### Redis Key Schema
| Key Pattern | Type | TTL | Purpose |
| :--- | :--- | :--- | :--- |
| `riders:geo` | GEO (ZSET) | Evicted by 60s sweeper | Live rider coordinates for widening-radius dispatch |
| `riders:lastseen` | ZSET | Evicted by 60s sweeper | Score = Unix epoch from PostgreSQL `NOW()` |
| `rider:loc:{riderId}` | Hash | `120s` | Latest `lat`, `lng`, `heading`, `speedMps`, `lastSeenEpoch` |
| `rider:active_order:{riderId}` | String | `2h` | Routes 5s GPS pings to SSE without querying PostgreSQL |
| `orders:track:{orderId}` | Pub/Sub | N/A | Real-time status & rider location events |
| `orders:loc_throttle:{orderId}` | String (`SET NX PX`) | `5s` | Throttles `rider.location` broadcasts per order |
| `ratelimit:{bucket}:{key}` | String (Lua `INCR` + `EXPIRE`) | `60s` | Rate limits (`600/min` API, `30/min` support, `60/min` rider loc) |

---

## 4. Core Workflows

### 4.1 Order Lifecycle & State Machine Transitions
```mermaid
sequenceDiagram
    participant C as Customer
    participant P as Payment Webhook
    participant R as Restaurant
    participant D as Rider
    participant DB as PostgreSQL

    C->>DB: POST /api/orders (Idempotency-Key) -> PLACED / PENDING
    P->>DB: POST /api/payments/webhook (HMAC) -> payment_status = PAID
    R->>DB: POST /api/orders/{id}/status -> ACCEPTED (requires PAID)
    R->>DB: POST /api/orders/{id}/status -> READY (+ enqueue DISPATCH job in same TX)
    D->>DB: POST /api/riders/{id}/offers/{offerId}/accept (assign rider, active_load + 1)
    D->>DB: POST /api/orders/{id}/status -> PICKED_UP
    D->>DB: POST /api/orders/{id}/status -> DELIVERED (active_load - 1 in same TX)
```
Pre-pickup cancellation (`PLACED`, `ACCEPTED`, `READY` → `CANCELLED`) cancels pending dispatch jobs/offers and decrements `riders.active_load` if already assigned. Cancellation from `PICKED_UP` is rejected with `409 Conflict`.

### 4.2 Payment Webhook Verification (HMAC-SHA256 + Idempotency)
```mermaid
sequenceDiagram
    participant PW as Payment Provider
    participant API as PaymentWebhookController
    participant V as WebhookSignatureVerifier
    participant DB as PostgreSQL

    PW->>API: POST /api/payments/webhook (rawBody + X-Signature)
    API->>V: verify(rawBody, X-Signature)
    V->>DB: SELECT NOW() (check 5-min timestamp tolerance)
    V->>V: Constant-time HMAC-SHA256(secret, "<t>.<rawBody>")
    API->>DB: INSERT INTO processed_webhooks ON CONFLICT DO NOTHING
    alt Duplicate event.id
        DB-->>API: 0 rows
        API-->>PW: 200 OK (no side effects)
    else First delivery
        API->>DB: SELECT order.total & verify BigDecimal.compareTo() == 0
        API->>DB: UPDATE orders SET payment_status='PAID' (no dispatch yet)
        API-->>PW: 200 OK
    end
```

### 4.3 Deadlock-Free Rider Dispatch & Concurrency Control
```mermaid
sequenceDiagram
    participant R1 as Rider 1
    participant R2 as Rider 2
    participant Svc as DispatchService
    participant DB as PostgreSQL
    participant Rec as DispatchRecoveryService

    par Concurrent accept on same order
        R1->>Svc: acceptOffer(R1, O1)
        R2->>Svc: acceptOffer(R2, O2)
    end
    Svc->>DB: 1. SELECT order_id FROM dispatch_offers (no lock)
    Svc->>DB: 2. UPDATE orders SET rider_id=? WHERE id=? AND rider_id IS NULL AND status='READY'
    Note over DB: Deterministic lock order: orders(id) FIRST eliminates AB-BA deadlocks
    DB-->>R1: 1 row (winner)
    DB-->>R2: 0 rows -> 409 ORDER_ALREADY_ASSIGNED
    Svc->>DB: 3. UPDATE dispatch_offers SET status='ACCEPTED' WHERE id=? AND status='OFFERED' AND expires_at > NOW()
    Svc->>DB: 4. UPDATE riders SET active_load = active_load + 1 WHERE id=? AND active_load < capacity
    alt Rider at capacity (0 rows)
        Svc->>DB: Rollback Steps 2 & 3
        Svc->>Rec: REQUIRES_NEW: mark offer REJECTED + re-enqueue DISPATCH
        Svc-->>R1: 409 RIDER_AT_CAPACITY
    else Success
        Svc->>DB: 5. Supersede competing OFFERED offers + mark job ASSIGNED
        Svc-->>R1: 200 OK
    end
```

### 4.4 Real-Time Updates (SSE) & Redis Geospatial Tracking
```mermaid
sequenceDiagram
    participant Rider
    participant Loc as RiderController
    participant Redis
    participant Pub as OrderEventPublisher
    participant SSE as OrderTrackingController
    participant Sub as Tracking Client

    Sub->>SSE: GET /api/orders/{id}/track (Bearer JWT)
    SSE->>SSE: Verify ownership (customer / restaurant / assigned rider / ADMIN)
    SSE->>Redis: Subscribe orders:track:{orderId} + GET rider:loc:{riderId}
    SSE-->>Sub: event: snapshot (status, riderLocation, eta_minutes)
    loop Every 5 seconds
        Rider->>Loc: POST /api/riders/{id}/location
        Loc->>Redis: GEOADD riders:geo + ZADD riders:lastseen + HSET rider:loc:{id}
        Loc->>Pub: publish("rider.location")
        Pub->>Redis: SET orders:loc_throttle:{orderId} 1 NX PX 5000
        opt Throttle acquired
            Pub->>Redis: PUBLISH orders:track:{orderId}
            Redis-->>SSE: Message
            SSE-->>Sub: event: update
        end
    end
    loop Every 15 seconds
        SSE-->>Sub: : heartbeat
    end
```

---

## 5. Security & Reliability Design

### RBAC Matrix
| Endpoint | Allowed Roles / Auth |
| :--- | :--- |
| `GET /health`, `GET /docs`, `GET /v3/api-docs/**` | Public |
| `POST /api/auth/register`, `POST /api/auth/login` | Public |
| `POST /api/payments/webhook` | HMAC-SHA256 `X-Signature` header |
| `POST /api/eval/actors` | Gated solely by `ENABLE_EVAL_HOOKS=true` (`404` when false) |
| `POST /api/orders`, `GET /api/orders/{id}`, `POST /api/support/ask` | Any authenticated JWT |
| `POST /api/orders/{id}/status` → `ACCEPTED` / `READY` | `RESTAURANT`, `ADMIN` (`ACCEPTED` requires `payment_status = PAID`) |
| `POST /api/orders/{id}/status` → `PICKED_UP` / `DELIVERED` | Assigned `RIDER`, `ADMIN` |
| `POST /api/orders/{id}/status` → `CANCELLED` | Owning `CUSTOMER`, `RESTAURANT`, `ADMIN` |
| `GET /api/orders/{id}/track` | Owning `CUSTOMER`, `RESTAURANT`, assigned `RIDER`, `ADMIN` |
| `POST /api/riders/{id}/location`, `/offers`, `/accept` | Authenticated JWT |

### Error Envelope Contract
All errors—including Spring Security `401`/`403` and `RateLimitFilter` `429`—return:
```json
{
  "code": "ORDER_ALREADY_ASSIGNED",
  "message": "Order was already assigned or is not in READY status",
  "details": [],
  "timestamp": "2026-12-26T00:00:00Z",
  "path": "/api/riders/.../offers/.../accept"
}
```

### Rate Limiting & Graceful Fallbacks
- **Atomic Redis Lua Script (`RateLimitFilter`):** `INCR` + `EXPIRE` on first hit + `TTL` for exact `Retry-After`.
  - General APIs: `600 req/min` (keyed by `userId` or client IP)
  - `/api/support/ask`: `30 req/min`
  - `/api/riders/*/location`: `60 req/min` per rider (5s pings never throttle)
  - Exempt: `/health`, `/docs/**`, `/swagger-ui/**`, `/v3/api-docs/**`, `/api/eval/actors`, `/api/payments/webhook`
- **Redis Outage Fail-Open:** If Redis throws during rate limiting, the filter logs a warning and allows the request through.
- **AI Support Fallback:** If `LLM_BASE_URL`, `LLM_API_KEY`, or `LLM_MODEL` is unset (or the LLM call fails), `SupportService` executes all three read-only DB/Redis tools directly and returns a grounded deterministic answer with `order_status`, `delay_reason`, and `tools_used`.
- **ETA Heuristic Trade-off:** `EtaCalculator` uses Haversine distance at **20 km/h** (+ 5m buffer before `PICKED_UP`). Zero external routing API latency/cost, traded off against road geometry and live traffic.

---

## 6. Deployment & Operational Topology

- **Singapore Co-location:** Render Docker Web Service, Render Key Value (Redis 7), and Neon.tech PostgreSQL 16 are all hosted in **Singapore** (AWS `ap-southeast-1`) to minimize app-to-DB and app-to-Redis round-trip latency during dispatch bursts.
- **Direct Non-Pooled JDBC:** `DB_URL` connects directly to Neon over SSL (`sslmode=require`) rather than PgBouncer transaction pooling, ensuring full **Flyway** migration and `FOR UPDATE SKIP LOCKED` compatibility.
- **Memory Tuning (512MB / 0.1 CPU):** `Dockerfile` sets `JAVA_TOOL_OPTIONS="-Xms128m -Xmx280m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1"`, paired with virtual threads and Hikari `maximum-pool-size: 10`.
- **Reverse Proxy Headers:** `server.forward-headers-strategy: framework` ensures Swagger UI `/docs` generates `https://` URLs behind Render's TLS terminator.
- **Health Probe & Keep-Alive:** Render probes `GET /health` (static `{"status":"ok"}`, zero DB/Redis calls). SSE streams emit `: heartbeat` comments every 15s to prevent idle proxy drops.
