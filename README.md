# Tomato Live

Production-grade order dispatch and live tracking backend built with **Java 21 + Spring Boot 3.4**, engineered for **Render Free Tier (512MB RAM / 0.1 CPU)**.

- **Live URL:** `https://<your-render-service>.onrender.com`
- **Swagger UI:** `/docs` (`https://<your-render-service>.onrender.com/docs`)
- **Health Check:** `/health` (trivial `200 OK`, no DB/Redis calls)

---

## Local Setup

### 1. Start PostgreSQL 16 + Redis 7
```bash
cp .env.example .env
# Populate DB_PASSWORD, JWT_SECRET (>=32 bytes), PAYMENT_WEBHOOK_SECRET, SEED_PASSWORD
docker compose up -d
```

### 2. Run the Backend
```bash
mvn spring-boot:run
```
Flyway automatically applies `V1__init_schema.sql` on startup.

### 3. Run Unit & Concurrency Tests
```bash
mvn test
```
`DispatchRaceIntegrationTest` uses Testcontainers (PostgreSQL 16 + Redis 7) and requires Docker running.

### 4. Run the Load Simulator (G2)
```bash
pip install httpx
python scripts/simulator.py --base-url http://localhost:8080 --webhook-secret whsec_aiopen_r2_test
```
(Requires `ENABLE_EVAL_HOOKS=true` on the target server.)

---

## Environment Variables

Matches [`.env.example`](.env.example). No secrets are hardcoded in code or `application.yml`.

| Variable | Default | Purpose |
| :--- | :--- | :--- |
| `PORT` | `8080` | HTTP server port |
| `DB_URL` | *(required)* | PostgreSQL JDBC URL |
| `DB_USER` | *(required)* | PostgreSQL username |
| `DB_PASSWORD` | *(required)* | PostgreSQL password |
| `REDIS_URL` | *(required)* | Redis connection URL |
| `JWT_SECRET` | *(required, ≥32 bytes)* | HS256 signing secret for JWT tokens |
| `JWT_ISSUER` | `tomato-live` | JWT issuer claim |
| `JWT_TTL_SECONDS` | `3600` | JWT expiration duration |
| `PAYMENT_WEBHOOK_SECRET` | *(required)* | HMAC-SHA256 secret for `X-Signature: t=<unix>,v1=<hex>` |
| `ENABLE_EVAL_HOOKS` | `false` | Gates `POST /api/eval/actors` (returns `404` when `false`) |
| `SEED_PASSWORD` | *(empty)* | Password for the 4 idempotently seeded demo accounts (skipped when unset) |
| `CORS_ALLOWED_ORIGINS` | `*` | Comma-separated CORS origins (defaults to permissive `*` patterns when blank) |
| `LLM_BASE_URL` | *(empty)* | OpenAI-compatible base URL for `/api/support/ask` |
| `LLM_API_KEY` | *(empty)* | API key for LLM tool-calling (falls back to grounded DB answers if unset) |
| `LLM_MODEL` | *(empty)* | Model name for LLM tool-calling |
| `DISPATCH_OFFER_TTL_SECONDS` | `30` | Dispatch offer expiration window (evaluated by PostgreSQL `NOW()`) |
| `DISPATCH_SWEEP_INTERVAL_MS` | `5000` | Dispatch job & expiration sweep interval |
| `DISPATCH_MAX_RADIUS_KM` | `5.0` | Initial rider search radius (widens automatically on retries) |

---

## Seeded Test Accounts & Eval Hook

When `SEED_PASSWORD` is set, `SeedUsersRunner` idempotently inserts 4 demo accounts on startup (`ON CONFLICT (email) DO NOTHING`):

| Role | Email | Password |
| :--- | :--- | :--- |
| `CUSTOMER` | `customer@tomato.local` | `$SEED_PASSWORD` |
| `RESTAURANT` | `restaurant@tomato.local` | `$SEED_PASSWORD` |
| `RIDER` | `rider@tomato.local` | `$SEED_PASSWORD` |
| `ADMIN` | `admin@tomato.local` | `$SEED_PASSWORD` |

Use `POST /api/auth/login` (or `POST /api/auth/register`) to obtain a JWT bearer token.

### Eval Actor Provisioning (`POST /api/eval/actors`)
Gated strictly by `ENABLE_EVAL_HOOKS=true` (returns `404` when `false`):
- **Request:** `{"riders": 100, "restaurants": 10, "customers": 50, "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2}`
- **Response:** `{"riders": [{"id", "token", "capacity"}], "restaurants": [{"id", "token"}], "customers": [{"id", "token"}]}`
- Seeds every created rider as `ONLINE` in PostgreSQL and into Redis `riders:geo` + `riders:lastseen` so they are immediately dispatchable.

---

## Feature Status Checklist

- [x] **M1** — Project skeleton, virtual threads, Hikari `max-pool-size=10`, `/health`, Swagger UI at `/docs`, Render `Dockerfile` & `render.yaml`
- [x] **M2** — Auth (`POST /api/auth/register`, `POST /api/auth/login`, JWT filter, `SeedUsersRunner`)
- [x] **M3** — Orders (`POST /api/orders` with `Idempotency-Key` + SHA-256 `422` check, strict state machine `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` / `CANCELLED`, role checks)
- [x] **M4** — Payments (`POST /api/payments/webhook`, `X-Signature` HMAC-SHA256 + 5m tolerance, `processed_webhooks` deduplication, `BigDecimal.compareTo()` amount check)
- [x] **M5** — Dispatch & Riders (Redis GEO + `riders:lastseen`, 3-way atomic conditional SQL `UPDATE`, `REQUIRES_NEW` capacity rollback recovery, `NO_RIDER_AVAILABLE` widening radius, 60s offline sweeper)
- [x] **M6** — Live Tracking & ETA (`GET /api/orders/{id}/track` SSE, ownership checks, Haversine ETA at 20 km/h, 15s heartbeat, 5s per-order location broadcast throttle)
- [x] **M7** — AI Support (`POST /api/support/ask` with real LLM tool-calling over 3 read-only DB/Redis tools, deterministic `DelayClassifier`, grounded DB fallback)
- [x] **G1** — Concurrency Integration Tests (`DispatchRaceIntegrationTest` with Testcontainers PostgreSQL 16 + Redis 7)
- [x] **G2** — Load Simulator (`scripts/simulator.py` with `asyncio` + `httpx`, 100 riders, 300 orders over 2 minutes)
- [x] **Bonus** — Atomic Redis Lua Rate Limiting (`600/min` general, `30/min` support, `60/min` rider location, `429` + `Retry-After`, fail-open)

---

## AI Usage Log

- **Tools used:** Antigravity IDE / Gemini.
- **How AI assisted:** Initial modular monolith scaffolding, SQL schema & conditional `UPDATE` dispatch queries, OpenAPI/security boilerplate, Testcontainers concurrency test suite, Python load simulator script, and architecture documentation review.
- **Human verification & ownership:** All concurrency invariants (3-way atomic `UPDATE`, `REQUIRES_NEW` recovery, PostgreSQL `NOW()` clock enforcement), webhook HMAC verification, environment-only secrets, and Render deployment configuration should be verified locally (`mvn test` and `scripts/simulator.py`) and reviewed prior to final deployment.
