#!/bin/bash
# Tạo realm ecom-app cho Keycloak local. Chạy: docker exec -i keycloak bash < keycloak/setup-realm.sh
KC=/opt/keycloak/bin/kcadm.sh
set -e
$KC config credentials --server http://localhost:8080 --realm master --user admin --password admin
$KC get realms/ecom-app >/dev/null 2>&1 || $KC create realms -s realm=ecom-app -s enabled=true
# Client oauth2-pkce (UUID khớp keycloak.admin.client-uid trong user-service-docker.yml)
$KC get clients/badb78e2-a572-470d-82a3-89ab440aa8a7 -r ecom-app >/dev/null 2>&1 || \
  $KC create clients -r ecom-app -s id=badb78e2-a572-470d-82a3-89ab440aa8a7 -s clientId=oauth2-pkce \
    -s publicClient=true -s directAccessGrantsEnabled=true -s standardFlowEnabled=true \
    -s 'redirectUris=["*"]' -s 'webOrigins=["*"]' -s 'attributes={"pkce.code.challenge.method":"S256"}'
for r in USER PRODUCT ORDER; do
  $KC create clients/badb78e2-a572-470d-82a3-89ab440aa8a7/roles -r ecom-app -s name=$r 2>/dev/null || true
done
# Tài khoản service user/user để user-service gọi Admin API
$KC create users -r ecom-app -s username=user -s enabled=true -s email=user@example.com \
  -s firstName=Service -s lastName=Account -s emailVerified=true 2>/dev/null || true
$KC set-password -r ecom-app --username user --new-password user
$KC add-roles -r ecom-app --uusername user --cclientid realm-management --rolename manage-users --rolename view-clients --rolename view-users
$KC add-roles -r ecom-app --uusername user --cclientid oauth2-pkce --rolename USER --rolename PRODUCT --rolename ORDER
echo "Keycloak realm ecom-app ready"
