#!/bin/bash
#
# Post-run validation for harmonized-import: rows were written, and the report's per-data-set counts
# add up to its total. Values that did not resolve or decode, and accessions without an SSTR, are
# warnings (exit 10); the report lists each.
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

REPORT="$REPORTS/harmonized-import-$RUN_ID.json"

echo "=========================================================="
echo " harmonized-import validation (run $RUN_ID)"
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

TOTAL=$(jq -r '.metrics.totalRows // 0' "$REPORT")
note "dump: $(jq -r '.metrics.outputUri // "?"' "$REPORT")"
jq -r '(.metrics.datasets // {}) | to_entries[] | "         \(.key): \(.value.rows) row(s)"' "$REPORT"
note "rows by accession: $(jq -c '.metrics.rowsByAccession // {}' "$REPORT")"
check "rows were written" test "$TOTAL" -gt 0
check "data set rows add up to the total ($TOTAL)" \
  test "$(jq -r '[(.metrics.datasets // {})[] | .rows] | add // 0' "$REPORT")" -eq "$TOTAL"
check "accession rows add up to the total ($TOTAL)" \
  test "$(jq -r '[(.metrics.rowsByAccession // {})[]] | add // 0' "$REPORT")" -eq "$TOTAL"
soft "every accession has an SSTR" test "$(jq -r '(.metrics.sstrProblems // {}) | length' "$REPORT")" -eq 0

summary
