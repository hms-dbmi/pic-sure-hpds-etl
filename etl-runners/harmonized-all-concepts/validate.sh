#!/bin/bash
#
# Post-run validation for harmonized-all-concepts, over the JobResult fetched from the runner:
# every study it was given has an outcome, none failed, and the files it reports agree with its rows.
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

REPORT="$REPORTS/harmonized-all-concepts-$RUN_ID.json"

echo "=========================================================="
echo " harmonized-all-concepts validation (run $RUN_ID)"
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

note "source: $(jq -r '.metrics.sourceDump // "?"' "$REPORT") (version $(jq -r '.metrics.sourceVersionId // "?"' "$REPORT"))"
note "data sets: $(jq -r '(.metrics.datasets // []) | join(", ")' "$REPORT")"
jq -r '(.metrics.studyResults // {}) | to_entries[] | "         \(.key): \(.value.status) \(.value.rowsPerConsent // {} | tojson)"' "$REPORT"

STUDIES=$(jq -r '.metrics.studiesProcessed // 0' "$REPORT")
check "at least one study processed" test "$STUDIES" -gt 0
check "no study failed" test "$(jq -r '(.metrics.failedStudies // []) | length' "$REPORT")" -eq 0
# Each harmonized study wrote one file per consent group with rows.
mismatched=$(jq -r '[(.metrics.studyResults // {})[] | select(((.rowsPerConsent // {}) | length) != ((.filesWritten // []) | length))] | length' "$REPORT")
check "one file written per consent group with rows" test "$mismatched" -eq 0
soft "every study has harmonized rows" \
  test "$(jq -r '[(.metrics.studyResults // {})[] | select(.status != "HARMONIZED")] | length' "$REPORT")" -eq 0
note "total rows: $(jq -r '.metrics.totalRows // 0' "$REPORT")"

summary
