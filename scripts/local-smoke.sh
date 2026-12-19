#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_URL="${FINAXIS_APP_URL:-http://localhost:8081}"
KEYCLOAK_URL="${FINAXIS_KEYCLOAK_URL:-http://localhost:8080}"
REALM="${FINAXIS_KEYCLOAK_REALM:-finaxis}"
CLIENT_ID="${FINAXIS_KEYCLOAK_CLIENT_ID:-finaxis-platform}"
USERNAME="${FINAXIS_LOCAL_USERNAME:-local.admin}"
PASSWORD="${FINAXIS_LOCAL_PASSWORD:-local-admin}"
ORGANISATION_ID="${FINAXIS_LOCAL_ORGANISATION_ID:-22222222-2222-2222-2222-222222222222}"
BRANCH_ID="${FINAXIS_LOCAL_BRANCH_ID:-33333333-3333-3333-3333-333333333333}"
PLATFORM_ORGANISATION_ID="${FINAXIS_PLATFORM_ORGANISATION_ID:-00000000-0000-0000-0000-000000000000}"

cd "$ROOT_DIR"

json_field() {
  python3 -c 'import json,sys; print(json.load(sys.stdin)["'"$1"'"])'
}

new_uuid() {
  python3 -c 'import uuid; print(uuid.uuid4())'
}

docker compose up -d postgres redis rabbitmq keycloak

echo "Waiting for Keycloak realm..."
for _ in {1..90}; do
  if curl -fsS \
    "$KEYCLOAK_URL/realms/$REALM/.well-known/openid-configuration" >/dev/null; then
    break
  fi
  sleep 2
done

TOKEN_RESPONSE="$(
  curl -fsS \
    -X POST "$KEYCLOAK_URL/realms/$REALM/protocol/openid-connect/token" \
    -H 'Content-Type: application/x-www-form-urlencoded' \
    --data-urlencode "grant_type=password" \
    --data-urlencode "client_id=$CLIENT_ID" \
    --data-urlencode "username=$USERNAME" \
    --data-urlencode "password=$PASSWORD"
)"

ACCESS_TOKEN="$(json_field access_token <<<"$TOKEN_RESPONSE")"

if ! curl -fsS "$APP_URL/actuator/health" >/dev/null; then
  cat <<EOF
Infrastructure is ready and a Keycloak token was issued.

Start the application in another shell, then rerun this script:

  SPRING_PROFILES_ACTIVE=local ./gradlew bootRun

Expected app URL: $APP_URL
EOF
  exit 0
fi

echo "== Selecting tenant organisation and branch context =="

SELECT_ORG_RESPONSE="$(
  curl -fsS \
    -X POST "$APP_URL/api/v1/auth/select-organisation" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"organisation_id\":\"$ORGANISATION_ID\"}"
)"

CONTEXT_TOKEN="$(json_field context_token <<<"$SELECT_ORG_RESPONSE")"

SELECT_BRANCH_RESPONSE="$(
  curl -fsS \
    -X POST "$APP_URL/api/v1/auth/select-branch" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $CONTEXT_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"branch_id\":\"$BRANCH_ID\"}"
)"

BRANCH_CONTEXT_TOKEN="$(json_field context_token <<<"$SELECT_BRANCH_RESPONSE")"

curl -fsS \
  "$APP_URL/api/v1/auth/me" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
echo

echo "== Calling a representative paginated tenant endpoint (users) =="
curl -fsS \
  "$APP_URL/api/v1/tenant/users?page=0&size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
echo

echo "== Reading close-of-business readiness (advice only; cob.start) =="
curl -fsS \
  "$APP_URL/api/v1/tenant/business-date/cob/readiness" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
echo

echo "== Reading the tenant regulatory profile (409 binding_missing until an operator binds it) =="
# The bootstrap tenant is unbound (ADR 0060 Q6), so 409 regulatory.binding_missing is the expected
# answer on a fresh database. A bound tenant answers 200; any other answer fails the run.
PROFILE_RESPONSE="$(
  curl -sS -w '\n%{http_code}' \
    "$APP_URL/api/v1/tenant/regulatory-profile" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
