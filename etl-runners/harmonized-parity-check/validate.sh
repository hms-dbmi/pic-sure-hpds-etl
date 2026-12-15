#!/bin/bash
#
# Post-run validation for harmonized-parity-check: the report and the per-concept CSV it names were
# fetched, and agree. Differences from the legacy file are warnings (exit 10), never failures: the
# report says which concept paths differ and how.
#
# Usage: validate.sh <reports-dir> <run-id>
# Exit:  0 clean | 10 clean but with warnings | 1 failed | 64 usage
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/lib.sh
source "$HERE/../common/lib.sh"

REPORTS="${1:-}"
RUN_ID="${2:-}"
if [[ -z "$REPORTS" || -z "$RUN_ID" ]]; then
  echo "usage: $0 <reports-dir> <run-id>" >&2
  exit 64
fi

REPORT="$REPORTS/harmonized-parity-check-$RUN_ID.json"

echo "=========================================================="
echo " harmonized-parity-check validation (run $RUN_ID)"
echo "=========================================================="

"$HERE/../common/validate-report.sh" "$REPORT"
case $? in
  0)  echo "  [ok]   standard report checks"; _PASS=$((_PASS + 1)) ;;
  10) echo "  [warn] standard report checks (warnings above)"; _WARN=$((_WARN + 1)) ;;
  *)  echo "  [FAIL] standard report checks"; _FAIL=$((_FAIL + 1)) ;;
esac

if [[ ! -f "$REPORT" ]]; then
  summary
  exit 1
fi

CSV="$REPORTS/$(jq -r '.metrics.parityReport // "missing.csv"' "$REPORT")"
COMPARED=$(jq -r '.metrics.conceptsCompared // 0' "$REPORT")
note "legacy rows $(jq -r '.metrics.legacyRows // 0' "$REPORT"), current rows $(jq -r '.metrics.currentRows // 0' "$REPORT")"
note "verdicts: $(jq -c '.metrics.verdicts // {}' "$REPORT")"
check "per-concept report archived" test -f "$CSV"
if [[ -f "$CSV" ]]; then
  check "one CSV row per concept compared ($COMPARED)" test "$(($(wc -l < "$CSV") - 1))" -eq "$COMPARED"
fi
soft "every concept path matches the legacy file" \
  test "$(jq -r '[(.metrics.verdicts // {}) | to_entries[] | select(.key != "MATCH") | .value] | add // 0' "$REPORT")" -eq 0

summary
