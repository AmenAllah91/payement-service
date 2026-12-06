#!/usr/bin/env bash
SERVICE_NAME='payment-service'
VAULT_FIELDS='
APP_CLIENT_SECRET:client_secret
APP_PG_USERNAME:db_user
APP_PG_PASSWORD:db_password
APP_PG_URL:db_url
APP_KC_HOST:keycloak_host
APP_FRONTEND_URL:frontend_url
PAYMENT_WEBHOOK_URL:webhook_url
PAYMENT_FLOUCI_BASEURL:flouci_url
PAYMENT_DOCUMENT_URL:document_url
PAYMENT_NOTIFICATION_URL:notification_url
PAYMENT_YOSALES_URL:yosales_url
PAYMENT_ALLOWED_CLIENTS:allowed_clients
'

set -eu
set +x
umask 077

DEPLOY_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "$DEPLOY_DIR" in
    /tmp/jenkins-payment-service.????????) ;;
    *) echo 'Run this script from the Jenkins deployment directory' >&2; exit 1 ;;
esac
VAULT_TOKEN=
cleanup() {
    status=$?
    trap - EXIT HUP INT TERM
    if [ -n "$VAULT_TOKEN" ]; then
        vault token revoke -tls-skip-verify -self >/dev/null 2>&1 || true
    fi
    rm -f -- "$DEPLOY_DIR/vault-secret-id" "$DEPLOY_DIR/vault-role-id" "$DEPLOY_DIR/registry-user" \
        "$DEPLOY_DIR/registry-password" "$DEPLOY_DIR/config.json" "$DEPLOY_DIR/deploy-vault.sh"
    rmdir -- "$DEPLOY_DIR" 2>/dev/null || true
    exit "$status"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

case ${1-} in
    int)
        PAYMENT_IMAGE_TAG=integ
        VAULT_PATH='secret/payment-service'
        ;;
    prod)
        PAYMENT_IMAGE_TAG=prod
        VAULT_PATH='secret/payment-service-prod'
        ;;
    *) echo 'Expected deployment profile int or prod' >&2; exit 1 ;;
esac
SPRING_PROFILES_ACTIVE=$1
export SPRING_PROFILES_ACTIVE PAYMENT_IMAGE_TAG
VAULT_ROLE_ID=$(cat "$DEPLOY_DIR/vault-role-id")

export VAULT_ADDR=https://37.59.125.138:8200
VAULT_TOKEN=$(vault write -tls-skip-verify -field=token auth/approle/login \
    "role_id=$VAULT_ROLE_ID" secret_id=- < "$DEPLOY_DIR/vault-secret-id")
rm -f -- "$DEPLOY_DIR/vault-secret-id" "$DEPLOY_DIR/vault-role-id"
[ -n "$VAULT_TOKEN" ] || { echo 'Vault returned an empty token' >&2; exit 1; }
export VAULT_TOKEN

for mapping in $VAULT_FIELDS; do
    key=${mapping%%:*}
    field=${mapping#*:}
    value=$(vault kv get -tls-skip-verify "-field=$field" "$VAULT_PATH")
    [ -n "$value" ] || { printf 'Vault field is empty: %s\n' "$field" >&2; exit 1; }
    # No eval, dotenv serialization or command argument containing these secrets.
    export "$key=$value"
done
unset value
vault token revoke -tls-skip-verify -self >/dev/null
case "$DEPLOY_DIR" in
    /tmp/jenkins-payment-service.????????) ;;
    *) echo 'Run this script from the Jenkins deployment directory' >&2; exit 1 ;;
esac
VAULT_TOKEN=

export DOCKER_CONFIG="$DEPLOY_DIR"
docker login -u "$(cat "$DEPLOY_DIR/registry-user")" --password-stdin docker.io \
    < "$DEPLOY_DIR/registry-password" >/dev/null
rm -f -- "$DEPLOY_DIR/registry-user" "$DEPLOY_DIR/registry-password"

cd "$HOME/workspace-yosales"
compose_file=
for candidate in compose.yaml compose.yml docker-compose.yaml docker-compose.yml; do
    if [ -f "$candidate" ]; then
        compose_file=$candidate
        break
    fi
done
[ -n "$compose_file" ] || { echo 'Missing Compose file in workspace-yosales' >&2; exit 1; }

if docker compose version >/dev/null 2>&1; then
    compose() { docker compose -f "$compose_file" "$@"; }
else
    compose() { docker-compose -f "$compose_file" "$@"; }
fi
compose config --quiet
compose pull "$SERVICE_NAME"
compose up -d --no-deps "$SERVICE_NAME"
