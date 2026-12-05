#!/usr/bin/env bash
# Expose the cluster services on localhost (Ctrl+C to stop).
#   http://localhost:8080  gateway (API)
#   http://localhost:8443  Keycloak (must be this exact URL: it is the token issuer)
#   http://localhost:8090  Kafka UI
#   http://localhost:3000  Grafana (dashboards + logs)
#   http://localhost:9090  Prometheus
set -uo pipefail
NS=ecommerce
kubectl -n $NS port-forward svc/gateway 8080:8080 &
kubectl -n $NS port-forward svc/keycloak 8443:8080 &
kubectl -n $NS port-forward svc/kafka-ui 8090:8080 &
kubectl -n $NS port-forward svc/grafana 3000:3000 &
kubectl -n $NS port-forward svc/prometheus 9090:9090 &
trap 'kill $(jobs -p) 2>/dev/null' EXIT INT TERM
wait