PROFILE_STATUS="$(tail -n 1 <<<"$PROFILE_RESPONSE")"
PROFILE_BODY="$(sed '$d' <<<"$PROFILE_RESPONSE")"
case "$PROFILE_STATUS" in
  200)
    python3 -c \
      'import json,sys
d=json.load(sys.stdin)
print("default_language:", d["default_language"])
print("supported_languages:", ", ".join(d["supported_languages"]))' \
      <<<"$PROFILE_BODY"
    echo "OK: the tenant regulatory profile is in force"
    ;;
  409)
    if ! python3 -c \
      'import json,sys; assert json.load(sys.stdin)["code"] == "regulatory.binding_missing"' \
      <<<"$PROFILE_BODY"; then
      echo "FAIL: profile answered 409 but not regulatory.binding_missing: $PROFILE_BODY" >&2
      exit 1
    fi
    echo "OK: the bootstrap tenant is not bound yet (regulatory.binding_missing)"
    ;;
  *)
    echo "FAIL: regulatory profile answered $PROFILE_STATUS, expected 200 or 409: $PROFILE_BODY" >&2
    exit 1
    ;;
esac
echo

echo "== Searching the tenant directory (a type the caller may not view has no key) =="
curl -fsS \
  "$APP_URL/api/v1/tenant/search?q=local" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
echo

echo "== Exporting the last day of audit events as CSV (audit.export; the header row is checked) =="
EXPORT_FROM="$(
  python3 -c 'import datetime as d; \
print((d.datetime.now(d.timezone.utc) - d.timedelta(days=1)).strftime("%Y-%m-%dT%H:%M:%SZ"))'
)"
EXPORT_CSV="$(
  curl -fsS \
    "$APP_URL/api/v1/tenant/audit-events/export?occurred_from=$EXPORT_FROM" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
EXPORT_HEADER="$(head -n 1 <<<"$EXPORT_CSV" | tr -d '\r')"
EXPECTED_EXPORT_HEADER="occurred_at,action,outcome,severity,actor_type,actor_user_id"
EXPECTED_EXPORT_HEADER="$EXPECTED_EXPORT_HEADER,branch_id,subject_user_id,entity_type,entity_id"
EXPECTED_EXPORT_HEADER="$EXPECTED_EXPORT_HEADER,request_id"
if [[ "$EXPORT_HEADER" != "$EXPECTED_EXPORT_HEADER" ]]; then
  echo "Unexpected audit export header: $EXPORT_HEADER" >&2
  exit 1
fi
echo "$EXPORT_HEADER"

echo "== Reading the tenant pending-approval counts (a key is omitted without its authority) =="
curl -fsS \
  "$APP_URL/api/v1/tenant/approvals/pending-count" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
echo

echo "== Reading the chart of accounts (a keyset page: items, next_cursor, page_size) =="
curl -fsS \
  "$APP_URL/api/v1/accounting/gl-accounts?size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
echo

echo "== Creating a draft GL account, then replaying the same Idempotency-Key =="
GL_ACCOUNT_KEY="$(new_uuid)"
GL_ACCOUNT_BODY="$(
  cat <<EOF
{
  "code": "SMOKE-$(date +%s)",
  "name": "Smoke test account",
  "account_class": "ASSET",
  "usage": "POSTABLE"
}
EOF
)"
GL_ACCOUNT_RESPONSE="$(
  curl -fsS \
    -X POST "$APP_URL/api/v1/accounting/gl-accounts" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $GL_ACCOUNT_KEY" \
    -H 'Content-Type: application/json' \
    -d "$GL_ACCOUNT_BODY"
)"
GL_ACCOUNT_REPLAY="$(
  curl -fsS \
    -X POST "$APP_URL/api/v1/accounting/gl-accounts" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $GL_ACCOUNT_KEY" \
    -H 'Content-Type: application/json' \
    -d "$GL_ACCOUNT_BODY"
)"
GL_ACCOUNT_ID="$(json_field id <<<"$GL_ACCOUNT_RESPONSE")"
if [[ "$GL_ACCOUNT_ID" != "$(json_field id <<<"$GL_ACCOUNT_REPLAY")" ]]; then
  echo "FAIL: replayed GL account create returned a different account" >&2
  exit 1
