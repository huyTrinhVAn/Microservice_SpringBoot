#!/usr/bin/env bash
# Build the application images straight into minikube's Docker daemon (no registry needed).
# Usage: ./k8s/build-images.sh [service...]     e.g. ./k8s/build-images.sh enrichment notification
set -euo pipefail
cd "$(dirname "$0")/.."

# Point the docker CLI at the Docker daemon inside minikube (profile "ecommerce" by default)
PROFILE="${MINIKUBE_PROFILE:-ecommerce}"
eval "$(minikube -p "$PROFILE" docker-env --shell bash)"

declare -A IMAGES=(
  [gateway]=ecommerce/gateway
  [product]=ecommerce/product-service
  [user]=ecommerce/user-service
  [order]=ecommerce/order-service
  [enrichment]=ecommerce/enrichment-service
  [notification]=ecommerce/notification-service
)

services=("$@")
[ ${#services[@]} -eq 0 ] && services=(gateway product user order enrichment notification)

for svc in "${services[@]}"; do
  echo ">>> Building ${IMAGES[$svc]}:dev from ./$svc"
  DOCKER_BUILDKIT=1 docker build -t "${IMAGES[$svc]}:dev" "./$svc"
done

echo "Done. Restart running pods to pick up new images:"
echo "  kubectl -n ecommerce rollout restart deployment"
