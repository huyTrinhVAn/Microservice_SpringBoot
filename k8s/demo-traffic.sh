#!/usr/bin/env bash
# Generate some traffic through the gateway so the Grafana dashboard has data.
# Needs ./k8s/port-forward.sh running. Usage: ./k8s/demo-traffic.sh [orders]   (default 20)
set -euo pipefail
ORDERS="${1:-20}"
GW=http://localhost:8080
KC=http://localhost:8443

token() {
  curl -sf -X POST "$KC/realms/ecom-app/protocol/openid-connect/token" \
    -d client_id=oauth2-pkce -d grant_type=password -d username=user -d password=user |
    sed -E 's/.*"access_token":"([^"]+)".*/\1/'
}
TOKEN=$(token)
AUTH="Authorization: Bearer $TOKEN"
JSON="Content-Type: application/json"

# Make sure there are two products and a demo customer
if [ "$(curl -sf -H "$AUTH" $GW/api/products | grep -c '"id"' || true)" -eq 0 ]; then
  curl -sf -o /dev/null -H "$AUTH" -H "$JSON" -X POST $GW/api/products \
    -d '{"name":"Laptop","description":"Dell XPS","price":1500,"stockQuantity":100000,"category":"Electronics","imageUrl":"x"}'
  curl -sf -o /dev/null -H "$AUTH" -H "$JSON" -X POST $GW/api/products \
    -d '{"name":"Mouse","description":"Logitech","price":20,"stockQuantity":100000,"category":"Accessories","imageUrl":"y"}'
fi
USER_ID=$(curl -sf -H "$AUTH" $GW/api/users | grep -oE '"id":"[0-9a-f]{24}"' | head -1 | cut -d'"' -f4 || true)
if [ -z "$USER_ID" ]; then
  curl -sf -o /dev/null -H "$AUTH" -H "$JSON" -X POST $GW/api/users \
    -d '{"username":"demo","firstName":"Demo","lastName":"Customer","password":"secret","email":"demo@example.com"}'
  USER_ID=$(curl -sf -H "$AUTH" $GW/api/users | grep -oE '"id":"[0-9a-f]{24}"' | head -1 | cut -d'"' -f4)
fi
echo "Placing $ORDERS orders for user $USER_ID"

for i in $(seq 1 "$ORDERS"); do
  product=$(( (i % 2) + 1 ))
  # A failed request prints "x" and the loop goes on (e.g. while a service restarts)
  if curl -sf -o /dev/null -H "$AUTH" -H "$JSON" -H "X-User-ID: $USER_ID" -X POST $GW/api/cart \
       -d "{\"productId\":\"$product\",\"quantity\":$(( (i % 3) + 1 ))}" &&
     curl -sf -o /dev/null -H "$AUTH" -H "X-User-ID: $USER_ID" -X POST $GW/api/orders; then
    printf '.'
  else
    printf 'x'
  fi
  curl -sf -o /dev/null -H "$AUTH" $GW/api/products || true   # some read traffic too
  sleep 1
done
echo
echo "Done. Watch the result in Grafana: http://localhost:3000"