fi
echo "OK: GL account create replayed to the same id: $GL_ACCOUNT_ID"

echo "== Creating a fiscal year (CALENDAR_MONTHS) with an Idempotency-Key =="
# A local database keeps the years earlier runs created, and a year may neither reuse a code nor
# overlap another, so try each allowed start year (1900-2200) once, from a per-run offset, and
# take the first one the server creates. Any answer but 201 or a 409 conflict fails the run.
FISCAL_YEAR_OFFSET="$(($(date +%s 2>/dev/null || echo 0) % 301))"
FISCAL_YEAR_RESPONSE=""
for ((attempt = 0; attempt < 301; attempt++)); do
  FISCAL_YEAR_START="$((1900 + (FISCAL_YEAR_OFFSET + attempt) % 301))"
  FISCAL_YEAR_BODY="$(
    cat <<EOF
{
  "code": "SMOKE-$FISCAL_YEAR_START",
  "name": "Smoke fiscal year $FISCAL_YEAR_START",
  "layout": {"kind": "CALENDAR_MONTHS", "start_year": $FISCAL_YEAR_START, "start_month": 1}
}
EOF
  )"
  FISCAL_YEAR_OUTPUT="$(
    curl -sS -w '\n%{http_code}' \
      -X POST "$APP_URL/api/v1/accounting/fiscal-years" \
      -H "Authorization: Bearer $ACCESS_TOKEN" \
      -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN" \
      -H "Idempotency-Key: $(new_uuid)" \
      -H 'Content-Type: application/json' \
      -d "$FISCAL_YEAR_BODY"
  )"
  FISCAL_YEAR_STATUS="${FISCAL_YEAR_OUTPUT##*$'\n'}"
  if [[ "$FISCAL_YEAR_STATUS" == "201" ]]; then
    FISCAL_YEAR_RESPONSE="${FISCAL_YEAR_OUTPUT%$'\n'*}"
    break
  fi
  if [[ "$FISCAL_YEAR_STATUS" != "409" ]]; then
    echo "FAIL: creating fiscal year $FISCAL_YEAR_START answered $FISCAL_YEAR_STATUS" >&2
    exit 1
  fi
done
if [[ -z "$FISCAL_YEAR_RESPONSE" ]]; then
  echo "FAIL: every start year 1900-2200 is taken; reset the local database" >&2
  exit 1
fi
FISCAL_YEAR_ID="$(json_field id <<<"$FISCAL_YEAR_RESPONSE")"
echo "OK: fiscal year created: $FISCAL_YEAR_ID"

echo "== Listing the year's periods, then opening the first =="
FISCAL_PERIODS_RESPONSE="$(
  curl -fsS \
    "$APP_URL/api/v1/accounting/fiscal-periods?fiscal_year_id=$FISCAL_YEAR_ID&size=1" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
FISCAL_PERIOD_ID="$(
  python3 -c 'import json,sys; print(json.load(sys.stdin)["items"][0]["id"])' \
    <<<"$FISCAL_PERIODS_RESPONSE"
)"
FISCAL_PERIOD_OPENED="$(
  curl -fsS \
    -X POST "$APP_URL/api/v1/accounting/fiscal-periods/$FISCAL_PERIOD_ID/open" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)"
)"
if [[ "$(json_field status <<<"$FISCAL_PERIOD_OPENED")" != "OPEN" ]]; then
  echo "FAIL: the first fiscal period did not open" >&2
  exit 1
fi
echo "OK: fiscal period opened: $FISCAL_PERIOD_ID"

