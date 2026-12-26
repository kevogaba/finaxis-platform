#!/usr/bin/env bash
# Prepares a LOCAL environment to take members from capture to admission (#543):
#   1. publishes a version of KE-SASRA-NWDT that states the member KYC keys (ADR 0062 P3);
#   2. creates a tenant bound to it, with local.admin and local.checker as its administrators;
#   3. approves the tenant's by-laws with an entrance fee of zero.
# Needs the application running with SPRING_PROFILES_ACTIVE=local, which makes both identities
# platform administrators, and the compose PostgreSQL. Never run it against a shared or production
# environment: it uses the seeded demo identities, and it writes to the database to let one tenant
# administrator approve their own invitation.
# See docs/operations/publish-member-kyc-keys.md.
set -euo pipefail

APP_URL="${FINAXIS_APP_URL:-http://localhost:8081}"
KEYCLOAK_URL="${FINAXIS_KEYCLOAK_URL:-http://localhost:8080}"
REALM="${FINAXIS_KEYCLOAK_REALM:-finaxis}"
CLIENT_ID="${FINAXIS_KEYCLOAK_CLIENT_ID:-finaxis-platform}"
ADMIN="${FINAXIS_LOCAL_USERNAME:-local.admin}"
ADMIN_PASSWORD="${FINAXIS_LOCAL_PASSWORD:-local-admin}"
CHECKER="${FINAXIS_LOCAL_CHECKER_USERNAME:-local.checker}"
CHECKER_PASSWORD="${FINAXIS_LOCAL_CHECKER_PASSWORD:-local-checker}"
PACK_CODE="KE-SASRA-NWDT"
# When the keys start, dd-MM-yyyy; empty: the earliest date the pack in force allows (step 1).
EFFECTIVE="${MEMBER_KYC_EFFECTIVE_FROM:-}"
CITATION="${MEMBER_KYC_CITATION:-owner decision 23-12-2026}"
TENANT_CODE="${MEMBER_DEV_TENANT_CODE:-member-dev-$(date +%s)}"
PLATFORM_ID="00000000-0000-0000-0000-000000000000"

# This script writes platform-wide data and relaxes a control, so it talks to this machine only.
for url in "$APP_URL" "$KEYCLOAK_URL"; do
  if [[ ! "$url" =~ ^https?://(localhost|127\.0\.0\.1|\[::1\])(:[0-9]+)?(/.*)?$ ]]; then
    echo "FAIL: refusing a URL that is not on this machine: $url" >&2
    exit 1
  fi
done

export PACK_CODE EFFECTIVE CITATION TENANT_CODE

# Reads JSON from stdin and prints the Python expression $1 evaluated on it as `d`. The expression
# is always one written in this script; the response is only ever data, never evaluated.
json() {
  python3 -c 'import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))' "$1"
}

new_uuid() {
  python3 -c 'import uuid; print(uuid.uuid4())'
}

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

# call TOKEN CONTEXT METHOD PATH [BODY]: prints the response, or fails with it.
call() {
  local token="$1" context="$2" method="$3" path="$4" body="${5:-}"
  local args=(-sS -X "$method" "$APP_URL/api/v1$path" -H "Authorization: Bearer $token")
  [[ -n "$context" ]] && args+=(-H "X-Active-Organisation-Context: $context")
  [[ "$method" != GET ]] && args+=(-H "Idempotency-Key: $(new_uuid)")
  [[ -n "$body" ]] && args+=(-H 'Content-Type: application/json' -d "$body")
  local response status
  response="$(curl "${args[@]}" -w $'\n%{http_code}')"
  status="${response##*$'\n'}"
  response="${response%$'\n'*}"
  [[ "$status" == 2* ]] || fail "$method $path answered $status: $response"
  printf '%s' "$response"
}

token() {
  curl -fsS -X POST "$KEYCLOAK_URL/realms/$REALM/protocol/openid-connect/token" \
    --data-urlencode "grant_type=password" \
    --data-urlencode "client_id=$CLIENT_ID" \
    --data-urlencode "username=$1" \
    --data-urlencode "password=$2" |
    json 'd["access_token"]'
}

select_organisation() {
  call "$1" "" POST /auth/select-organisation "{\"organisation_id\":\"$2\"}" |
    json 'd["context_token"]'
}

# Keycloak's development tokens are short-lived, so each step takes fresh ones.
sign_in() {
  ADMIN_TOKEN="$(token "$ADMIN" "$ADMIN_PASSWORD")"
  CHECKER_TOKEN="$(token "$CHECKER" "$CHECKER_PASSWORD")"
}

platform() {
  sign_in
  ADMIN_PLATFORM="$(select_organisation "$ADMIN_TOKEN" "$PLATFORM_ID")"
  CHECKER_PLATFORM="$(select_organisation "$CHECKER_TOKEN" "$PLATFORM_ID")"
}

curl -fsS "$APP_URL/actuator/health" >/dev/null ||
  fail "start the application first: SPRING_PROFILES_ACTIVE=local ./gradlew bootRun"

echo "== 1. Publishing the member KYC keys on $PACK_CODE =="
platform
PACK_ID="$(
  call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" GET \
    "/platform/regulatory-packs?market_code=KE&page=0&size=25" |
    json '[p["id"] for p in d["items"] if p["pack_code"] == "'"$PACK_CODE"'"][0]'
)"
# The version in force for good: approved, with no end.
LATEST_ID="$(
  call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" GET \
    "/platform/regulatory-packs/$PACK_ID/versions?status=APPROVED&page=0&size=25" |
    json '[v["id"] for v in d["items"] if v["effective_to"] is None][0]'
)"
LATEST="$(
  call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" GET \
    "/platform/regulatory-packs/$PACK_ID/versions/$LATEST_ID"
)"
# A version starts after the one before it, whose own start depends on when V100 ran, and never in
# the past: a tenant bound to the pack may already have reached today.
if [[ -z "$EFFECTIVE" ]]; then
  EFFECTIVE="$(
    python3 -c '
