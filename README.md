# Tomato Live

Real-time food delivery order dispatch and live tracking backend built with **Java 21 + Spring Boot 3.4.3**, engineered for low-memory cloud execution (**Render 512MB RAM / 0.1 CPU**).

## Key Capabilities

- **Stateless JWT Auth & RBAC** — BCrypt registration/login (`POST /api/auth/register`, `POST /api/auth/login`), HS256 JWT tokens, and role-based transitions (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`).
- **Strict Order State Machine & Idempotency** — `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` (plus `CANCELLED` before `PICKED_UP`), separate `payment_status` (`PENDING` / `PAID`), SHA-256 request hashing for `Idempotency-Key` (`422` on body mismatch).
- **Signed Payment Webhooks** — Raw-body HMAC-SHA256 verification (`X-Signature: t=<unix>,v1=<hex>`) with 5-minute replay tolerance against PostgreSQL `NOW()`, `processed_webhooks` deduplication, and `BigDecimal.compareTo()` amount check.
- **Deadlock-Free Atomic Dispatch** — Deterministic lock ordering (`orders` → `dispatch_offers` → `riders`), PostgreSQL `FOR UPDATE SKIP LOCKED`, `REQUIRES_NEW` capacity recovery, widening-radius retry, and `60s` offline rider sweeper.
- **Redis-Only Live GPS & Rate Limiting** — 5-second rider pings stored exclusively in Redis (`riders:geo`, `riders:lastseen`, `rider:loc:{id}`) — zero hot-path PostgreSQL writes. Atomic Lua sliding/fixed-window rate limiting (`429` + `Retry-After`, fail-open).
- **Live SSE Tracking & ETA** — `GET /api/orders/{id}/track` streams status updates, initial snapshot, Haversine ETA (20 km/h), 15-second heartbeats, and 5-second per-order location broadcast throttling via Redis Pub/Sub.
- **AI Support Assistant** — `POST /api/support/ask` with OpenAI-compatible tool-calling (`get_order_status`, `get_order_timeline`, `get_rider_info`), deterministic `DelayClassifier`, and grounded DB fallback when `LLM_API_KEY` is unset.

---

## Live Deployment Links

| Resource | URL |
| :--- | :--- |
| **Live Base URL** | https://tomato-backend-aiopen-r2.onrender.com |
| **Swagger / OpenAPI UI** | https://tomato-backend-aiopen-r2.onrender.com/docs |
| **OpenAPI JSON Spec** | https://tomato-backend-aiopen-r2.onrender.com/v3/api-docs |
| **Health Check** | https://tomato-backend-aiopen-r2.onrender.com/health |
| **Architecture Deep Dive** | [`ARCHITECTURE.md`](ARCHITECTURE.md) |

**Production Stack:** Render (Docker Web Service + Render Key Value Redis, **Singapore** region) + Neon.tech (PostgreSQL 16, **AWS Singapore**, direct SSL JDBC connection).

---

## Tech Stack

| Layer | Technology / Version | Notes |
| :--- | :--- | :--- |
| Language | Java 21 | Virtual threads enabled (`spring.threads.virtual.enabled: true`) |
| Framework | Spring Boot `3.4.3` | Web, Validation, Data JPA, Data Redis, Security |
| Database | PostgreSQL 16 (Neon.tech) | HikariCP `maximum-pool-size: 10`, `ddl-auto: validate` |
| Migrations | Flyway (`flyway-database-postgresql`) | Versioned SQL under `src/main/resources/db/migration` |
| Cache / GEO / PubSub | Redis 7 (Render Key Value) | `riders:geo`, `riders:lastseen`, Pub/Sub, Lua rate limits |
| Auth | JJWT `0.12.6` + BCrypt | Stateless HS256 JWT (`JWT_SECRET` ≥ 32 bytes) |
| API Docs | Springdoc OpenAPI `2.8.5` | Served at `/docs` with `forward-headers-strategy: framework` |
| Testing | JUnit 5 + Testcontainers | Unit tests + `DispatchRaceIntegrationTest` (PG 16 + Redis 7) |
| Container / Hosting | Docker (`eclipse-temurin:21-jre-alpine`) | Render Free Tier (`-Xms128m -Xmx280m -XX:+UseSerialGC`) |

---

## Quick Start (Local & Docker)

### Option A — Docker Compose (PostgreSQL 16 + Redis 7) + Local Maven
```bash
cp .env.example .env
# Edit .env and set DB_PASSWORD, JWT_SECRET (>=32 bytes), PAYMENT_WEBHOOK_SECRET, SEED_PASSWORD

docker compose up -d
mvn spring-boot:run
```
Flyway automatically applies `V1__init_schema.sql` on startup. Swagger UI is available at `http://localhost:8080/docs`.

### Option B — Build & Run Container Image
```bash
docker build -t tomato-live .
docker run --env-file .env -p 8080:8080 tomato-live
```

### Run Tests
```bash
mvn test
```
> `DispatchRaceIntegrationTest` spins up real PostgreSQL 16 and Redis 7 containers via Testcontainers and requires Docker running.

---

## Environment Variables Reference

Matches [`.env.example`](.env.example), [`application.yml`](src/main/resources/application.yml), and [`render.yaml`](render.yaml). No secrets are hardcoded in source code.

| Variable | Required | Default / Format | Purpose |
| :--- | :--- | :--- | :--- |
| `PORT` | No | `8080` | HTTP server port (bound dynamically on Render) |
| `DB_URL` | **Yes** | `jdbc:postgresql://localhost:5432/tomato_live` | Direct PostgreSQL JDBC URL (use `sslmode=require` on Neon) |
| `DB_USER` | **Yes** | `postgres` | PostgreSQL username |
| `DB_PASSWORD` | **Yes** | *(string)* | PostgreSQL password |
| `REDIS_URL` | **Yes** | `redis://localhost:6379` | Redis connection URL (`rediss://` for TLS) |
| `JWT_SECRET` | **Yes** | *(≥ 32-byte string)* | HS256 signing secret for JWT tokens |
| `JWT_ISSUER` | No | `tomato-live` | JWT `iss` claim |
| `JWT_TTL_SECONDS` | No | `3600` | JWT expiration lifetime in seconds |
| `PAYMENT_WEBHOOK_SECRET` | **Yes** | *(string)* | HMAC-SHA256 secret for `X-Signature: t=<unix>,v1=<hex>` |
| `ENABLE_EVAL_HOOKS` | No | `false` | Enables `POST /api/eval/actors` (returns `404` when `false`) |
| `SEED_PASSWORD` | No | *(empty)* | Password for the 4 idempotently seeded demo accounts (skipped when unset) |
| `CORS_ALLOWED_ORIGINS` | No | `*` | Comma-separated allowed origins (blank defaults to permissive `*` patterns) |
| `LLM_BASE_URL` | No | *(empty)* | OpenAI-compatible base URL for `/api/support/ask` |
| `LLM_API_KEY` | No | *(empty)* | API key for LLM tool-calling (uses grounded DB fallback when unset) |
| `LLM_MODEL` | No | *(empty)* | Model name for LLM tool-calling |
| `DISPATCH_OFFER_TTL_SECONDS` | No | `30` | Offer TTL evaluated against PostgreSQL `NOW()` |
| `DISPATCH_SWEEP_INTERVAL_MS` | No | `5000` | Dispatch job & offer expiration sweep interval |
| `DISPATCH_MAX_RADIUS_KM` | No | `5.0` | Initial rider search radius (widens up to 50 km on retries) |

---

## Seeded Demo Accounts & Quick API Walkthrough

When `SEED_PASSWORD` is set (e.g., `Password123!`), `SeedUsersRunner` idempotently seeds 4 accounts on startup (`ON CONFLICT (email) DO NOTHING`):

| Role | Email | Password |
| :--- | :--- | :--- |
| `CUSTOMER` | `customer@tomato.local` | `Password123!` *(from `SEED_PASSWORD`)* |
| `RESTAURANT` | `restaurant@tomato.local` | `Password123!` *(from `SEED_PASSWORD`)* |
| `RIDER` | `rider@tomato.local` | `Password123!` *(from `SEED_PASSWORD`)* |
| `ADMIN` | `admin@tomato.local` | `Password123!` *(from `SEED_PASSWORD`)* |

### 1. Health Check (no auth, no DB/Redis calls)
```bash
curl -i https://tomato-backend-aiopen-r2.onrender.com/health
```

### 2. Login & Get JWT
```bash
curl -s -X POST https://tomato-backend-aiopen-r2.onrender.com/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"customer@tomato.local","password":"Password123!"}'
```

### 3. Place an Order (Idempotent)
```bash
curl -s -X POST https://tomato-backend-aiopen-r2.onrender.com/api/orders \
  -H "Authorization: Bearer <CUSTOMER_TOKEN>" \
  -H "Idempotency-Key: demo-order-001" \
  -H "Content-Type: application/json" \
  -d '{
    "restaurantId": "<RESTAURANT_UUID>",
    "items": [{"sku": "SKU-1", "name": "Margherita Pizza", "quantity": 1, "unitPrice": 249.00}],
    "pickup": {"lat": 12.9716, "lng": 77.5946},
    "dropoff": {"lat": 12.9816, "lng": 77.6046},
    "currency": "INR"
  }'
```

### 4. Trigger Signed Payment Webhook
```bash
BODY='{"id":"evt_demo_001","type":"payment.succeeded","data":{"order_id":"<ORDER_UUID>","amount":249.00}}'
TS=$(date +%s)
SIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac "$PAYMENT_WEBHOOK_SECRET" -hex | awk '{print $2}')

curl -s -X POST https://tomato-backend-aiopen-r2.onrender.com/api/payments/webhook \
  -H "Content-Type: application/json" \
  -H "X-Signature: t=$TS,v1=$SIG" \
  -d "$BODY"
```

### 5. Complete Endpoint Summary

| Method | Path | Auth | Purpose |
| :--- | :--- | :--- | :--- |
| `GET` | `/health` | Public | Liveness probe (`{"status":"ok"}`) |
| `GET` | `/docs` | Public | Swagger UI (`/v3/api-docs` OpenAPI JSON) |
| `POST` | `/api/auth/register` | Public | Register user & mint JWT |
| `POST` | `/api/auth/login` | Public | Authenticate & mint JWT |
| `POST` | `/api/orders` | JWT | Create order (`Idempotency-Key` header) |
| `GET` | `/api/orders/{id}` | JWT | Fetch order details |
| `POST` | `/api/orders/{id}/status` | JWT + RBAC | Transition order status atomically |
| `GET` | `/api/orders/{id}/track` | JWT + Ownership | Live SSE tracking stream (`snapshot` + `update` + heartbeat) |
| `POST` | `/api/riders/{id}/location` | JWT | Redis-only 5s GPS ping (`riders:geo` + `riders:lastseen`) |
| `GET` | `/api/riders/{id}/offers` | JWT | Active unexpired offers (`{"offers":[{"offer_id","order_id"}]}`) |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | JWT | Atomic 3-step offer accept (deadlock-free lock order) |
| `POST` | `/api/payments/webhook` | HMAC `X-Signature` | Idempotent payment confirmation (`BigDecimal.compareTo()`) |
| `POST` | `/api/support/ask` | JWT | AI support with read-only tool-calling & DB fallback |
| `POST` | `/api/eval/actors` | `ENABLE_EVAL_HOOKS=true` | Batch-provision eval actors & seed Redis GEO (`404` when disabled) |

---

## Running the Load Simulator

[`scripts/simulator.py`](scripts/simulator.py) uses `asyncio` + `httpx` to spawn **100 riders (`capacity=2`)**, **10 restaurants**, and **50 customers**, run 100 rider loops pinging GPS every 5s and accepting offers, and drive **300 orders over 2 minutes** from creation through signed webhook, `ACCEPTED`, `READY`, `PICKED_UP`, and `DELIVERED`.

```bash
pip install httpx

# Local
python scripts/simulator.py --base-url http://localhost:8080 --webhook-secret whsec_aiopen_r2_test

# Live Render (requires ENABLE_EVAL_HOOKS=true)
python scripts/simulator.py --base-url https://tomato-backend-aiopen-r2.onrender.com --webhook-secret whsec_aiopen_r2_test
```

**What it validates:**
- Total orders created vs. delivered count
- Double assignments (**must be 0**)
- Rider capacity violations (**must be 0**)
- Avg / p50 / p95 request latencies & error count

---

## Deep Dive

See [`ARCHITECTURE.md`](ARCHITECTURE.md) for system architecture diagrams, ER diagram, core sequence diagrams, RBAC matrix, Redis key schema, deadlock-prevention design, and Singapore deployment topology.