echo "== Adding a posting rule and reading its versions =="
# A rule's selector is unique within the tenant, so each run uses its own event code.
SMOKE_RULE_RUN="$(date +%s)"
POSTING_RULE_BODY="$(
  cat <<EOF
{
  "code": "SMOKE-RULE-$SMOKE_RULE_RUN",
  "name": "Smoke posting rule",
  "selector": {"event_code": "SMOKE_EVENT_$SMOKE_RULE_RUN"}
}
EOF
)"
POSTING_RULE_RESPONSE="$(
  curl -fsS \
    -X POST "$APP_URL/api/v1/accounting/posting-rules" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)" \
    -H 'Content-Type: application/json' \
    -d "$POSTING_RULE_BODY"
)"
POSTING_RULE_ID="$(json_field id <<<"$POSTING_RULE_RESPONSE")"
POSTING_RULE_VERSIONS="$(
  curl -fsS \
    "$APP_URL/api/v1/accounting/posting-rules/$POSTING_RULE_ID/versions?size=5" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys; d=json.load(sys.stdin); assert d["items"] == [] and "page_size" in d' \
  <<<"$POSTING_RULE_VERSIONS"; then
  echo "FAIL: a new rule's versions are not an empty keyset page: $POSTING_RULE_VERSIONS" >&2
  exit 1
fi
echo "OK: posting rule created: $POSTING_RULE_ID"

echo "== Listing manual journals =="

MANUAL_JOURNAL_LIST="$(
  curl -fsS \
    "$APP_URL/api/v1/accounting/manual-journals?size=5" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys; d=json.load(sys.stdin); assert "items" in d and "page_size" in d' \
  <<<"$MANUAL_JOURNAL_LIST"; then
  echo "FAIL: manual journals are not a keyset page: $MANUAL_JOURNAL_LIST" >&2
  exit 1
fi
echo "OK: manual journal list is a keyset page"

echo "== Searching posted journals =="

JOURNAL_SEARCH="$(
  curl -fsS \
    "$APP_URL/api/v1/accounting/journals?from=01-01-2000&to=31-12-2000&size=5" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys; d=json.load(sys.stdin); assert "items" in d and "page_size" in d' \
  <<<"$JOURNAL_SEARCH"; then
  echo "FAIL: journal search is not a keyset page: $JOURNAL_SEARCH" >&2
  exit 1
fi
echo "OK: journal search is a keyset page"

echo "== Reading a trial balance =="

TRIAL_BALANCE="$(
  curl -fsS \
    "$APP_URL/api/v1/accounting/reports/trial-balance?from=01-01-2000&to=31-12-2000" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys
d=json.load(sys.stdin)
assert d["balanced"] and type(d["total_debit"]) is str' \
  <<<"$TRIAL_BALANCE"; then
  echo "FAIL: trial balance is not a balanced report with string totals: $TRIAL_BALANCE" >&2
  exit 1
fi
echo "OK: trial balance is balanced, amounts are strings"

echo "== Listing control accounts =="

CONTROL_ACCOUNTS="$(
  curl -fsS \
    "$APP_URL/api/v1/accounting/gl-accounts?control=true&size=5" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys; d=json.load(sys.stdin); assert "items" in d and "page_size" in d' \
  <<<"$CONTROL_ACCOUNTS"; then
  echo "FAIL: control account list is not a keyset page: $CONTROL_ACCOUNTS" >&2
  exit 1
fi
echo "OK: control accounts are a keyset page"

echo "== Reading daily-balance rebuild history =="

REBUILD_STATUS="$(
  curl -sS -o /dev/null -w '%{http_code}' \
    "$APP_URL/api/v1/accounting/daily-balance-rebuilds?account_id=00000000-0000-0000-0000-000000000000" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $BRANCH_CONTEXT_TOKEN"
)"
if [[ "$REBUILD_STATUS" != "200" ]]; then
  echo "FAIL: rebuild history answered $REBUILD_STATUS, expected 200" >&2
  exit 1
fi
echo "OK: rebuild history is an offset page"

