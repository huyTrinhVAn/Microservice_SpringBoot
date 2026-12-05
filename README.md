# E-commerce Microservices (Spring Boot + Kafka)

[![CI](https://github.com/huyTrinhVAn/Microservice_SpringBoot/actions/workflows/ci.yml/badge.svg)](https://github.com/huyTrinhVAn/Microservice_SpringBoot/actions/workflows/ci.yml)

E-commerce backend built from Spring Boot microservices. Placing an order starts a Kafka event pipeline
(**ingest → enrich → distribute**) with Avro schemas, retries and a dead-letter topic. Runs on Docker Compose or
Kubernetes, with Prometheus, Grafana and Loki for monitoring.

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

| Service | Port | Role |
|---|---|---|
| gateway | 8080 | Entry point, JWT validation, routing, circuit breaker |
| product-service | 8081 | Product catalogue (PostgreSQL) |
| user-service | 8082 | Users (MongoDB), synced to Keycloak |
| order-service | 8083 | Cart and orders (PostgreSQL), publishes `OrderCreatedEvent` |
| enrichment-service | 8086 | Adds customer and product data, retries, dead-letter topic |
| notification-service | 8084 | Sends the order confirmation |

**Tech:** Java 21 · Spring Boot 4 · Spring Cloud (Gateway, Eureka, Config) · Resilience4j · Keycloak ·
Kafka · Spring Kafka · Avro + Schema Registry · PostgreSQL · MongoDB · JUnit 5 · Testcontainers · Docker ·
Kubernetes (Kustomize) · GitHub Actions · Prometheus · Grafana · Loki

## Event pipeline

```
order-service ──► [orders.created] ──► enrichment-service ──► [orders.enriched] ──► notification-service
                                         + customer, product data
                                         └── failures ──► [orders.created.DLT]
```

| Failure | Handling |
|---|---|
| Service down / timeout | Retry 1s, 2s, 4s, then DLT |
| Product or user not found | DLT immediately |
| Invalid message (poison pill) | DLT, consumer keeps going |
| Schema Registry down | Wait and retry (~5 min), no DLT |

- Avro schemas are owned by each producer. A compatibility test and a CI check keep producers and consumers in sync.
- Events are keyed by `orderId` and carry an `eventId` for de-duplication.

## Observability

```mermaid
flowchart LR
    apps[services] -->|metrics| prom[(Prometheus)]
    kexp[kafka-exporter] -->|consumer lag| prom
    logs[pod logs] --> alloy[Alloy] --> loki[(Loki)]
    prom --> graf[Grafana]
    loki --> graf
```

![Grafana dashboard](docs/images/grafana-dashboard.png)

The dashboard shows orders enriched, dead-lettered messages, failures by cause, consumer lag, HTTP and JVM metrics,
and logs.

## Run it

**Docker Compose**

```bash
cp .env.example .env
docker compose up -d --build
docker exec -i keycloak bash < keycloak/setup-realm.sh
```

**Kubernetes (minikube)**, details in [k8s/README.md](k8s/README.md)

```bash
minikube start -p ecommerce --driver=docker --memory=6144 --cpus=6
./k8s/build-images.sh && kubectl apply -k k8s
kubectl apply -k k8s/observability     # optional, ~1 GB RAM
./k8s/port-forward.sh                  # API :8080, Keycloak :8443, Grafana :3000
./k8s/demo-traffic.sh 30               # place some orders
```

**Try the API**

```bash
TOKEN=$(curl -s -X POST localhost:8443/realms/ecom-app/protocol/openid-connect/token \
  -d client_id=oauth2-pkce -d grant_type=password -d username=user -d password=user | jq -r .access_token)
H="Authorization: Bearer $TOKEN"

curl -X POST localhost:8080/api/products -H "$H" -H "Content-Type: application/json" \
  -d '{"name":"Laptop","price":1500,"stockQuantity":10,"category":"Electronics"}'
curl -X POST localhost:8080/api/users -H "$H" -H "Content-Type: application/json" \
  -d '{"username":"alice","firstName":"Alice","lastName":"Nguyen","password":"secret","email":"alice@example.com"}'
curl -X POST localhost:8080/api/cart -H "$H" -H "X-User-ID: <alice-id>" -H "Content-Type: application/json" \
  -d '{"productId":"1","quantity":2}'
curl -X POST localhost:8080/api/orders -H "$H" -H "X-User-ID: <alice-id>"
```

## Tests and CI

- Unit tests (Mockito), integration tests against real Kafka and PostgreSQL (Testcontainers), and Avro schema
  compatibility tests.
- The enrichment pipeline is tested end to end: success, retry, DLT and poison pill.
- [GitHub Actions](.github/workflows/ci.yml) builds and tests every service, builds the Docker images, and checks the
  Avro schemas and Kubernetes manifests.

## Project structure

```
gateway/ product/ user/ order/      core services
enrichment/ notification/           event pipeline
configserver/ eureka/ keycloak/     Docker Compose platform
k8s/                                Kubernetes manifests + observability
```
