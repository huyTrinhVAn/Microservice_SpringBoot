# E-commerce Microservices (Spring Boot + Kafka)

[![CI](https://github.com/huyTrinhVAn/Microservice_SpringBoot/actions/workflows/ci.yml/badge.svg)](https://github.com/huyTrinhVAn/Microservice_SpringBoot/actions/workflows/ci.yml)

A small e-commerce backend split into independently deployable Spring Boot services.
Users browse products, add them to a cart and place orders. Placing an order starts an
**event pipeline on Kafka (Avro)**: the order event is *ingested*, *enriched* with customer and product data,
and *distributed* to downstream consumers. Failed events go to a **dead-letter topic** after retries.
Everything sits behind an API gateway secured with **Keycloak (OAuth2 / JWT)**.

It runs two ways:
- **Docker Compose:** the classic Spring Cloud setup, with Eureka for discovery and Config Server for configuration.
- **Kubernetes:** Kubernetes-native. Services, DNS, ConfigMaps, Secrets and probes replace Eureka and
  Config Server. See [k8s/README.md](k8s/README.md).

## Architecture

```mermaid
flowchart LR
    client([Client]) -->|JWT| gw[API Gateway<br/>Spring Cloud Gateway]
    kc[(Keycloak)] -. validates token .- gw

    gw --> product[product-service]
    gw --> user[user-service]
    gw --> order[order-service]

    order -->|REST, load-balanced| product
    order -->|REST, load-balanced| user
    user -->|Admin API: create users| kc

    product --> pg[(PostgreSQL)]
    order --> pg
    user --> mongo[(MongoDB)]

    order -->|OrderCreatedEvent<br/>Avro| created{{orders.created}}
    created --> enrich[enrichment-service]
    enrich -->|lookup| product
    enrich -->|lookup| user
    enrich -->|OrderEnrichedEvent<br/>Avro| enriched{{orders.enriched}}
    enrich -. failed after retries .-> dlt{{orders.created.DLT}}
    enriched --> notif[notification-service]
    sr[(Schema Registry)] -. schemas .- created

    subgraph platform [Platform services: Docker Compose only]
        eureka[Eureka<br/>service discovery]
        config[Config Server<br/>centralised config]
        rabbit[RabbitMQ<br/>Spring Cloud Bus]
    end
```

On Kubernetes the "platform services" box is replaced by Kubernetes itself: `Service` + DNS for discovery,
`ConfigMap` / `Secret` for configuration.

| Service | Port | Responsibility | Storage |
|---|---|---|---|
| **gateway** | 8080 | Single entry point, JWT validation, routing via Eureka, circuit breaker | – |
| **product-service** | 8081 | Product catalogue CRUD and search | PostgreSQL (`productdb`) |
| **user-service** | 8082 | User profiles, creates matching users in Keycloak | MongoDB |
| **order-service** | 8083 | Cart, order placement, publishes `OrderCreatedEvent` | PostgreSQL (`orderdb`) |
| **enrichment-service** | 8086 | Consumes `OrderCreatedEvent`, adds customer and product details, publishes `OrderEnrichedEvent`. Retries and dead-letter topic | – |
| **notification-service** | 8084 | Consumes `OrderEnrichedEvent`, sends the order confirmation | – |
| **config-server** | 8888 | Serves each service's config (`configserver/src/main/resources/config`). Docker Compose only | – |
| **eureka** | 8761 | Service registry for client-side load balancing. Docker Compose only | – |

## Tech stack

| Area | Technologies |
|---|---|
| Language / framework | Java 21, Spring Boot 4, Spring Cloud 2025 |
| Microservice patterns | Spring Cloud Gateway (WebFlux), Netflix Eureka, Spring Cloud Config, Spring Cloud LoadBalancer, Resilience4j circuit breaker, Spring Cloud Bus (RabbitMQ) |
| Messaging | Apache Kafka, Spring Kafka (retries, dead-letter topic), Spring Cloud Stream, **Apache Avro + Confluent Schema Registry** |
| Security | Keycloak 26, OAuth2 Resource Server, JWT |
| Data | PostgreSQL 14 (Spring Data JPA / Hibernate), MongoDB (Spring Data MongoDB) |
| Observability | Spring Boot Actuator, Micrometer (Prometheus endpoint), Micrometer Tracing (Brave) → Zipkin, Kafka UI |
| Testing | JUnit 5, Mockito, AssertJ, Spring Boot Test / MockMvc, **Testcontainers** (PostgreSQL, Kafka) |
| Delivery | Docker (multi-stage builds), Docker Compose, **Kubernetes** (minikube, Kustomize, StatefulSets, ConfigMaps/Secrets, probes), GitHub Actions |

## Event pipeline: ingest → enrich → distribute

```
order-service ──OrderCreatedEvent──► [orders.created] ──► enrichment-service ──OrderEnrichedEvent──► [orders.enriched] ──► notification-service
                                                              │  + customer (user-service)
                                                              │  + product name / category (product-service)
                                                              └── failures ──► [orders.created.DLT]
```

1. **Ingest.** `order-service` publishes `OrderCreatedEvent` when an order is placed.
2. **Enrich.** [`enrichment-service`](enrichment) looks up the customer and each product (once per distinct product)
   and builds an `OrderEnrichedEvent`.
3. **Distribute.** The enriched event goes to `orders.enriched`. `notification-service` uses it to send the
   confirmation without any further lookups, and other consumers (analytics, reporting…) can subscribe too.

### Failure handling

The enrichment consumer uses Spring Kafka's `DefaultErrorHandler` + `DeadLetterPublishingRecoverer`
([`KafkaErrorHandlingConfig`](enrichment/src/main/java/com/ecommerce/enrichment/kafka/KafkaErrorHandlingConfig.java)):

| Failure | Example | Handling |
|---|---|---|
| Transient | product-service down, HTTP 5xx, timeout | Retried with exponential back-off (1s, 2s, 4s). If it still fails, the record goes to the DLT |
| Permanent | product or user not found (HTTP 4xx) | Straight to the DLT, no pointless retries |
| Poison pill | bytes that aren't valid Avro | `ErrorHandlingDeserializer` → DLT with the original bytes, so the consumer is never blocked |
| Schema Registry unavailable | registry restarting while a record is read or the enriched event is written | Long back-off (2s → 30s, ~5 min): the record is valid, so it waits instead of being dead-lettered |

The last row came from a real incident on Kubernetes. Spring Kafka treats *every* deserialization error as a
poison pill, so while Schema Registry was restarting, valid orders went to the DLT.
[`FailureClassifier`](enrichment/src/main/java/com/ecommerce/enrichment/kafka/FailureClassifier.java) now looks at
the root cause and tells "registry unreachable" (retry) apart from "bytes are garbage" (dead-letter).

Dead-lettered records keep their key and carry headers (`kafka_dlt-exception-message`, `-cause-fqcn`,
`-original-topic`, `-original-offset`…) so they can be inspected in Kafka UI and replayed. The offset is only
committed after the enriched event has been acknowledged by the broker (`acks=all`, idempotent producer),
so a crash never loses an order.

### Avro contracts

- **Schema-first.** Each event has an `.avsc` owned by its producer:
  [`OrderCreatedEvent`](order/src/main/avro/OrderCreatedEvent.avsc) (order-service) and
  [`OrderEnrichedEvent`](enrichment/src/main/avro/OrderEnrichedEvent.avsc) (enrichment-service).
  Consumers keep an identical copy (CI checks this), and Java classes are generated at build time,
  so producer and consumer can't drift apart silently.
- **Schema Registry.** `KafkaAvroSerializer` registers the schema and sends only a 4-byte schema id with each message.
  The consumer looks the schema up and deserializes into the generated class.
- **Safe evolution.** A schema compatibility test in each producer (e.g.
  [`OrderCreatedEventSchemaCompatibilityTest`](order/src/test/java/com/ecommerce/order/events/OrderCreatedEventSchemaCompatibilityTest.java))
  fails the build if the schema stops being **FULL_TRANSITIVE compatible** with every released version
  in `avro-history/`. That means new consumers can read old events and old consumers can read new ones,
  so services can be deployed in any order.
- **Ordering and idempotency.** Messages are keyed by `orderId`, so all events of one order go to the same
  partition and stay in order. Each event carries a unique `eventId` so consumers can de-duplicate,
  and `OrderEnrichedEvent.sourceEventId` links back to the event it was derived from.

## Getting started

You can run the stack with **Docker Compose** (below) or on **Kubernetes** ([k8s/README.md](k8s/README.md)).

### Option A: Docker Compose

**Prerequisites:** Docker Desktop (≈ 8 GB RAM for the full stack). To run tests outside Docker you also need JDK 21.

```bash
# 1. Configure environment (local defaults, no secrets)
cp .env.example .env

# 2. Build and start everything (first build takes a few minutes)
docker compose up -d --build

# 3. One-off: create the Keycloak realm, client, roles and service account
docker exec -i keycloak bash < keycloak/setup-realm.sh
```

### Option B: Kubernetes (minikube)

```bash
minikube start -p ecommerce --driver=docker --memory=6144 --cpus=6
./k8s/build-images.sh            # build app images inside minikube
kubectl apply -k k8s             # deploy infrastructure + services (namespace "ecommerce")
./k8s/port-forward.sh            # gateway :8080, Keycloak :8443, Kafka UI :8090
```

The Keycloak realm is imported automatically, so the setup script is not needed.
Details and design notes: [k8s/README.md](k8s/README.md).

### Try the API

The calls below work the same for both options. All `/api/**` calls go through the gateway and need a token:

```bash
TOKEN=$(curl -s -X POST http://localhost:8443/realms/ecom-app/protocol/openid-connect/token \
  -d client_id=oauth2-pkce -d grant_type=password -d username=user -d password=user | jq -r .access_token)

# Create a product
curl -X POST http://localhost:8080/api/products -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"name":"Laptop","description":"Dell XPS","price":1500,"stockQuantity":10,"category":"Electronics","imageUrl":"x"}'

# Create a user (also created in Keycloak); note the returned id
curl -X POST http://localhost:8080/api/users -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"username":"alice","firstName":"Alice","lastName":"Nguyen","password":"secret","email":"alice@example.com"}'
curl http://localhost:8080/api/users -H "Authorization: Bearer $TOKEN"

# Add to cart and place an order (X-User-ID = id of the user above)
curl -X POST http://localhost:8080/api/cart -H "Authorization: Bearer $TOKEN" -H "X-User-ID: <userId>" \
  -H "Content-Type: application/json" -d '{"productId":"1","quantity":2}'
curl -X POST http://localhost:8080/api/orders -H "Authorization: Bearer $TOKEN" -H "X-User-ID: <userId>"

# See the event being consumed
docker logs notification-service | grep "Sending order confirmation"
```

| Endpoint | Methods |
|---|---|
| `/api/products` | `GET`, `POST`, `GET /{id}`, `PUT /{id}`, `DELETE /{id}`, `GET /search?keyword=` |
| `/api/users` | `GET`, `POST`, `GET /{id}`, `PUT /{id}` |
| `/api/cart` | `GET`, `POST`, `DELETE /items/{productId}` |
| `/api/orders` | `POST` |

### Dashboards

For Docker Compose. On Kubernetes only Keycloak and Kafka UI are exposed, via `./k8s/port-forward.sh`.

| Tool | URL | Login |
|---|---|---|
| Eureka | http://localhost:8761 | – |
| Keycloak admin | http://localhost:8443 | admin / admin |
| Kafka UI (topics, Avro messages, schemas) | http://localhost:8090 | – |
| Schema Registry API | http://localhost:8085/subjects | – |
| Zipkin | http://localhost:9411 | – |
| RabbitMQ | http://localhost:15672 | guest / guest |
| pgAdmin | http://localhost:5050 | – |

## Testing and CI

Every service's tests run **without the rest of the stack**. Config Server and Eureka are disabled in tests,
and real PostgreSQL and Kafka are started on demand with Testcontainers (Docker required).

```bash
cd order && ./mvnw verify       # unit + integration + schema compatibility tests
```

- **Unit tests** (Mockito): cart pricing, order totals, stock and user validation, event contents.
- **Integration tests** (Testcontainers): HTTP → PostgreSQL → Kafka (Avro) for order-service,
  Kafka → consumer for notification-service, and the whole enrichment pipeline against a real broker:
  happy path, retry then success, retries exhausted → DLT, not found → DLT without retries, poison pill → DLT.
- **Contract test:** Avro schema compatibility against all released versions.

[GitHub Actions](.github/workflows/ci.yml) runs on every pull request and push to `main`:
1. Checks that consumer copies of the Avro schema match the producer's.
2. Renders the Kubernetes manifests (`kubectl kustomize k8s`) to catch broken YAML.
3. Builds and tests every service in parallel.
4. Builds every Docker image.

## Project structure

```
├── configserver/        Spring Cloud Config Server (+ per-service config files)
├── eureka/              Service registry
├── gateway/             API gateway, security, routing
├── product/             product-service
├── user/                user-service
├── order/               order-service (Avro schema owner)
├── enrichment/          enrichment-service: Kafka enrichment pipeline, retries + DLT
├── notification/        notification-service (consumes enriched events)
├── keycloak/            Realm bootstrap script (Docker Compose)
├── k8s/                 Kubernetes manifests (Kustomize) + scripts, see k8s/README.md
├── ecom-application/    Earlier monolithic version + observability experiments (not part of the stack)
├── docker-compose.yml   Full local environment
└── .github/workflows/   CI pipeline
```

## Roadmap

- [x] **Kubernetes:** Kubernetes-native deployment (Kustomize, minikube), probes, ConfigMaps and Secrets
- [ ] Kubernetes: deploy to a kind cluster in CI and run a smoke test; push images to GHCR
- [ ] Kubernetes: Ingress / Gateway API instead of port-forward, HorizontalPodAutoscaler
- [ ] Kafka error handling: retries and a dead-letter topic
- [ ] Database migrations with Flyway instead of `ddl-auto`
- [ ] Prometheus + Grafana dashboards wired into the main stack
