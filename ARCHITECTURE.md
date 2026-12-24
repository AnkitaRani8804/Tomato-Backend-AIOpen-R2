# Tomato Live — Architecture & Engineering Trade-offs

## 1. System Architecture

```mermaid
flowchart LR
    Clients["Customers / Restaurants / Riders"] --> API["Tomato Live (Spring Boot 3.4, Java 21 VT)"]
    API --> RL["RateLimitFilter (Redis Lua)"]
    RL --> SEC["JWT SecurityFilterChain"]
    SEC --> PG[("PostgreSQL 16\n(Hikari max=10)")]
    SEC --> REDIS[("Redis 7\n(GEO, ZSET, Pub/Sub, Throttle)")]
    API --> SCHED["DispatchScheduler\n(SKIP LOCKED + 60s Offline Sweeper)"]
    SCHED --> PG
    SCHED --> REDIS
    REDIS -->|"Pub/Sub"| SSE["GET /api/orders/{id}/track\n(SseEmitter + 15s heartbeat)"]
    SSE --> Clients
    API --> LLM["OpenAI-Compatible LLM\n(Tool-Calling + DB Fallback)"]
```

## 2. PostgreSQL Data Model

All authoritative state, expirations, and scheduling rely on **PostgreSQL `NOW()`** — never JVM `Instant.now()`.

| Table | Responsibility | Key Constraints / Indexes |
| :--- | :--- | :--- |
| `users` | Auth principals (`CUSTOMER`, `RIDER`, `RESTAURANT`, `ADMIN`) | `UNIQUE(email)` |
| `riders` | Rider status (`ONLINE`/`OFFLINE`) and load (`capacity`, `active_load`) | `CHECK (active_load >= 0 AND active_load <= capacity)` |
| `orders` | Order lifecycle (`PLACED` → `ACCEPTED` → `READY` → `PICKED_UP` → `DELIVERED` / `CANCELLED`), separate `payment_status`, `delay_reason`, `total NUMERIC(12,2)` | `UNIQUE(idempotency_key)`, stores `request_hash` (`CHAR(64)`) for `422` replay mismatch checks |
| `order_status_history` | Append-only audit trail for timeline tool and `DelayClassifier` | `INDEX(order_id, created_at)` |
| `processed_webhooks` | Payment webhook idempotency ledger | `PRIMARY KEY (event_id)` |
| `dispatch_jobs` | Durable `DISPATCH` queue enqueued **only** on `ACCEPTED → READY` | `UNIQUE(order_id)`, partial index `(status, next_attempt_at) WHERE status = 'PENDING'` |
| `dispatch_offers` | Time-bounded offers (`OFFERED`, `ACCEPTED`, `REJECTED`, `EXPIRED`, `SUPERSEDED`) | Partial unique index `uq_dispatch_offer_offered_pair ON (order_id, rider_id) WHERE status = 'OFFERED'`, index `(expires_at) WHERE status = 'OFFERED'` |

## 3. Redis Key Schema

High-frequency 5-second rider GPS pings **never** touch PostgreSQL.

| Key Pattern | Type | TTL | Purpose |
| :--- | :--- | :--- | :--- |
| `riders:geo` | GEO (ZSET) | Managed by 60s sweeper | Live rider coordinates for widening-radius dispatch queries |
| `riders:lastseen` | ZSET | Managed by 60s sweeper | Score = last-seen Unix epoch (`DbClock.now()`), used to evict riders idle > 60s |
| `rider:loc:{riderId}` | Hash | 120s | Latest `lat`, `lng`, `heading`, `speedMps` for SSE snapshots & support tool |
| `rider:active_order:{riderId}` | String | 2h | Fast lookup so 5s GPS pings publish to SSE without querying PostgreSQL |
| `orders:track:{orderId}` | Pub/Sub channel | N/A | Real-time status & throttled rider location events for SSE subscribers |
| `orders:loc_throttle:{orderId}` | String (`SET NX PX`) | 5s | Throttles `rider.location` SSE broadcasts to at most 1 per 5s per order |
| `ratelimit:{bucket}:{key}` | String (Lua `INCR` + `EXPIRE`) | 60s | Per-user/IP/rider rate limit counters (`600/min` API, `30/min` support, `60/min` rider location) |

