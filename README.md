# E-commerce Microservices (Spring Boot + Kafka)

[![CI](https://github.com/huyTrinhVAn/Microservice_SpringBoot/actions/workflows/ci.yml/badge.svg)](https://github.com/huyTrinhVAn/Microservice_SpringBoot/actions/workflows/ci.yml)

An e-commerce backend made of independently deployable Spring Boot services behind an API gateway secured with
**Keycloak (OAuth2/JWT)**. Placing an order starts an **event pipeline on Kafka with Avro**. The order event is
ingested, enriched with customer and product data, and distributed to downstream consumers. It has retries and a
**dead-letter topic**.

Runs with **Docker Compose** (Spring Cloud: Eureka + Config Server) or on **Kubernetes** (Kubernetes-native:
Services, ConfigMaps, Secrets and probes replace Eureka and Config Server, see [k8s/README.md](k8s/README.md)).

## Architecture

```mermaid
flowchart LR
    client([Client]) -->|JWT| gw[API Gateway]
    kc[(Keycloak)] -. validates token .- gw

    gw --> product[product-service]
    gw --> user[user-service]
    gw --> order[order-service]

    order -->|REST| product
    order -->|REST| user
    user -->|Admin API| kc

    product --> pg[(PostgreSQL)]
    order --> pg
    user --> mongo[(MongoDB)]

    order -->|OrderCreatedEvent| created{{orders.created}}
    created --> enrich[enrichment-service]
    enrich -->|lookup| product
    enrich -->|lookup| user
    enrich -->|OrderEnrichedEvent| enriched{{orders.enriched}}
    enrich -. failed .-> dlt{{orders.created.DLT}}
    enriched --> notif[notification-service]
    sr[(Schema Registry)] -. Avro schemas .- created
```

| Service | Port | Responsibility | Storage |
|---|---|---|---|
| gateway | 8080 | Entry point, JWT validation, routing, circuit breaker | – |
| product-service | 8081 | Product catalogue | PostgreSQL |
| user-service | 8082 | User profiles, creates users in Keycloak | MongoDB |
| order-service | 8083 | Cart and orders, publishes `OrderCreatedEvent` | PostgreSQL |
| enrichment-service | 8086 | Enriches order events, retries, dead-letter topic | – |
| notification-service | 8084 | Consumes `OrderEnrichedEvent`, sends the confirmation | – |
| eureka / config-server | 8761 / 8888 | Discovery and config. **Docker Compose only** | – |

## Tech stack

**Java 21, Spring Boot 4, Spring Cloud 2025** · Spring Cloud Gateway, Resilience4j · **Kafka, Spring Kafka,
Spring Cloud Stream, Avro + Confluent Schema Registry** · Keycloak (OAuth2/JWT) · PostgreSQL (JPA), MongoDB ·
JUnit 5, Mockito, **Testcontainers** · Docker, **Kubernetes (Kustomize)**, GitHub Actions ·
**Prometheus, Grafana, Loki, Alloy**, Micrometer, Zipkin, Kafka UI

## Event pipeline: ingest → enrich → distribute

```
order-service ──OrderCreatedEvent──► [orders.created] ──► enrichment-service ──OrderEnrichedEvent──► [orders.enriched] ──► notification-service
                                                              │ + customer (user-service)
                                                              │ + product name/category (product-service)
                                                              └── failures ──► [orders.created.DLT]
```

Error handling in [`enrichment-service`](enrichment/src/main/java/com/ecommerce/enrichment/kafka/KafkaErrorHandlingConfig.java)
uses Spring Kafka's `DefaultErrorHandler` and `DeadLetterPublishingRecoverer`:

| Failure | Handling |
|---|---|
| Transient: service down, HTTP 5xx, timeout | Retry with back-off (1s, 2s, 4s), then DLT |
| Permanent: product or user not found (4xx) | DLT immediately, no retries |
| Poison pill: bytes that aren't valid Avro | DLT with the original bytes, consumer keeps going |
| Schema Registry unavailable | Long back-off (~5 min) instead of DLT, because the record is valid |

The last row comes from a real incident on Kubernetes. Spring Kafka treats every deserialization error as a poison pill,
so valid orders were dead-lettered while Schema Registry restarted.
[`FailureClassifier`](enrichment/src/main/java/com/ecommerce/enrichment/kafka/FailureClassifier.java) now checks the
root cause and retries those orders.

**Avro contracts:**
- Each event schema (`.avsc`) is owned by its producer. Consumers keep an identical copy, which CI checks.
  Java classes are generated at build time.
- A compatibility test fails the build unless the schema stays **FULL_TRANSITIVE** compatible with every released
  version, so producers and consumers can be deployed in any order.
- Events are keyed by `orderId`, so all events of one order stay in order. Each event carries an `eventId` so
  consumers can de-duplicate.

## Observability (Kubernetes)

```mermaid
flowchart LR
    apps[services<br/>/actuator/prometheus] --> prom[(Prometheus)]
    kexp[kafka-exporter<br/>consumer lag] --> prom
    pods[pod logs] --> alloy[Alloy] --> loki[(Loki)]
    prom --> graf[Grafana]
    loki --> graf
```

![Grafana dashboard](docs/images/grafana-dashboard.png)

One provisioned Grafana dashboard ([`ecommerce.json`](k8s/observability/grafana/ecommerce.json)) shows:

- **Pipeline:** orders enriched, dead-lettered by reason, failed attempts by root cause, enrichment p50/p95, and consumer lag
  per group. Business metrics come from Micrometer in enrichment-service; lag comes from kafka-exporter.
- **Services:** HTTP rate, p95 latency, 5xx errors, JVM heap, and scrape targets up.
- **Logs:** warnings and errors from every pod, plus the pipeline log lines, via Loki.

Prometheus finds pods through the Kubernetes API, with read access to pods in this namespace only, and scrapes the
ones annotated `prometheus.io/scrape`. The gateway serves actuator on a separate port (9091) that its Service doesn't
expose, so metrics aren't public.

The stack is an optional add-on (~1 GB RAM): `kubectl apply -k k8s/observability`, then `./k8s/port-forward.sh` and
open http://localhost:3000. `./k8s/demo-traffic.sh 30` places orders so the charts have data.

## Getting started

**Docker Compose** (≈ 8 GB RAM for Docker):

```bash
cp .env.example .env
docker compose up -d --build
docker exec -i keycloak bash < keycloak/setup-realm.sh    # one-off: Keycloak realm
```

**Kubernetes (minikube):**

```bash
minikube start -p ecommerce --driver=docker --memory=6144 --cpus=6
./k8s/build-images.sh && kubectl apply -k k8s    # realm is imported automatically
kubectl apply -k k8s/observability               # optional: Prometheus, Grafana, Loki
./k8s/port-forward.sh                            # gateway :8080, Keycloak :8443, Kafka UI :8090, Grafana :3000
```

**Try it** (same for both):

```bash
TOKEN=$(curl -s -X POST http://localhost:8443/realms/ecom-app/protocol/openid-connect/token \
  -d client_id=oauth2-pkce -d grant_type=password -d username=user -d password=user | jq -r .access_token)
H="Authorization: Bearer $TOKEN"

curl -X POST localhost:8080/api/products -H "$H" -H "Content-Type: application/json" \
  -d '{"name":"Laptop","price":1500,"stockQuantity":10,"category":"Electronics"}'
curl -X POST localhost:8080/api/users -H "$H" -H "Content-Type: application/json" \
  -d '{"username":"alice","firstName":"Alice","lastName":"Nguyen","password":"secret","email":"alice@example.com"}'
curl localhost:8080/api/users -H "$H"                                    # copy alice's id

curl -X POST localhost:8080/api/cart -H "$H" -H "X-User-ID: <id>" -H "Content-Type: application/json" \
  -d '{"productId":"1","quantity":2}'
curl -X POST localhost:8080/api/orders -H "$H" -H "X-User-ID: <id>"
# → notification logs: "Sending order confirmation to alice@example.com (Alice Nguyen): order 1 [2 x Laptop] total 3000.00"
```

Kafka UI (http://localhost:8090) shows topics, Avro messages, schemas and the DLT. Keycloak admin is at
http://localhost:8443 (admin/admin). With Compose there are also Eureka (:8761), Zipkin (:9411) and pgAdmin (:5050).

## Testing and CI

Tests run **without the rest of the stack**. Real Kafka and PostgreSQL start on demand with Testcontainers.

- **Unit:** pricing and order totals, enrichment, failure classification.
- **Integration (real Kafka):** order HTTP → DB → Kafka, and the enrichment pipeline: happy path,
  retry → success, retries exhausted → DLT, not found → DLT, poison pill → DLT.
- **Contract:** Avro schema compatibility against released versions.

[GitHub Actions](.github/workflows/ci.yml) checks schema copies, renders the k8s manifests, then tests and
builds a Docker image for every service in parallel.

## Project structure

```
gateway/ product/ user/ order/      core services
enrichment/ notification/           event pipeline
configserver/ eureka/ keycloak/     Docker Compose platform
k8s/                                Kubernetes manifests (Kustomize), see k8s/README.md
ecom-application/                   earlier monolith (not part of the stack)
```

## Roadmap

- [x] Kafka + Avro + Schema Registry, schema compatibility tests
- [x] Enrichment pipeline with retries and dead-letter topic
- [x] Kubernetes-native deployment
- [x] Observability on Kubernetes: Prometheus, Grafana (pipeline and service dashboard), Loki for logs
- [ ] Alerts (e.g. DLT rate > 0, consumer lag growing)
- [ ] DLT replay tool
- [ ] Kubernetes in CI (kind smoke test), images on GHCR