import json, sys
from datetime import datetime, timedelta, timezone

latest = datetime.strptime(json.load(sys.stdin)["effective_from"], "%d-%m-%Y").date()
start = max(latest, datetime.now(timezone.utc).date()) + timedelta(days=1)
print(start.strftime("%d-%m-%Y"))
' <<<"$LATEST"
  )"
fi
if [[ "$(json 'any(p["parameter_key"] == "member_identity_document" for p in d["parameters"])' \
  <<<"$LATEST")" == True ]]; then
  echo "OK: the keys are already published"
else
  PROPOSAL="$(
    python3 -c '
import json, os, sys

latest = json.load(sys.stdin)
keys = {
    "member_identity_document": ["NATIONAL_ID", "PASSPORT"],
    "member_tax_identifier_required": True,
    "individual_required_documents": ["PHOTO", "SIGNATURE", "ID_SCAN"],
    "entity_required_documents": ["REGISTRATION_CERTIFICATE", "MANDATE", "ADMISSION_PERMISSION"],
    "entity_required_identifiers": ["REGISTRATION_NUMBER", "TAX_ID"],
}
kept = [
    {k: p[k] for k in ("parameter_key", "value", "source_citation")}
    for p in latest["parameters"]
    if p["parameter_key"] not in keys
]
added = [
    {"parameter_key": k, "value": v, "source_citation": os.environ["CITATION"]}
    for k, v in keys.items()
]
print(json.dumps({
    "effective_from": os.environ["EFFECTIVE"],
    "change_summary": "Member KYC keys (ADR 0062 P3)",
    "parameters": kept + added,
}))
' <<<"$LATEST"
  )"
  VERSIONS_PATH="/platform/regulatory-packs/$PACK_ID/versions"
  VERSION_ID="$(
    call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" POST "$VERSIONS_PATH" "$PROPOSAL" | json 'd["id"]'
  )"
  call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" POST "$VERSIONS_PATH/$VERSION_ID/submit" >/dev/null
  call "$CHECKER_TOKEN" "$CHECKER_PLATFORM" POST "$VERSIONS_PATH/$VERSION_ID/approve" >/dev/null
  echo "OK: published from $EFFECTIVE, proposed by $ADMIN and approved by $CHECKER"
fi

echo "== 2. Creating tenant $TENANT_CODE on $EFFECTIVE =="
platform
DRAFT="$(
  python3 -c '
import json, os

print(json.dumps({
    "tenant_code": os.environ["TENANT_CODE"],
    "display_name": "Member development SACCO",
    "country_code": "KE",
    "regulatory_pack_code": os.environ["PACK_CODE"],
    "base_currency_code": "KES",
    "timezone": "Africa/Nairobi",
    "business_date": os.environ["EFFECTIVE"],
    "admin": {
        "email": "admin@finaxis.local",
        "username": "local.admin",
        "display_name": "Local Admin",
        "phone_e164": "+254700000001",
        "send_application_invite": False,
    },
}))
'
)"
TENANT_ID="$(
  call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" POST /platform/tenants "$DRAFT" |
    json 'd["organisation_id"]'
)"
call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" POST "/platform/tenants/$TENANT_ID/submit" >/dev/null
call "$CHECKER_TOKEN" "$CHECKER_PLATFORM" POST "/platform/tenants/$TENANT_ID/approve" >/dev/null