## 4. Key Walkthrough Decisions & Trade-offs

### 4.1 Preventing Double Assignment & Capacity Overflow
- Zero Java `synchronized` blocks (which break across multiple instances and block threads).
- Accepting an offer executes **3 atomic conditional SQL `UPDATE`s** inside a single `@Transactional` block:
  1. `UPDATE dispatch_offers SET status = 'ACCEPTED' ... WHERE id = ? AND rider_id = ? AND status = 'OFFERED' AND expires_at > NOW()`
  2. `UPDATE orders SET rider_id = ? ... WHERE id = ? AND rider_id IS NULL AND status = 'READY'`
  3. `UPDATE riders SET active_load = active_load + 1 ... WHERE id = ? AND active_load < capacity`
- Database row locks guarantee at most 1 winner per order and prevent `active_load > capacity`. A partial unique index (`uq_dispatch_offer_offered_pair`) plus table `CHECK (active_load <= capacity)` enforce invariants even at the storage layer.
- If step #3 fails (rider is full), the transaction rolls back steps #1 and #2, and a separate `REQUIRES_NEW` transaction (`DispatchRecoveryService`) marks the offer `REJECTED` and re-enqueues `DISPATCH`.

### 4.2 Handling Late Accepts After the 30s Timeout
- Even if the background expiration sweeper has not run yet, step #1 requires `expires_at > NOW()` evaluated inside **PostgreSQL** (single authoritative clock).
- Late accepts atomically update `0` rows and return `409 Conflict` with no clock-skew risk between app instances.

### 4.3 Scaling 5-Second Location Writes
- 100 riders pinging every 5s generates 20 writes/sec (and far more at production scale). Writing these to PostgreSQL on a 0.1 CPU / 512MB instance would saturate WAL, autovacuum, and the Hikari pool (`max-pool-size=10`).
- Storing GPS exclusively in Redis (`riders:geo` + `riders:lastseen` + `rider:loc:{id}`) keeps PostgreSQL strictly for transactional state while Redis handles sub-millisecond GEO radius queries and Pub/Sub fan-out.
- A 60-second offline sweeper evicts stale riders from `riders:geo`, marks them `OFFLINE`, and expires their pending `OFFERED` offers.

### 4.4 Why PostgreSQL `FOR UPDATE SKIP LOCKED` Over Kafka / Redis Streams
- Enqueuing the `DISPATCH` job inside the **same DB transaction** as `ACCEPTED → READY` guarantees zero lost jobs and zero dual-write inconsistency without needing a separate outbox relay or broker on 512MB RAM.
- Workers claim due jobs safely with `SELECT ... FOR UPDATE SKIP LOCKED`, making retries resilient to process restarts while keeping operational complexity minimal.
- **Trade-off:** Throughput is bounded by PostgreSQL write capacity; at much higher scale (tens of thousands of orders/min), we would migrate job dispatch to Kafka/SQS fed by a transactional outbox.

### 4.5 ETA Heuristic Trade-offs
- `EtaCalculator` computes Haversine great-circle distance at **20 km/h** urban average speed:
  - Before `PICKED_UP`: `distance(rider → restaurant) + distance(restaurant → customer) + 5 min buffer`
  - After `PICKED_UP`: `distance(rider → customer)`
- **Trade-off:** Zero external API latency/cost and predictable behavior in evaluation sandboxes, but does not account for one-way streets, traffic congestion, or elevation. Production would integrate a road-routing engine (e.g., OSRM/Google Routes) with cached traffic multipliers.
