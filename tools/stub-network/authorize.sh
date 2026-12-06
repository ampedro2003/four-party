#!/usr/bin/env bash
# A stand-in for the card network until C2 (N4 design, "Demo"): sends one authorization for a neobank
# card to the neobank's issuer interface (contracts/network/v1/issuer.yaml), optionally followed by its
# reversal, as the network would after losing the reply.
#
#   tools/stub-network/authorize.sh <pan> <MM/YY> <amount in cents> [merchant] [mcc] [--reverse]
#
#   tools/stub-network/authorize.sh 4895370123456789 12/29 350 "Coffee Corner" 5814
#
# Env: NEOBANK_URL (default http://localhost:8080), NETWORK_KEY (default the development key).
set -euo pipefail

if [ $# -lt 3 ]; then
  sed -n '5,9p' "$0"
  exit 2
fi

PAN=$1
EXP=$2
AMOUNT=$3
MERCHANT=${4:-Coffee Corner}
MCC=${5:-5814}
REVERSE=${6:-}
URL=${NEOBANK_URL:-http://localhost:8080}
KEY=${NETWORK_KEY:-dev-network-key-change-me}

MONTH=$((10#${EXP%/*}))
YEAR=$((2000 + 10#${EXP#*/}))
ID="stub-$(date +%s)-$RANDOM"
STAN=$(printf '%06d' $((RANDOM % 1000000)))
RRN=$(printf '%012d' "$(date +%s)")
NOW=$(date -u +%Y-%m-%dT%H:%M:%SZ)

echo "→ authorization $ID: $AMOUNT cents at $MERCHANT (MCC $MCC)"
curl -sS -X POST "$URL/network/v1/authorizations" \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d @- <<JSON
{"messageId": "$ID", "stan": "$STAN", "rrn": "$RRN", "acquirerId": "stub-acquirer",
 "pan": "$PAN", "expMonth": $MONTH, "expYear": $YEAR,
 "amount": {"amountMinor": $AMOUNT, "currency": "EUR"}, "entryMode": "CONTACTLESS",
 "merchant": {"name": "$MERCHANT", "mcc": "$MCC", "city": "Lisboa", "country": "PT"},
 "transmittedAt": "$NOW"}
JSON
echo

if [ "$REVERSE" = "--reverse" ]; then
  echo "→ reversal of $ID (the stub pretends the reply was lost)"
  curl -sS -X POST "$URL/network/v1/reversals" \
    -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
    -d "{\"messageId\": \"rev-$ID\", \"originalMessageId\": \"$ID\", \"reason\": \"TIMEOUT\", \"transmittedAt\": \"$NOW\"}"
  echo
fi
