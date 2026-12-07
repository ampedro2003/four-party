#!/usr/bin/env bash
# Sends a one-record clearing batch to the card network's acquirer interface (C3, ADR 0028) as the
# development acquirer: it presents an authorization made with pay.sh for payment.
#
#   tools/stub-acquirer/clear.sh <authorization messageId> <amount in cents> [currency]
#
#   tools/stub-acquirer/clear.sh acq-1733570000-1234 1000
#
# Env: NETWORK_URL (default http://localhost:8081), ACQUIRER_KEY (default the development key).
set -euo pipefail

if [ $# -lt 2 ]; then
  sed -n '5,8p' "$0"
  exit 2
fi

ORIGINAL=$1
AMOUNT=$2
CURRENCY=${3:-EUR}
URL=${NETWORK_URL:-http://localhost:8081}
KEY=${ACQUIRER_KEY:-dev-acquirer-key-change-me}
BATCH="clr-$(date +%s)-$RANDOM"

echo "→ clearing batch $BATCH: $ORIGINAL for $AMOUNT"
curl -sS -X POST "$URL/acquirer/v1/clearing-batches" \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d "{\"batchId\": \"$BATCH\", \"records\": [{\"recordId\": \"rec-$BATCH\", \"originalMessageId\": \"$ORIGINAL\", \"amount\": {\"amountMinor\": $AMOUNT, \"currency\": \"$CURRENCY\"}}]}"
echo
