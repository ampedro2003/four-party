#!/usr/bin/env bash
# A stand-in for the processor until PR2: sends one authorization to the card network's acquirer
# interface (contracts/network/v1/acquirer.yaml) as the development acquirer, optionally followed by
# a reversal. The network routes it by BIN to the issuer (the neobank for 489537…).
#
#   tools/stub-acquirer/pay.sh <pan> <MM/YY> <amount in cents> [merchant] [mcc] [--reverse]
#
#   tools/stub-acquirer/pay.sh 4895370123456789 12/29 350 "Coffee Corner" 5814
#
# Env: NETWORK_URL (default http://localhost:8081), ACQUIRER_KEY (default the development key).
set -euo pipefail

if [ $# -lt 3 ]; then
  sed -n '6,10p' "$0"
  exit 2
fi

PAN=$1
EXP=$2
AMOUNT=$3
MERCHANT=${4:-Coffee Corner}
MCC=${5:-5814}
REVERSE=${6:-}
URL=${NETWORK_URL:-http://localhost:8081}
KEY=${ACQUIRER_KEY:-dev-acquirer-key-change-me}

MONTH=$((10#${EXP%/*}))
YEAR=$((2000 + 10#${EXP#*/}))
ID="acq-$(date +%s)-$RANDOM"
STAN=$(printf '%06d' $((RANDOM % 1000000)))
RRN=$(printf '%012d' "$(date +%s)")
NOW=$(date -u +%Y-%m-%dT%H:%M:%SZ)

echo "→ authorization $ID: $AMOUNT cents at $MERCHANT (MCC $MCC)"
curl -sS -X POST "$URL/acquirer/v1/authorizations" \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d @- <<JSON
{"messageId": "$ID", "stan": "$STAN", "rrn": "$RRN",
 "pan": "$PAN", "expMonth": $MONTH, "expYear": $YEAR,
 "amount": {"amountMinor": $AMOUNT, "currency": "EUR"}, "entryMode": "CONTACTLESS",
 "merchant": {"name": "$MERCHANT", "mcc": "$MCC", "city": "Lisboa", "country": "PT"},
 "transmittedAt": "$NOW"}
JSON
echo

if [ "$REVERSE" = "--reverse" ]; then
  echo "→ reversal of $ID (the network forwards it to the issuer from its outbox)"
  curl -sS -X POST "$URL/acquirer/v1/reversals" \
    -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
    -d "{\"messageId\": \"rev-$ID\", \"originalMessageId\": \"$ID\", \"reason\": \"CANCELLED\", \"transmittedAt\": \"$NOW\"}"
  echo
fi