echo "== Selecting platform organisation context for tenant onboarding =="

PLATFORM_SELECTION_RESPONSE_FILE="$(mktemp)"
PLATFORM_SELECTION_STATUS="$(
  curl -sS \
    -o "$PLATFORM_SELECTION_RESPONSE_FILE" \
    -w '%{http_code}' \
    -X POST "$APP_URL/api/v1/auth/select-organisation" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"organisation_id\":\"$PLATFORM_ORGANISATION_ID\"}"
)"
SELECT_PLATFORM_RESPONSE="$(<"$PLATFORM_SELECTION_RESPONSE_FILE")"
rm -f "$PLATFORM_SELECTION_RESPONSE_FILE"

if [[ "$PLATFORM_SELECTION_STATUS" != 2* ]]; then
  echo "Platform organisation selection failed with HTTP $PLATFORM_SELECTION_STATUS." >&2
  echo "$SELECT_PLATFORM_RESPONSE" >&2
  if [[ "$PLATFORM_SELECTION_STATUS" == "403" ]]; then
    cat >&2 <<'EOF'

The platform smoke identity is seeded only when the application runs with the local
profile. Restart the application with:

  SPRING_PROFILES_ACTIVE=local ./gradlew bootRun

Then rerun this script. Do not add the platform membership manually or enable this
local seeder in production.
EOF
  fi
  exit 1
fi

PLATFORM_CONTEXT_TOKEN="$(json_field context_token <<<"$SELECT_PLATFORM_RESPONSE")"

echo "== Platform organisation context selected, token: $PLATFORM_CONTEXT_TOKEN =="

echo "== Creating a tenant draft with a mandatory initial administrator =="

TENANT_CODE="smoke-$(date +%s 2>/dev/null || echo local)"
CREATE_DRAFT_KEY="$(new_uuid)"
CREATE_DRAFT_BODY="$(
  cat <<EOF
{
  "tenant_code": "$TENANT_CODE",
  "display_name": "Local Smoke Tenant",
  "country_code": "KE",
  "regulatory_pack_code": "KE-SASRA-NWDT",
  "base_currency_code": "KES",
  "timezone": "Africa/Nairobi",
  "admin": {
    "email": "smoke-admin@example.test",
    "username": "smoke-admin",
    "display_name": "Smoke Admin",
    "phone_e164": "+254700000000",
    "send_application_invite": false
  }
}
EOF
)"

DRAFT_HEADERS="$(mktemp)"
DRAFT_RESPONSE="$(
  curl -fsS -D "$DRAFT_HEADERS" \
    -X POST "$APP_URL/api/v1/platform/tenants" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $CREATE_DRAFT_KEY" \
    -H 'Content-Type: application/json' \
    -d "$CREATE_DRAFT_BODY"
)"
echo "$DRAFT_RESPONSE"
echo

echo "== Replaying the same Idempotency-Key must return the identical draft response =="
REPLAY_HEADERS="$(mktemp)"
REPLAY_RESPONSE="$(
  curl -fsS -D "$REPLAY_HEADERS" \
    -X POST "$APP_URL/api/v1/platform/tenants" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $CREATE_DRAFT_KEY" \
    -H 'Content-Type: application/json' \
    -d "$CREATE_DRAFT_BODY"
)"
if [[ "$DRAFT_RESPONSE" != "$REPLAY_RESPONSE" ]]; then
  echo "FAIL: replayed idempotent response did not match the original response" >&2
  exit 1
fi
if ! grep -qi '^Idempotency-Replayed: *true' "$REPLAY_HEADERS"; then
  echo "FAIL: replayed request did not set Idempotency-Replayed: true" >&2
  cat "$REPLAY_HEADERS" >&2
  exit 1
fi
echo "OK: idempotent replay returned the same response and Idempotency-Replayed: true"
rm -f "$DRAFT_HEADERS" "$REPLAY_HEADERS"

TENANT_ID="$(json_field organisation_id <<<"$DRAFT_RESPONSE")"

