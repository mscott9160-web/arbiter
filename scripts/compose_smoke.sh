#!/usr/bin/env bash
# Builds the images, starts the full self-hosted stack with the offline fake provider,
# and checks it end to end: auth, a completion, the ledger-backed usage report,
# readiness, and that only the gateway port is published.
set -euo pipefail
cd "$(dirname "$0")/.."

WORK="$(mktemp -d)"
KEY="smoke-$(openssl rand -hex 16)"
export ARBITER_API_KEYS="smoke:${KEY}"
export ARBITER_POSTGRES_PASSWORD="$(openssl rand -hex 16)"
export ARBITER_PORT=18080
export ARBITER_CONFIG_PATH="${WORK}/arbiter.yml"
export ARBITER_PRICING_PATH="${WORK}/pricing.yml"
export ARBITER_GATEWAY_IMAGE=arbiter-gateway:smoke
export ARBITER_CLASSIFIER_IMAGE=arbiter-classifier:smoke

cat > "${ARBITER_CONFIG_PATH}" <<'EOF'
arbiter:
  providers:
    - name: fake
      type: fake
  tiers:
    small: [fake/fake-small]
    medium: [fake/fake-medium]
    large: [fake/fake-large]
EOF
cat > "${ARBITER_PRICING_PATH}" <<'EOF'
version: "smoke-fixture"
rates:
  - target: fake/fake-small
    status: verified
    input_per_million_usd: "1.00"
    output_per_million_usd: "2.00"
    source_url: https://example.invalid/smoke-fixture
    retrieved: 2026-12-14
  - target: fake/fake-large
    status: verified
    input_per_million_usd: "10.00"
    output_per_million_usd: "30.00"
    source_url: https://example.invalid/smoke-fixture
    retrieved: 2026-12-14
EOF

fail() { echo "SMOKE FAIL: $*" >&2; exit 1; }

cleanup() {
  status=$?
  if [ "$status" -ne 0 ]; then docker compose logs --no-color --tail 80 || true; fi
  docker compose down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "${WORK}"
  exit "$status"
}
trap cleanup EXIT

# Maven Central sometimes rate-limits shared CI runners (HTTP 429) during the image
# build; retry the build with backoff before starting the stack.
for attempt in 1 2 3; do
  if docker compose build; then break; fi
  if [ "$attempt" -eq 3 ]; then fail "image build failed after 3 attempts"; fi
  echo "image build failed (attempt ${attempt}); retrying in $((attempt * 30))s"
  sleep $((attempt * 30))
done
docker compose up -d --wait --wait-timeout 240

GATEWAY="http://127.0.0.1:${ARBITER_PORT}"

code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "${GATEWAY}/v1/chat/completions" \
  -H 'content-type: application/json' -d '{"model":"auto","messages":[{"role":"user","content":"hi"}]}')
[ "$code" = "401" ] || fail "request without a key returned ${code}, expected 401"

for prompt in "hello" "hello" "summarize this"; do
  curl -sf -X POST "${GATEWAY}/v1/chat/completions" -H "authorization: Bearer ${KEY}" \
    -H 'content-type: application/json' \
    -d "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"${prompt}\"}]}" >/dev/null \
    || fail "completion failed"
done

sleep 3  # let the async ledger writer flush
usage=$(curl -sf "${GATEWAY}/v1/usage" -H "authorization: Bearer ${KEY}") || fail "usage report failed"
echo "usage: ${usage}"
python3 - "$usage" <<'EOF'
import json, sys
totals = json.loads(sys.argv[1])["totals"]
assert totals["requests"] == 3, totals
assert totals["cache_hits"] == 1, totals
assert float(totals["savings_usd"]) > 0, totals
EOF

docker compose exec -T gateway curl -fsS http://127.0.0.1:9090/actuator/health/readiness | grep -q '"UP"' \
  || fail "gateway readiness is not UP"
code=$(curl -s -o /dev/null -w '%{http_code}' "${GATEWAY}/actuator/prometheus")
[ "$code" = "404" ] || fail "actuator must not be served on the public port (got ${code})"
# Published ports show up as host->container mappings; only the gateway may have any.
published=$(docker compose ps --format '{{.Service}} {{.Ports}}' | grep -- '->' | awk '{print $1}' | sort -u)
[ "$published" = "gateway" ] || fail "only the gateway should publish ports, found: ${published}"
docker compose ps --format '{{.Service}} {{.Ports}}' | grep '^gateway' | grep -q '127.0.0.1:18080->8080' \
  || fail "gateway should be published on 127.0.0.1 only"

echo "COMPOSE_SMOKE_OK"
