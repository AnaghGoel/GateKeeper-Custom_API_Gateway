# GateKeeper — Multi-Tenant API Gateway, Control Plane & Analytics

> **An educational, backend-focused API Gateway platform built from first principles with Java 21, Spring Boot `4.1.1`, MySQL, Redis, Apache Kafka, and MongoDB.**

```text
Control Plane (api-management-service :8081)  ──▶ decides what should happen
Data Plane    (smart-gateway-service  :8080)  ──▶ makes it happen on live traffic
Analytics     (analytics-service      :8082)  ──▶ records and summarizes what happened
```

---

## Quick Navigation

- [1. Why GateKeeper & Core Concept](#1-why-gatekeeper--core-concept)
- [2. Complete System Architecture](#2-complete-system-architecture)
- [3. Multi-Tenancy, Actors & Security Boundaries](#3-multi-tenancy-actors--security-boundaries)
- [4. Core Flows & Mermaid Diagrams](#4-core-flows--mermaid-diagrams)
  - [A. 8-Step Smart Gateway Request Pipeline](#a-8-step-smart-gateway-request-pipeline)
  - [B. Configuration Sync (AFTER_COMMIT + Kafka + JWT)](#b-configuration-sync-after_commit--kafka--jwt)
  - [C. Organization Status Lifecycle](#c-organization-status-lifecycle)
- [5. Database Design From First Principles](#5-database-design-from-first-principles)
- [6. Latency Control, Redis vs Kafka & Failure Modes](#6-latency-control-redis-vs-kafka--failure-modes)
- [7. Key Design Principles & Scope](#7-key-design-principles--scope)
- [8. Quick Start (Run Locally)](#8-quick-start-run-locally)
- [9. Interactive Walkthrough (FoodFast Example)](#9-interactive-walkthrough-foodfast-example)
- [10. API Reference, Env Vars & Tests](#10-api-reference-env-vars--tests)
- [11. Author](#11-author)
- [12. License](#12-license)

---

## 1. Why GateKeeper & Core Concept

When an application grows from a monolith into microservices (e.g., an Authentication Service, Restaurant/Catalog Service, and Order Service), direct client-to-service access forces every service to duplicate technical entry work: validating tokens, enforcing rate limits, assigning correlation IDs, rewriting paths, and logging access metrics.

GateKeeper provides **one controlled reverse-proxy entry point** with a strict boundary:
- **GateKeeper owns technical gateway policies:** routing, HTTP method checks, rate limiting, `POST` idempotency, header rules, timeouts, and telemetry.
- **Downstream tenant services own business logic:** customer authentication, resource ownership (e.g., *"Can customer X cancel order 123?"*), and domain validation.

---

## 2. Complete System Architecture

Solid arrows represent **synchronous** request/configuration paths; dashed arrows represent **asynchronous** Kafka event flows outside the live response path.

```mermaid
flowchart TB
    subgraph DataPlane["Live Request Path (Data Plane)"]
        Client["API Client (Postman / App / curl)"] -->|"HTTP Request :8080"| GW["smart-gateway-service (:8080)"]
        GW <-->|"Forward & Return Response"| Target["Downstream Services (e.g. :8093 / :9000)"]
        GW <-->|"Lua Rate Limits & Idempotency State"| Redis[("Redis (:6379)")]
    end

    subgraph ControlPlane["Control Plane"]
        Admin["Platform / Tenant Admin (Web UI / REST)"] -->|"Manage Orgs & Routes :8081"| Mgmt["api-management-service (:8081)"]
        Mgmt <-->|"Durable Config, Versions & Audits"| MySQL[("MySQL (:3306)")]
    end

    subgraph AnalyticsPlane["Events & Analytics Plane"]
        Kafka[("Apache Kafka (:9092)")] -.->|"gateway-access-events"| Analytics["analytics-service (:8082)"]
        Analytics <-->|"Deduplicated Events & Aggregations"| Mongo[("MongoDB (:27017)")]
    end

    GW -->|"Startup / Refresh: GET /api/gateway/routes"| Mgmt
    Mgmt -.->|"AFTER_COMMIT: gateway-configuration-events"| Kafka
    Kafka -.->|"Config Refresh Notification"| GW
    GW -.->|"Async Access Metadata"| Kafka
    Admin -->|"Analytics Tab / REST Queries"| Analytics
```

### Services & Infrastructure Ownership

| Component | Port | Owned By | Responsibility |
|---|---|---|---|
| [`api-management-service`](api-management-service) | `8081` | Control Plane | Embedded Web Console, JWT auth, organization/tenant-admin/route CRUD, versioning, AOP-style audit trail |
| [`smart-gateway-service`](smart-gateway-service) | `8080` | Data Plane | In-memory `PathPattern` specificity routing, method checks, Redis rate limit & idempotency, header rules, HTTP proxy |
| [`analytics-service`](analytics-service) | `8082` | Analytics Plane | Kafka consumer (`eventId` deduplication), MongoDB event storage, tenant & platform analytics APIs |
| **MySQL** (`gatekeeper_management`) | `3306` | `api-management-service` | Authoritative source of truth for organizations, roles, users, routes, versions, and audits (Flyway) |
| **Redis** | `6379` | `smart-gateway-service` | Ephemeral shared policy state (atomic Lua rate-limit counters and `POST` idempotency locks/responses) |
| **MongoDB** (`gatekeeper_analytics`) | `27017` | `analytics-service` | Indexed `access_events` collection for traffic summaries, route stats, and event logs |
| **Apache Kafka** | `9092` | Shared Event Bus | `gateway-configuration-events` (control-plane sync) and `gateway-access-events` (telemetry) |

---

## 3. Multi-Tenancy, Actors & Security Boundaries

### Explicit Tenant Isolation via Public Path Prefix
Suppose two organizations—**FoodFast** and **QuickShop**—both use the same GateKeeper installation and both expose an `/orders` API. GateKeeper avoids path collisions by making the organization's URL-safe `slug` the first path segment:

```text
/foodfast/orders/**   ──▶  FoodFast Order Service  (e.g. http://localhost:8093/orders)
/quickshop/orders/**  ──▶  QuickShop Order Service (e.g. http://localhost:8103/orders)
```

In addition, route identity is tenant-scoped (`UNIQUE(organization_id, route_id)`), so both FoodFast and QuickShop can independently name a route `orders`.

### The 4 System Actors & Strict Trust Boundary

```mermaid
flowchart LR
    P["PLATFORM_ADMIN (org = null)"] -->|"CRUD Orgs & Tenant Admins"| EP1["/api/platform/**"]
    T["TENANT_ADMIN (1 per Org, e.g. foodfast-admin)"] -->|"CRUD Own Routes & View Analytics"| EP2["/api/tenant/** & /api/analytics/tenant/**"]
    G["GATEWAY_SERVICE (Machine Account)"] -->|"Read-Only Active Routes"| EP3["/api/gateway/routes"]
    C["TENANT CUSTOMER (FoodFast End User)"] -->|"FoodFast JWT Passed Through"| GW["Smart Gateway (:8080)"] -->|"Never Logged Into GateKeeper"| FB["FoodFast Backend"]
```

- **No Public Registration (`POST /api/auth/register`):** Management accounts belong to GateKeeper itself and are provisioned strictly via `PLATFORM_ADMIN` (or Flyway seeds). Random users cannot self-register as admins.
- **Management Credentials ≠ Customer Credentials:** A FoodFast customer authenticates with FoodFast, sends their FoodFast token through `smart-gateway-service`, and the FoodFast backend validates the customer's identity and order ownership.

---

## 4. Core Flows & Mermaid Diagrams

### A. 8-Step Smart Gateway Request Pipeline

When a client calls `http://localhost:8080/foodfast/orders`, `RouteRegistry` matches compiled `PathPattern` segments (`/foodfast/orders/**`, `/foodfast/rating`, `/foodfast/**`) sorted by `PathPattern.SPECIFICITY_COMPARATOR`, then executes this 8-step flow:

```mermaid
flowchart TD
    Req(["1. Incoming Request -> Match CompiledRoute by Specificity"]) --> Found{"Active Route Found?"}
    Found -->|"No"| E404["404 ROUTE_NOT_FOUND"]
    Found -->|"Yes"| Meth{"Method in allowedMethods?"}
    Meth -->|"No"| E405["405 METHOD_NOT_ALLOWED + Allow"]
    Meth -->|"Yes"| RL["2. Redis Lua Rate Limit (INCR + EXPIRE + TTL)"]

    RL -->|"Redis Down"| E503["503 POLICY_UNAVAILABLE (Fail Closed)"]
    RL -->|"current > requestsPerMinute"| E429["429 RATE_LIMITED + Retry-After"]
    RL -->|"Allowed"| Idem{"3. idempotencyEnabled AND POST?"}

    Idem -->|"No"| HReq["4. Apply REQUEST Header Rules (ADD / REMOVE)"]
    Idem -->|"Yes"| Key{"Idempotency-Key Header?"}
    Key -->|"Missing"| E400["400 IDEMPOTENCY_KEY_MISSING"]
    Key -->|"Present"| Hash["Compute SHA-256 (Method + Path + Query + Body)"]
    Hash --> Lock{"Redis SETNX Lock"}

    Lock -->|"IN_PROGRESS or Hash Mismatch"| E409["409 Conflict"]
    Lock -->|"COMPLETED Match"| Replay["Return Cached Response + X-Idempotent-Replayed: true"]
    Lock -->|"Acquired Lock"| HReq

    HReq --> Forward["5. Build Target URI & Proxy HTTP (route responseTimeoutMs)"]
    Forward -->|"Timeout"| E504["Release Lock -> 504 TARGET_TIMEOUT"]
    Forward -->|"IO / Connect Error"| E502["Release Lock -> 502 TARGET_ERROR"]
    Forward -->|"Response Received"| HResp["6. Apply RESPONSE Header Rules (ADD / REMOVE)"]

    HResp --> Store{"7. Idempotent & Status < 500?"}
    Store -->|"Yes"| Cache["Save COMPLETED Response in Redis (24h TTL)"]
    Store -->|"5xx"| Rel["Release In-Progress Lock"]
    Store -->|"No"| Ret["8. Return Response + RateLimit & Correlation Headers"]
    Cache --> Ret
    Rel --> Ret

    E404 --> Kaf["Async Publish GatewayAccessEvent -> Kafka (gateway-access-events)"]
    E405 --> Kaf
    E503 --> Kaf
    E429 --> Kaf
    E400 --> Kaf
    E409 --> Kaf
    Replay --> Kaf
    E504 --> Kaf
    E502 --> Kaf
    Ret --> Kaf
```

<details>
<summary><strong>Under the Hood: Redis Lua Rate-Limit Script & Idempotency Key Format</strong></summary>

- **Atomic Rate-Limit Lua Script** ([`RateLimitService.java`](smart-gateway-service/src/main/java/com/Anagh_Goel/gatekeeper/gateway/service/RateLimitService.java)):
  ```lua
  local current = redis.call('INCR', KEYS[1]);
  if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]); end;
  local ttl = redis.call('TTL', KEYS[1]);
  return tostring(current) .. ':' .. tostring(ttl);
  ```
  - Key: `gateway:rate:<organizationId>:<routeId>:<clientIp>` (60-second window).
- **Idempotency Lock & Replay** ([`IdempotencyService.java`](smart-gateway-service/src/main/java/com/Anagh_Goel/gatekeeper/gateway/service/IdempotencyService.java)):
  - Key: `gateway:idempotency:<organizationId>:<routeId>:<Idempotency-Key>`.
  - Stores `IN_PROGRESS` with a short lock TTL while the upstream call runs, transitions to `COMPLETED` (with Base64 body, status, and transformed headers) on `< 500`, and deletes the lock on `5xx`, timeout, or connection failure so clients can retry safely.

</details>

### B. Configuration Sync (`AFTER_COMMIT` + Kafka + JWT)

The Gateway never queries MySQL directly and never waits for stale reads:

```mermaid
sequenceDiagram
    actor Admin as Tenant Admin
    participant Mgmt as api-management-service (:8081)
    participant DB as MySQL
    participant Pub as GatewayConfigurationKafkaPublisher
    participant Kafka as Kafka (gateway-configuration-events)
    participant GW as smart-gateway-service (:8080)

    Admin->>Mgmt: POST / PUT / PATCH / DELETE Route
    Mgmt->>DB: Persist Route + RouteConfigurationVersion + AuditRecord
    DB-->>Mgmt: Transaction Committed
    Mgmt->>Pub: Local ApplicationEvent (TransactionPhase.AFTER_COMMIT)
    Pub->>Kafka: Publish GatewayConfigurationChangeEvent
    Kafka-->>GW: Deliver Notification to ConfigurationEventConsumer
    GW->>Mgmt: POST /api/auth/login (gateway-service / GATEWAY_SERVICE)
    Mgmt-->>GW: Signed HS256 JWT
    GW->>Mgmt: GET /api/gateway/routes (Authorization: Bearer JWT)
    Mgmt-->>GW: Active Routes for ACTIVE Organizations
    GW->>GW: Recompile PathPatterns & Atomically Replace RouteRegistry
```

### C. Organization Status Lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING: Created by PLATFORM_ADMIN
    PENDING --> ACTIVE: Activated by PLATFORM_ADMIN
    ACTIVE --> SUSPENDED: Temporarily suspended
    SUSPENDED --> ACTIVE: Reactivated
    PENDING --> DELETED: Soft-delete (retained for history)
    ACTIVE --> DELETED: Soft-delete (retained for history)
    SUSPENDED --> DELETED: Soft-delete (retained for history)
    DELETED --> [*]
```

---

## 5. Database Design From First Principles

Each table answers a specific business question rather than mirroring arbitrary entities:

```mermaid
erDiagram
    organizations ||--o| management_users : "0..1 tenant admin"
    roles ||--o{ management_users : "assigns role"
    organizations ||--o{ api_routes : "owns"
    api_routes ||--o{ route_allowed_methods : "permits"
    api_routes ||--o{ route_header_rules : "transforms"
    organizations ||--o{ route_configuration_versions : "retains state history"
    organizations ||--o{ control_plane_audit_records : "logs operator actions"

    organizations {
        bigint id PK
        varchar name UK
        varchar slug UK
        varchar status "PENDING, ACTIVE, SUSPENDED, DELETED"
        datetime deleted_at
    }
    management_users {
        bigint id PK
        bigint organization_id UK "Nullable for platform & gateway accounts"
        bigint role_id FK
        varchar username UK
        varchar password_hash
        boolean enabled
    }
    api_routes {
        bigint id PK
        bigint organization_id FK
        varchar route_id "Unique per organization"
        varchar path_pattern
        varchar target_base_url
        varchar target_path_prefix
        int requests_per_minute
        int response_timeout_ms
        boolean idempotency_enabled
        boolean active
        bigint configuration_version
    }
    route_configuration_versions {
        bigint id PK
        bigint organization_id FK
        varchar route_id "No FK to api_routes so history survives deletion"
        bigint version_number
        varchar change_type "CREATED, UPDATED, ACTIVATED, DEACTIVATED, DELETED"
        longtext configuration_snapshot
    }
    control_plane_audit_records {
        bigint id PK
        bigint organization_id FK
        varchar actor
        varchar action
        varchar resource_type
        varchar resource_id
        varchar correlation_id
        bigint duration_ms
        varchar result
    }
```

### Key Modeling Decisions
1. **Why `management_users.organization_id` is both `NULLABLE` and `UNIQUE`:** Platform-level identities (`platform-admin`, `gateway-service`) have `organization_id = NULL`, which MySQL allows multiple times under a `UNIQUE` constraint—while still enforcing **at most 1 tenant administrator per organization**.
2. **Why `route_configuration_versions` has NO foreign key to `api_routes`:** Live routes and historical snapshots have different lifecycles. Deleting a route creates a final `DELETED` version snapshot instead of cascading away its history.
3. **Versioning vs Auditing:**
   - **Versioning** = *State history* (*"What did version 3 of FoodFast's `orders` route look like?"*)
   - **Auditing** = *Operator/action history* (*"Who ran `UPDATE_ROUTE`, when, with what `X-Correlation-ID`, and how long did it take?"*)
4. **Access Event Deduplication vs Tracing:**
   - `correlationId` traces one incoming HTTP request across Gateway, downstream target, and logs.
   - `eventId` uniquely identifies a single `GatewayAccessEvent` so MongoDB saves in `analytics-service` are idempotent across Kafka retries—and sensitive headers (`Authorization`, cookies, JWTs, passwords) are never persisted in access events.

---

## 6. Latency Control, Redis vs Kafka & Failure Modes

<details>
<summary><strong>Where Work Happens & Why (Controlling Gateway Latency)</strong></summary>

| Operation | Where It Executes | Architectural Reason |
|---|---|---|
| Route matching | Gateway memory (`RouteRegistry`) | Zero MySQL or Management Service calls per request |
| Path & header transforms | Gateway process (`GatewayService`) | Applied locally using loaded `HeaderRule` config |
| Rate limiting | Redis (Lua script) | Atomic shared counters across multiple gateway instances |
| `POST` idempotency | Redis (`SETNX` + TTL) | Shared in-flight lock & completed response state |
| Config refresh | Kafka + `/api/gateway/routes` | Only runs at startup and on admin mutations |
| Access telemetry | Kafka + `analytics-service` -> MongoDB | Asynchronous outside the live client response path |

</details>

<details>
<summary><strong>Redis vs Kafka: Why GateKeeper Uses Both</strong></summary>

| Question | Redis | Apache Kafka |
|---|---|---|
| Role | Immediate shared policy state | Durable asynchronous event stream |
| Data stored | Rate-limit counters, idempotency locks & cached responses | `gateway-configuration-events` & `gateway-access-events` |
| Why Gateway calls it | Needs an immediate decision before forwarding | Notifies Analytics without blocking the client response |
| Retention | Short-lived, controlled by TTL | Controlled by Kafka topic retention |

</details>

<details>
<summary><strong>Component Failure Behavior (Graceful Degradation vs Fail Closed)</strong></summary>

| Unavailable Component | System Behavior |
|---|---|
| `api-management-service` (`:8081`) | Already-loaded routes in `RouteRegistry` keep serving live traffic; config updates pause until recovery |
| `analytics-service` (`:8082`) or MongoDB | Live gateway proxying continues normally; Kafka retains access events for later ingestion |
| Downstream target service | Gateway returns `502 TARGET_ERROR` (or `504 TARGET_TIMEOUT` after `responseTimeoutMs`) and releases any idempotency lock |
| **Redis** (`:6379`) | Routes requiring rate-limit or idempotency checks **fail closed** (`503 POLICY_UNAVAILABLE`) instead of silently bypassing protection |

</details>

---

## 7. Key Design Principles & Scope

1. **A microservice must own a clear problem** (`Management` = config, `Gateway` = traffic, `Analytics` = observations).
2. **Separate Control Plane from Data Plane** so live traffic has a short, predictable path.
3. **Make tenant identity explicit** via organization slugs and `(organization_id, route_id)`.
4. **Never mix GateKeeper management credentials with tenant customer credentials.**
5. **Enforce gateway policies at the edge; leave domain authorization to backend services.**

**Intentionally outside this project's scope:** Eureka/service discovery, load balancing, service mesh, Spring Cloud Gateway/Config, circuit breakers/automatic retries, general response caching, body transformations (e.g., XML-to-JSON), WebSocket/gRPC/GraphQL proxying, TLS termination, and billing/subscription plans.

---

## 8. Quick Start (Run Locally)

### Prerequisites
- **Java 21+**
- **Docker Desktop** (for Redis, Kafka, MongoDB, and optional MySQL)
- **MySQL 8.x** (local or via the Docker Compose `mysql` profile)

### 1. Environment Setup
```bash
cp .env.example .env
```
Update `GATEKEEPER_DB_PASSWORD` in `.env` if using a local MySQL password other than `changeme`.

### 2. Start Infrastructure
Start Redis, MongoDB, and Kafka (KRaft):
```bash
docker compose up -d
```
Or include containerized MySQL (`mysql:8.4`) if you don't run MySQL locally:
```bash
docker compose --profile mysql up -d
```
*(If using local MySQL, create the database first: `CREATE DATABASE IF NOT EXISTS gatekeeper_management;`.)*

### 3. Start the 3 Spring Boot Services
Start `api-management-service` **first** so `smart-gateway-service` fetches its routes cleanly at startup:

```bash
# Terminal 1 — Control Plane (:8081)
GATEKEEPER_DB_PASSWORD=changeme ./api-management-service/mvnw -f api-management-service/pom.xml spring-boot:run

# Terminal 2 — Data Plane (:8080)
./smart-gateway-service/mvnw -f smart-gateway-service/pom.xml spring-boot:run

# Terminal 3 — Analytics Plane (:8082)
./analytics-service/mvnw -f analytics-service/pom.xml spring-boot:run
```

Verify health endpoints:
```bash
curl -s http://localhost:8081/health
curl -s http://localhost:8080/health
curl -s http://localhost:8082/health
```

### 4. Open the Control Plane Web Console
Open **`http://localhost:8081`**:
- **Seeded Platform Admin:** `platform-admin` / `platform123` (demo shortcut chips are on the login page)
- **Seeded Gateway Machine Account:** `gateway-service` / `gateway123`

---

## 9. Interactive Walkthrough (FoodFast Example)

<details>
<summary><strong>Step 1: Start a lightweight mock backend on port 9000</strong></summary>

```bash
python3 - <<'EOF'
from http.server import BaseHTTPRequestHandler, HTTPServer
import json

post_hits = 0

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self._respond(200, {
            "method": "GET",
            "path": self.path,
            "x_tenant": self.headers.get("X-Tenant-Source"),
            "x_secret": self.headers.get("X-Secret")
        })

    def do_POST(self):
        global post_hits
        post_hits += 1
        length = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(length).decode("utf-8") if length else ""
        self._respond(201, {
            "method": "POST",
            "path": self.path,
            "upstreamHitCount": post_hits,
            "body": body
        })

    def _respond(self, code, payload):
        data = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-Upstream-Secret", "should-be-removed")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

HTTPServer(("127.0.0.1", 9000), Handler).serve_forever()
EOF
```

</details>

<details>
<summary><strong>Step 2: Provision FoodFast & configure an orders route in the UI</strong></summary>

1. Sign in at `http://localhost:8081` as `platform-admin` / `platform123`.
2. In **Organizations**, create `FoodFast` (slug `foodfast`), switch its status to **`ACTIVE`**, and click **Admin** to create `foodfast-admin`.
3. Sign out and sign in as `foodfast-admin`.
4. In **Routes**, click **+ New route**:
   - **Route ID:** `orders`
   - **Public path pattern:** `/foodfast/orders/**`
   - **Target base URL:** `http://127.0.0.1:9000`
   - **Target path prefix:** `/v1/orders`
   - **Requests / minute:** `5` | **Timeout (ms):** `2000`
   - **Allowed methods:** `GET, POST` | Check **Idempotency** & **Active**
   - **Header rules:** `Request Add X-Tenant-Source = gatekeeper`, `Request Remove X-Secret`, `Response Remove X-Upstream-Secret`, `Response Add X-Gateway-Handled = true`.

</details>

<details>
<summary><strong>Step 3: Exercise routing, headers, idempotency, rate limits & analytics</strong></summary>

```bash
# 1. Path rewrite + Request/Response header rules -> 200
curl -i -H "X-Secret: drop-me" -H "X-Correlation-ID: demo-1" \
  "http://localhost:8080/foodfast/orders/42?status=open"

# 2. Disallowed HTTP method -> 405 with Allow header
curl -i -X DELETE http://localhost:8080/foodfast/orders/42

# 3. Missing Idempotency-Key on idempotent POST -> 400
curl -i -X POST -H "Content-Type: application/json" -d '{"item":"pizza"}' \
  http://localhost:8080/foodfast/orders

# 4. First POST -> 201 (upstreamHitCount: 1)
curl -i -X POST -H "Idempotency-Key: abc123" -H "Content-Type: application/json" -d '{"item":"pizza"}' \
  http://localhost:8080/foodfast/orders

# 5. Replay POST -> 201 with X-Idempotent-Replayed: true (upstreamHitCount still 1)
curl -i -X POST -H "Idempotency-Key: abc123" -H "Content-Type: application/json" -d '{"item":"pizza"}' \
  http://localhost:8080/foodfast/orders

# 6. Same key with different body -> 409 Conflict
curl -i -X POST -H "Idempotency-Key: abc123" -H "Content-Type: application/json" -d '{"item":"burger"}' \
  http://localhost:8080/foodfast/orders

# 7. Exhaust 5 req/min rate limit -> 429 Too Many Requests
for i in {1..6}; do
  curl -s -o /dev/null -w "Req $i -> HTTP %{http_code}\n" http://localhost:8080/foodfast/orders/42
done
```

Open the **Analytics** tab in `http://localhost:8081` to inspect aggregated totals, per-route latency, and filterable access events stored in MongoDB.

</details>

---

## 10. API Reference, Env Vars & Tests

<details>
<summary><strong>API Endpoints (Control Plane :8081 & Analytics :8082)</strong></summary>

#### Control Plane (`api-management-service :8081`)

| Role | Method & Path | Description |
|---|---|---|
| Public | `GET /health` | Service & MySQL health status |
| Public | `POST /api/auth/login` | Issue HS256 JWT (`role` + optional `organizationId`) |
| `PLATFORM_ADMIN` | `GET / POST /api/platform/organizations` | List or create organizations |
| `PLATFORM_ADMIN` | `GET / PUT / DELETE /api/platform/organizations/{id}` | Inspect, update, or soft-delete organization |
| `PLATFORM_ADMIN` | `PATCH /api/platform/organizations/{id}/status` | Transition `PENDING`, `ACTIVE`, `SUSPENDED` |
| `PLATFORM_ADMIN` | `POST / GET / PUT / DELETE /api/platform/organizations/{organizationId}/tenant-admin` | Manage organization's single tenant admin |
| `TENANT_ADMIN` | `GET / PUT /api/tenant/organization` | View or rename own organization |
| `TENANT_ADMIN` | `GET / POST /api/tenant/routes` | List or create tenant-scoped routes |
| `TENANT_ADMIN` | `GET / PUT / DELETE /api/tenant/routes/{id}` | View, update, or delete route |
| `TENANT_ADMIN` | `PATCH /api/tenant/routes/{id}/status` | Activate or deactivate route |
| `TENANT_ADMIN` | `GET /api/tenant/route-versions/{routeId}` | View immutable route configuration versions |
| `TENANT_ADMIN` | `GET /api/tenant/audit-records` | View tenant audit records |
| `GATEWAY_SERVICE` | `GET /api/gateway/routes` | Fetch active routes for `ACTIVE` tenants |

#### Analytics Plane (`analytics-service :8082`)

| Role | Method & Path | Query Params | Description |
|---|---|---|---|
| Public | `GET /health` | — | Service health status |
| `TENANT_ADMIN` | `GET /api/analytics/tenant/summary` | `routeId`, `from`, `to` | Tenant traffic summary & outcome breakdown |
| `TENANT_ADMIN` | `GET /api/analytics/tenant/routes` | `from`, `to` | Per-route traffic & latency stats |
| `TENANT_ADMIN` | `GET /api/analytics/tenant/events` | `routeId`, `outcome`, `statusCode`, `from`, `to`, `page`, `size` | Paginated access-event log |
| `PLATFORM_ADMIN` | `GET /api/analytics/platform/summary` | `organizationId`, `routeId`, `from`, `to` | Platform-wide or org-filtered summary |
| `PLATFORM_ADMIN` | `GET /api/analytics/platform/routes` | `organizationId`, `from`, `to` | Platform-wide or org-filtered route stats |
| `PLATFORM_ADMIN` | `GET /api/analytics/platform/events` | `organizationId`, `routeId`, `outcome`, `statusCode`, `from`, `to`, `page`, `size` | Platform-wide or org-filtered event log |

</details>

<details>
<summary><strong>Environment Variables</strong></summary>

| Variable | Default | Used By |
|---|---|---|
| `GATEKEEPER_DB_URL` | `jdbc:mysql://localhost:3306/gatekeeper_management` | `api-management-service` |
| `GATEKEEPER_DB_USERNAME` | `root` | `api-management-service` |
| `GATEKEEPER_DB_PASSWORD` | `changeme` | `api-management-service`, `compose.yaml` |
| `GATEKEEPER_JWT_SECRET` | `gatekeeper-demo-jwt-secret-key-change-before-production` | `api-management-service`, `analytics-service` |
| `GATEKEEPER_JWT_EXPIRATION_SECONDS` | `3600` | `api-management-service` |
| `GATEKEEPER_KAFKA_SERVERS` | `localhost:9092` | All 3 services |
| `GATEKEEPER_MONGODB_URI` | `mongodb://localhost:27017/gatekeeper_analytics` | `analytics-service` |
| `GATEKEEPER_CORS_ORIGINS` | `http://localhost:8081,http://127.0.0.1:8081` | `analytics-service` |
| `GATEKEEPER_MANAGEMENT_URL` | `http://localhost:8081` | `smart-gateway-service` |
| `GATEKEEPER_GATEWAY_USERNAME` | `gateway-service` | `smart-gateway-service` |
| `GATEKEEPER_GATEWAY_PASSWORD` | `gateway123` | `smart-gateway-service` |
| `GATEKEEPER_IDEMPOTENCY_TTL_SECONDS` | `86400` | `smart-gateway-service` |

</details>

### Running Tests

**Standalone Unit & WebMvc Security Suites (No External Infra Required):**
```bash
./api-management-service/mvnw -f api-management-service/pom.xml test -Dtest=RouteServiceTest,ManagementWebSecurityTest
./smart-gateway-service/mvnw -f smart-gateway-service/pom.xml test -Dtest=IdempotencyServiceTest,GatewayServiceTest
./analytics-service/mvnw -f analytics-service/pom.xml test -Dtest=AccessEventConsumerTest,AnalyticsServiceTest,AnalyticsWebSecurityTest
```

**Full Spring Context Tests (Requires Running Infra + `:8081`):**
```bash
GATEKEEPER_DB_PASSWORD=changeme ./api-management-service/mvnw -f api-management-service/pom.xml test
./smart-gateway-service/mvnw -f smart-gateway-service/pom.xml test
./analytics-service/mvnw -f analytics-service/pom.xml test
```

---

## 11. Author

**Anagh Goel**  
Backend Developer building distributed microservices, event-driven architectures, and API infrastructure with Java and Spring Boot.

- **GitHub:** [@AnaghGoel](https://github.com/AnaghGoel)
- **Email:** [anaghgoel07@gmail.com](mailto:anaghgoel07@gmail.com)

---

## 12. License

This project is licensed under the **MIT License** — see the [LICENSE](LICENSE) file for details.

```text
MIT License

Copyright (c) 2026 Anagh Goel

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