echo "== Submitting the tenant draft for approval =="
curl -fsS \
  -X POST "$APP_URL/api/v1/platform/tenants/$TENANT_ID/submit" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN" \
  -H "Idempotency-Key: $(new_uuid)" >/dev/null
echo "OK: submitted"

echo "== Verifying the maker (same actor who created the draft) cannot approve it =="
MAKER_APPROVE_STATUS="$(
  curl -s -o /dev/null -w '%{http_code}' \
    -X POST "$APP_URL/api/v1/platform/tenants/$TENANT_ID/approve" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)"
)"
if [[ "$MAKER_APPROVE_STATUS" != "403" ]]; then
  echo "FAIL: expected 403 when the maker attempts to approve their own draft," \
    "got $MAKER_APPROVE_STATUS" >&2
  exit 1
fi
echo "OK: maker self-approval correctly rejected with 403"

cat <<'EOF'
NOTE: approving as a distinct checker identity is not exercised live by this script. The
default local development seed provisions exactly one platform-context Keycloak identity
(local.admin), so a live approval by a different actor cannot be demonstrated without
provisioning a second local identity. This exact scenario (approval by a distinct checker,
and the durable asynchronous bootstrap pipeline it triggers) is covered by the automated
Spring integration test suite instead - see PlatformTenantController's tests and
OrganisationProvisioningServiceTests.
EOF

echo
echo "== Listing the Tanzanian regulatory packs (a page: items and page.total_items) =="
PACKS="$(
  curl -fsS \
    "$APP_URL/api/v1/platform/regulatory-packs?market_code=TZ&page=0&size=25" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
)"
PACK_ID="$(python3 -c \
  'import json,sys
d=json.load(sys.stdin)
assert d["page"]["total_items"] == 2, d["page"]
print(d["items"][0]["id"])' <<<"$PACKS")" || {
  echo "FAIL: expected two Tanzanian packs, got: $PACKS" >&2
  exit 1
}
echo "OK: the Tanzanian market has two packs"

echo "== Listing the first pack's versions, then reading version 1 with its parameters =="
VERSIONS="$(
  curl -fsS \
    "$APP_URL/api/v1/platform/regulatory-packs/$PACK_ID/versions?page=0&size=25" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
)"
VERSION_ID="$(python3 -c \
  'import json,sys
d=json.load(sys.stdin)
versions=[i for i in d["items"] if i["version_number"] == 1]
assert len(versions) == 1, d["items"]
print(versions[0]["id"])' <<<"$VERSIONS")" || {
  echo "FAIL: the pack has no version 1: $VERSIONS" >&2
  exit 1
}
VERSION="$(
  curl -fsS \
    "$APP_URL/api/v1/platform/regulatory-packs/$PACK_ID/versions/$VERSION_ID" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys
d=json.load(sys.stdin)
assert "supported_languages" in [p["parameter_key"] for p in d["parameters"]]' \
  <<<"$VERSION"; then
  echo "FAIL: version 1 has no supported_languages parameter: $VERSION" >&2
  exit 1
fi
echo "OK: version 1 carries its parameters, including supported_languages"

echo "== Diffing version 1 (a first version has no baseline: against_version_id is null) =="
DIFF="$(
  curl -fsS \
    "$APP_URL/api/v1/platform/regulatory-packs/$PACK_ID/versions/$VERSION_ID/diff" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
)"
if ! python3 -c \
  'import json,sys; assert json.load(sys.stdin)["against_version_id"] is None' \
  <<<"$DIFF"; then
  echo "FAIL: version 1's diff has a baseline: $DIFF" >&2
  exit 1
fi
echo "OK: version 1 diffs against no baseline"

