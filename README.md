# GateKeeper

Multi-tenant API Gateway, Control Plane, and Observability platform built with Java 21 and Spring Boot `4.1.1`.

## Architecture

| Service | Port | Responsibility | Backing Store |
|---|---|---|---|
| `api-management-service` | `8081` | Control Plane UI & APIs: organizations, tenant admins, routes, header rules, route versioning, audit logs, JWT auth | MySQL (`gatekeeper_management`, Flyway) |
| `smart-gateway-service` | `8080` | Data Plane: dynamic route matching, method enforcement, Redis IP rate limiting, Redis `POST` idempotency, header transformations, HTTP proxying, async Kafka access events | Redis (`6379`) |
| `analytics-service` | `8082` | Analytics Plane: Kafka `gateway-access-events` consumer, MongoDB persistence, tenant & platform summary/route/event query APIs | MongoDB (`gatekeeper_analytics`) |

```
[Control Plane UI / Clients] ---> api-management-service (:8081) ---> MySQL
                                          |
                           Kafka (gateway-configuration-events)
                                          v
[API Traffic] ------------------> smart-gateway-service (:8080) <---> Redis
                                          |
                           Kafka (gateway-access-events)
                                          v
                                  analytics-service (:8082) --------> MongoDB
```

## Quick Start

### 1. Start Infrastructure
Start Redis, MongoDB, and Kafka (KRaft):
```bash
docker compose up -d
```
Ensure MySQL is running on `localhost:3306` with database `gatekeeper_management`, or start containerized MySQL via:
```bash
docker compose --profile mysql up -d
```

### 2. Start the Services
Start `api-management-service` first so `smart-gateway-service` can fetch active routes on startup:
```bash
./api-management-service/mvnw -f api-management-service/pom.xml spring-boot:run
./smart-gateway-service/mvnw -f smart-gateway-service/pom.xml spring-boot:run
./analytics-service/mvnw -f analytics-service/pom.xml spring-boot:run
```

### 3. Open the Control Plane UI
Visit `http://localhost:8081`.
- Default seeded platform admin (from `V3__seed_platform_accounts.sql`): `platform-admin` / `platform123` (demo shortcuts are on the login page).
- Internal gateway service account: `gateway-service` / `gateway123`.

## Environment Overrides

| Variable | Default | Used By |
|---|---|---|
| `GATEKEEPER_DB_URL` | `jdbc:mysql://localhost:3306/gatekeeper_management` | `api-management-service` |
| `GATEKEEPER_DB_USERNAME` | `root` | `api-management-service` |
| `GATEKEEPER_DB_PASSWORD` | `changeme` | `api-management-service`, `compose.yaml` |
| `GATEKEEPER_JWT_SECRET` | `gatekeeper-demo-jwt-secret-key-change-before-production` | `api-management-service`, `analytics-service` |
| `GATEKEEPER_KAFKA_SERVERS` | `localhost:9092` | All 3 services |
| `GATEKEEPER_MONGODB_URI` | `mongodb://localhost:27017/gatekeeper_analytics` | `analytics-service` |
| `GATEKEEPER_CORS_ORIGINS` | `http://localhost:8081,http://127.0.0.1:8081` | `analytics-service` |
| `GATEKEEPER_MANAGEMENT_URL` | `http://localhost:8081` | `smart-gateway-service` |

## Running Tests

Unit & WebMvc/Security tests (no external DB/Kafka/Redis required):
```bash
./api-management-service/mvnw -f api-management-service/pom.xml test -Dtest=RouteServiceTest,ManagementWebSecurityTest
./smart-gateway-service/mvnw -f smart-gateway-service/pom.xml test -Dtest=IdempotencyServiceTest,GatewayServiceTest
./analytics-service/mvnw -f analytics-service/pom.xml test -Dtest=AccessEventConsumerTest,AnalyticsServiceTest,AnalyticsWebSecurityTest
```
