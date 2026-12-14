#!/bin/bash
#
# Pre-flight checks for the harmonized-import job, run on the Jenkins agent BEFORE any EC2 instance
# is provisioned: the release folder holds release files, the phs mapping exists, and the output
# names a file in a reachable bucket.
#
# Environment:
#   TF_VAR_release_uri      required
#   TF_VAR_phs_mapping_uri  required
#   TF_VAR_data_root        required
#   TF_VAR_output_uri       required
#   AWS_REGION              optional   default us-east-1
#
# Exit: 0 clean | 10 clean but with warnings | 1 problems found
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/lib.sh
source "$HERE/../common/lib.sh"

RELEASE="$(trim "${TF_VAR_release_uri:-}")"
PHS_MAPPING="$(trim "${TF_VAR_phs_mapping_uri:-}")"
DATA_ROOT="$(trim "${TF_VAR_data_root:-}")"
OUTPUT="$(trim "${TF_VAR_output_uri:-}")"
REGION="${AWS_REGION:-us-east-1}"

echo "Pre-flight: harmonized-import"
echo "  release:     $RELEASE"
echo "  phs mapping: $PHS_MAPPING"
echo "  data root:   $DATA_ROOT"
echo "  output:      $OUTPUT"
echo ""

for v in RELEASE PHS_MAPPING DATA_ROOT OUTPUT; do
    check "$v is an s3:// URI" bash -c '[[ "$1" == s3://?* ]]' _ "${!v}"
done
check "output names a file, not a folder" bash -c '[[ "$1" != */ ]]' _ "$OUTPUT"
if [[ "$RELEASE" == s3://* ]]; then
    files=$(aws s3 ls "${RELEASE%/}/" --region "$REGION" 2>/dev/null | awk '{print $NF}' \
        | grep -cE '(eav\.txt|\.tar\.gz|\.tgz)$' || true)
    check "release folder holds *_eav.txt or .tar.gz files" test "$files" -gt 0
fi
if [[ "$PHS_MAPPING" =~ ^s3://([^/]+)/(.+)$ ]]; then
    check "phs mapping exists" aws s3api head-object --bucket "${BASH_REMATCH[1]}" --key "${BASH_REMATCH[2]}" \
        --region "$REGION"
fi
if [[ "$OUTPUT" =~ ^s3://([^/]+)/ ]]; then
    check "output bucket '${BASH_REMATCH[1]}' is reachable" aws s3api head-bucket --bucket "${BASH_REMATCH[1]}" \
        --region "$REGION"
fi

summary
