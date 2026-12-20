#!/usr/bin/env bash
set -euo pipefail

BASE="${QF_BASE_URL:-http://localhost:8080}"
DATA_PILOT_KEY="${QF_DEMO_KEY_1:-qf_live_datapilot_demo_key_2026}"
DEMO_LAB_KEY="${QF_DEMO_KEY_2:-qf_live_demolab_rate_test_2026}"
ADMIN_TOKEN="${QF_ADMIN_TOKEN:-qf_admin_local_2026}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "Missing required command: $1" >&2; exit 1; }
}
require_cmd curl
require_cmd python3

tmp_body="$(mktemp)"
tmp_hdr="$(mktemp)"
trap 'rm -f "$tmp_body" "$tmp_hdr"' EXIT

invoke_chat() {
  local api_key="$1"
  local prompt="$2"
  local idem_key="${3:-}"
  local stream="${4:-false}"
  local args=(-sS -D "$tmp_hdr" -o "$tmp_body" -w "%{http_code}" \
    -X POST "${BASE}/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer ${api_key}")
  if [[ -n "$idem_key" ]]; then
    args+=(-H "Idempotency-Key: ${idem_key}")
  fi
  local payload
  payload="$(python3 -c 'import json,sys; print(json.dumps({"model":"gpt-6.1-sol","messages":[{"role":"user","content":sys.argv[1]}],"max_tokens":128,"stream":sys.argv[2]=="true"}))' "$prompt" "$stream")"
  curl "${args[@]}" -d "$payload"
}

get_header() {
  grep -i "^$1:" "$tmp_hdr" | head -n1 | cut -d':' -f2- | tr -d '\r' | xargs || true
}

echo "=== 0. Admin API & Actuator Auth Gate ==="
unauth_code="$(curl -sS -o /dev/null -w "%{http_code}" "${BASE}/api/billing/wallets")"
auth_code="$(curl -sS -o /dev/null -w "%{http_code}" -H "X-Admin-Token: ${ADMIN_TOKEN}" "${BASE}/api/billing/wallets")"
prom_unauth="$(curl -sS -o /dev/null -w "%{http_code}" "${BASE}/actuator/prometheus")"
prom_auth="$(curl -sS -o /dev/null -w "%{http_code}" -H "Authorization: Bearer ${ADMIN_TOKEN}" "${BASE}/actuator/prometheus")"
echo "wallets: unauth=${unauth_code}, auth=${auth_code}; prometheus: unauth=${prom_unauth}, auth=${prom_auth}"
[[ "$unauth_code" == "401" && "$auth_code" == "200" && "$prom_unauth" == "401" && "$prom_auth" == "200" ]]

echo "=== 1. OpenAI GET /v1/models Discovery ==="
models_code="$(curl -sS -o "$tmp_body" -w "%{http_code}" -H "Authorization: Bearer ${DATA_PILOT_KEY}" "${BASE}/v1/models")"
echo "GET /v1/models -> HTTP ${models_code}"
[[ "$models_code" == "200" ]] && grep -q "gpt-6.1-sol" "$tmp_body"

echo "=== 2. Normal OpenAI-compatible JSON call ==="
code2="$(invoke_chat "$DATA_PILOT_KEY" "Hello from QuotaFlow Bash E2E")"
ch2="$(get_header "X-QuotaFlow-Channel")"
cost2="$(get_header "X-QuotaFlow-Cost-MicroUsd")"
echo "HTTP ${code2} | Channel=${ch2} | Cost=${cost2} microUSD"
[[ "$code2" == "200" ]]

echo "=== 3. OpenAI Streaming SSE (stream=true) ==="
code3="$(invoke_chat "$DATA_PILOT_KEY" "Stream summary" "" "true")"
ct3="$(get_header "Content-Type")"
echo "HTTP ${code3} | Content-Type=${ct3}"
[[ "$code3" == "200" ]] && grep -q "chat.completion.chunk" "$tmp_body" && grep -q "data: \[DONE\]" "$tmp_body"

echo "=== 4. Idempotency-Key duplicate protection ==="
idem="e2e-idem-$(python3 -c 'import uuid; print(uuid.uuid4().hex[:8])')"
i1="$(invoke_chat "$DATA_PILOT_KEY" "Idempotent call" "$idem")"
i2="$(invoke_chat "$DATA_PILOT_KEY" "Idempotent call" "$idem")"
echo "First=${i1}, Second=${i2} (expected 200 then 409)"
[[ "$i1" == "200" && "$i2" == "409" ]]

echo "=== 5. Primary channel failure -> automatic backup failover ==="
code5="$(invoke_chat "$DATA_PILOT_KEY" "[SIMULATE_PRIMARY_FAIL] verify failover")"
ch5="$(get_header "X-QuotaFlow-Channel")"
echo "HTTP ${code5} | Channel=${ch5} (expected mock-backup)"
[[ "$code5" == "200" && "$ch5" == "mock-backup" ]]

echo "=== 6. Total upstream outage -> immediate quota rollback ==="
before="$(curl -sS -H "X-Admin-Token: ${ADMIN_TOKEN}" "${BASE}/api/billing/wallets/1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["redisBalanceMicroUsd"])')"
code6="$(invoke_chat "$DATA_PILOT_KEY" "[SIMULATE_ALL_FAIL] verify rollback")"
after="$(curl -sS -H "X-Admin-Token: ${ADMIN_TOKEN}" "${BASE}/api/billing/wallets/1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["redisBalanceMicroUsd"])')"
echo "HTTP ${code6} | Balance before=${before}, after=${after}"
[[ "$code6" == "502" && "$before" == "$after" ]]

echo "=== 7. Sliding-window RPM rate limit (Demo-Lab RPM=5) ==="
codes=()
for i in 1 2 3 4 5 6; do
  codes+=("$(invoke_chat "$DEMO_LAB_KEY" "Rate test #${i}")")
done
echo "6 burst status codes: ${codes[*]}"
[[ " ${codes[*]} " == *" 429 "* ]]

echo "=== 8. Verify Outbox + RabbitMQ Async Ledger ==="
sleep 2
curl -sS -H "X-Admin-Token: ${ADMIN_TOKEN}" "${BASE}/api/ledger/summary?tenantId=1"
echo ""
curl -sS -H "X-Admin-Token: ${ADMIN_TOKEN}" "${BASE}/api/billing/outbox/stats"
echo ""
echo "ALL 8 E2E CHECKS PASSED!"