echo "== Requesting a binding of the bootstrap tenant to KE-SASRA-NWDT (201, or 409 on a rerun) =="
BINDING_RESPONSE="$(
  curl -sS -w '\n%{http_code}' \
    -X POST "$APP_URL/api/v1/platform/tenants/$ORGANISATION_ID/regulatory-bindings" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN" \
    -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $(new_uuid)" \
    -d '{"regulatory_pack_code":"KE-SASRA-NWDT"}'
)"
BINDING_STATUS="$(tail -n 1 <<<"$BINDING_RESPONSE")"
BINDING_BODY="$(sed '$d' <<<"$BINDING_RESPONSE")"
case "$BINDING_STATUS" in
  201) echo "OK: binding requested" ;;
  409)
    if ! python3 -c \
      'import json,sys; assert json.load(sys.stdin)["code"] == "regulatory.binding_pending_exists"' \
      <<<"$BINDING_BODY"; then
      echo "FAIL: binding request answered 409 but not binding_pending_exists: $BINDING_BODY" >&2
      exit 1
    fi
    echo "OK: a binding is already pending from an earlier run"
    ;;
  *)
    echo "FAIL: binding request answered $BINDING_STATUS, expected 201 or 409: $BINDING_BODY" >&2
    exit 1
    ;;
esac

PENDING="$(
  curl -fsS \
    "$APP_URL/api/v1/platform/tenants/$ORGANISATION_ID/regulatory-bindings?status=PENDING_APPROVAL&page=0&size=5" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
)"
BINDING_ID="$(python3 -c \
  'import json,sys
d=json.load(sys.stdin)
assert d["items"], d
print(d["items"][0]["id"])' <<<"$PENDING")" || {
  echo "FAIL: no pending binding to decide: $PENDING" >&2
  exit 1
}

echo "== Verifying the requester cannot approve their own binding (403 binding_checker_is_requester) =="
APPROVE_RESPONSE="$(
  curl -sS -w '\n%{http_code}' \
    -X POST "$APP_URL/api/v1/platform/tenants/$ORGANISATION_ID/regulatory-bindings/$BINDING_ID/approve" \
    -H "Authorization: Bearer $ACCESS_TOKEN" \
    -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN" \
    -H "Idempotency-Key: $(new_uuid)"
)"
APPROVE_STATUS="$(tail -n 1 <<<"$APPROVE_RESPONSE")"
APPROVE_BODY="$(sed '$d' <<<"$APPROVE_RESPONSE")"
if [[ "$APPROVE_STATUS" != "403" ]] || ! python3 -c \
  'import json,sys; assert json.load(sys.stdin)["code"] == "regulatory.binding_checker_is_requester"' \
  <<<"$APPROVE_BODY"; then
  echo "FAIL: expected 403 binding_checker_is_requester, got $APPROVE_STATUS: $APPROVE_BODY" >&2
  exit 1
fi
echo "OK: the requester's approval is refused (a distinct checker is covered by the NOTE above)"

echo "== Listing the bootstrap tenant's bindings (a page, newest request first) =="
curl -fsS \
  "$APP_URL/api/v1/platform/tenants/$ORGANISATION_ID/regulatory-bindings?page=0&size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo

echo "== Polling bootstrap status on the tenant detail endpoint =="
curl -fsS \
  "$APP_URL/api/v1/platform/tenants/$TENANT_ID" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo

echo "== Calling a representative paginated platform endpoint (tenants) =="
curl -fsS \
  "$APP_URL/api/v1/platform/tenants?page=0&size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo

echo "== Reading the platform pending-tenant count (excludes tenants this actor made) =="
curl -fsS \
  "$APP_URL/api/v1/platform/approvals/pending-count" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo

echo "== Reading the platform organisation audit log =="
curl -fsS \
  "$APP_URL/api/v1/platform/audit-events?page=0&size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo

echo "== Reading the new tenant's audit log as a platform operator =="
curl -fsS \
  "$APP_URL/api/v1/platform/tenants/$TENANT_ID/audit-events?page=0&size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo

echo "== Reading the platform audit log filtered to refused (DENIED) events =="
curl -fsS \
  "$APP_URL/api/v1/platform/audit-events?outcome=DENIED&page=0&size=5" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "X-Active-Organisation-Context: $PLATFORM_CONTEXT_TOKEN"
echo