echo "Waiting for the tenant and its first administrator (a background job)..."
for attempt in {1..90}; do
  sign_in
  ADMIN_PLATFORM="$(select_organisation "$ADMIN_TOKEN" "$PLATFORM_ID")"
  TENANT="$(call "$ADMIN_TOKEN" "$ADMIN_PLATFORM" GET "/platform/tenants/$TENANT_ID")"
  # ACTIVE comes first; the administrator can sign in once the bootstrap is COMPLETED too.
  [[ "$(json 'd["status"] + " " + str(d.get("bootstrap_status"))' <<<"$TENANT")" == \
    "ACTIVE COMPLETED" ]] && break
  [[ "$attempt" == 90 ]] && fail "the tenant is not ready: $TENANT"
  sleep 2
done

# The tenant has one person, and the invitee is the only other identity, so nobody could approve
# the invitation. The API cannot turn the control off for one person (a draft may not, and a switch
# request needs two), so this LOCAL shortcut writes the setting into the compose database. It is
# turned on again below, as soon as local.checker is in.
docker compose exec -T postgres psql -q -U finaxis -d platform \
  -v ON_ERROR_STOP=1 -v tenant="$TENANT_ID" <<'SQL'
INSERT INTO public.organisation_setting (
  organisation_id, setting_key, setting_value, value_type, effective_from, created_at, updated_at
) VALUES (
  :'tenant', 'require_maker_checker_for_user_invites', '"false"', 'BOOLEAN', NOW(), NOW(), NOW()
);
SQL

ADMIN_CONTEXT="$(select_organisation "$ADMIN_TOKEN" "$TENANT_ID")"
BRANCH_ID="$(
  call "$ADMIN_TOKEN" "$ADMIN_CONTEXT" GET "/branches?page=0&size=25" |
    json 'd["items"][0]["id"]'
)"
ROLE_ID="$(
  call "$ADMIN_TOKEN" "$ADMIN_CONTEXT" GET "/tenant/roles?page=0&size=100" |
    json '[r["id"] for r in d["items"] if r["role_code"] == "TENANT_ADMIN"][0]'
)"
INVITATION="$(
  call "$ADMIN_TOKEN" "$ADMIN_CONTEXT" POST /tenant/users '{
    "email": "checker@finaxis.local",
    "username": "local.checker",
    "display_name": "Local Checker",
    "membership_type": "ADMIN",
    "primary_branch_id": "'"$BRANCH_ID"'",
    "branch_assignments": [{"branch_id": "'"$BRANCH_ID"'", "assignment_type": "HOME"}],
    "role_assignments": [{"role_id": "'"$ROLE_ID"'", "scope_type": "TENANT"}],
    "send_keycloak_invite": false,
    "send_application_invite": false
  }'
)"
call "$ADMIN_TOKEN" "$ADMIN_CONTEXT" POST \
  "/tenant/memberships/$(json 'd["membership_id"]' <<<"$INVITATION")/activate" >/dev/null
call "$ADMIN_TOKEN" "$ADMIN_CONTEXT" PUT \
  /tenant/settings/require_maker_checker_for_user_invites '{"value":"true"}' >/dev/null
echo "OK: local.admin and local.checker administer $TENANT_CODE"

echo "== 3. Approving by-laws with no entrance fee =="
sign_in
ADMIN_CONTEXT="$(select_organisation "$ADMIN_TOKEN" "$TENANT_ID")"
CHECKER_CONTEXT="$(select_organisation "$CHECKER_TOKEN" "$TENANT_ID")"
BYLAW_ID="$(
  call "$ADMIN_TOKEN" "$ADMIN_CONTEXT" POST /tenant/bylaws '{
    "effective_from": "'"$EFFECTIVE"'",
    "parameters": [
      {"parameter_key": "entrance_fee", "value": {"amount": "0", "currency": "KES"}},
      {"parameter_key": "exit_notice_days", "value": 60},
      {"parameter_key": "dormancy_months", "value": 12},
      {"parameter_key": "allowed_member_types",
       "value": ["INDIVIDUAL", "JOINT", "GROUP", "CORPORATE"]},
      {"parameter_key": "minimum_share_capital", "value": {"amount": "0", "currency": "KES"}}
    ]
  }' | json 'd["id"]'
)"
call "$CHECKER_TOKEN" "$CHECKER_CONTEXT" POST "/tenant/bylaws/$BYLAW_ID/approve" >/dev/null
echo "OK: by-laws in force"

cat <<EOF

Ready. Tenant $TENANT_CODE ($TENANT_ID), branch $BRANCH_ID, business date $EFFECTIVE.
Capture and submit a member as $ADMIN; verify, approve and admit as $CHECKER.
EOF
