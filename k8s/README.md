# Running on Kubernetes

The same services that run with Docker Compose, deployed to a local Kubernetes cluster
(minikube) the **Kubernetes-native** way: Kubernetes itself provides service discovery,
configuration, secrets, health checking and self-healing, so **Eureka and Config Server are not deployed**.

## Docker Compose vs Kubernetes

| Concern | Docker Compose | Kubernetes |
|---|---|---|
| Service discovery / load balancing | Eureka + Spring Cloud LoadBalancer (`lb://PRODUCT-SERVICE`) | `Service` + cluster DNS (`http://product-service:8081`), kube-proxy balances across **ready** pods |
| Configuration | Spring Cloud Config Server | `ConfigMap` per service, mounted as `application-k8s.yml` ([`apps/config/`](apps/config)) |
| Credentials | `.env` file | `Secret` (from `secretGenerator`) injected as env vars |
| Health / restarts | `depends_on` + healthchecks | startup, liveness and readiness probes on Spring Boot Actuator health groups |
| Keycloak realm | `keycloak/setup-realm.sh` (imperative) | `--import-realm` from a ConfigMap (declarative) |
| Kafka | ZooKeeper + broker | single-node **KRaft** broker (no ZooKeeper) |
| Logs | files + stdout | stdout only (`kubectl logs`) |

The application code is the same for both. Only a few things are configurable:
- the gateway route URIs (`gateway.routes.*`)
- the order-service client URLs (`clients.*`), and whether calls go through Spring Cloud LoadBalancer
  (`clients.load-balanced`)

## Layout

```
k8s/
├── kustomization.yaml    # entry point: namespace, resources, ConfigMap/Secret generators, image tags
├── namespace.yaml        # namespace "ecommerce"
├── infra/                # PostgreSQL, MongoDB (StatefulSets + PVCs), Kafka (KRaft),
│                         # Schema Registry, Keycloak (+ realm JSON), Kafka UI
├── apps/                 # Deployment + Service for gateway, product, user, order, enrichment, notification
│   └── config/           # Spring config per service for the "k8s" profile
├── observability/        # Prometheus (+RBAC), kafka-exporter, Loki + Alloy, Grafana (+ dashboard JSON)
├── build-images.sh       # builds the app images inside minikube's Docker daemon
└── port-forward.sh       # exposes gateway, Keycloak, Kafka UI, Grafana and Prometheus on localhost
```

## Run it

**Prerequisites:** Docker Desktop, [minikube](https://minikube.sigs.k8s.io/), `kubectl`.
The whole stack needs about 5–6 GB of RAM, so stop Docker Compose first (`docker compose stop`).

```bash
# 1. Start a cluster (a dedicated profile so it doesn't affect other minikube clusters)
minikube start -p ecommerce --driver=docker --memory=6144 --cpus=6

# 2. Build the 6 application images inside minikube (no registry needed)
./k8s/build-images.sh

# 3. Deploy everything
kubectl apply -k k8s
kubectl -n ecommerce get pods -w        # wait until all pods are READY 1/1 (a few minutes)

# 4. Expose gateway (8080), Keycloak (8443), Kafka UI (8090), Grafana (3000), Prometheus (9090)
./k8s/port-forward.sh
```

Then use the same API calls as in the [main README](../README.md#try-the-api). Get a token from
`http://localhost:8443/...`, call the gateway on `http://localhost:8080/api/...`, and watch the
`orders.created` topic in Kafka UI at http://localhost:8090.

> Keycloak must be reached as **http://localhost:8443**. That URL is the token issuer the gateway
> trusts (`KC_HOSTNAME` in [`infra/keycloak.yaml`](infra/keycloak.yaml)), while pods talk to
> Keycloak internally on `http://keycloak:8080`.

## Everyday commands

```bash
kubectl -n ecommerce get pods                              # status
kubectl -n ecommerce logs deploy/order-service -f          # logs
kubectl -n ecommerce logs deploy/enrichment-service -f      # watch orders being enriched / retried
kubectl -n ecommerce logs deploy/notification-service | grep "Sending order confirmation"
kubectl -n ecommerce scale deploy/product-service --replicas=2    # scale out; the Service balances
kubectl -n ecommerce rollout restart deploy/order-service  # restart (e.g. after ./k8s/build-images.sh order)
kubectl -n ecommerce delete pod -l app=order-service       # self-healing: the Deployment recreates it

kubectl delete -k k8s                # remove the app (PVCs keep data: kubectl -n ecommerce delete pvc --all)
minikube stop -p ecommerce           # stop the cluster
```

Changing a file in `apps/config/` and re-running `kubectl apply -k k8s` creates a new ConfigMap name
(content hash), which rolls the matching Deployment automatically.

## Design notes

- **Probes.** The startup probe gives Spring Boot up to 5 minutes to start on a small cluster before the liveness probe takes over.
  Probes use `timeoutSeconds: 5` and a tolerant liveness `failureThreshold`, because with the default 1s timeout a busy
  node makes JVMs look dead, and the restarts load the node even more (a restart storm, seen here when all pods started at once).
  Readiness includes the database (`readinessState,db` / `mongo`), so a pod only receives traffic once it can serve it.
  The gateway allows `/actuator/health/**` without a token so probes work.
- **Resources.** Every container has requests and limits. The JVM sizes its heap from the limit (`-XX:MaxRAMPercentage=75`).
- **`enableServiceLinks: false`.** Without it, Kubernetes injects env vars like `KAFKA_PORT=tcp://…` for every Service,
  and the Kafka and Confluent images treat those as broker settings and fail to start.
- **Schema Registry host name = pod IP** (Downward API). A fixed name makes two pods advertise the same URL
  during a rolling update, and leader election fails with "multiple members advertising the same URL".
- **Cheap probes.** MongoDB is probed with `tcpSocket`, not `mongosh --eval ping`. On a busy node each `mongosh`
  (a Node.js app) outlived its probe timeout, kept running, and over a hundred piled up. That starved the CPU and
  caused the restart storm above. `kubectl top`/`top` inside the node pointed straight at it.
- **Rollouts on a small cluster.** App Deployments use `maxSurge: 0`, so a rollout replaces pods one at a time
  instead of doubling the number of JVMs. The JVMs use `-XX:TieredStopAtLevel=1 -XX:+UseSerialGC` to cut startup CPU
  (dev only).
- **StatefulSet stuck on a broken pod.** A StatefulSet won't roll a pod that isn't Ready, so after fixing the Mongo probe
  `mongo-0` had to be deleted by hand to pick up the new spec.
- **Secrets** in `kustomization.yaml` are local dev values. A real cluster would use External Secrets or Sealed Secrets.
- **Observability.** Pods opt in to scraping with `prometheus.io/scrape|port|path` annotations. Prometheus discovers
  them with `kubernetes_sd_configs` and a namespace-scoped `Role` (read pods only). Alloy reads pod logs through the
  API (`pods/log`), so no hostPath mounts are needed, and turns the Spring log level into a Loki label. Grafana
  datasources and the dashboard are provisioned from ConfigMaps, so a fresh cluster comes up with them ready.
- **Not deployed on Kubernetes:** Eureka and Config Server (replaced, see above), RabbitMQ (only used by Spring Cloud Bus for
  config refresh), Zipkin and pgAdmin (to save memory).
