#!/bin/bash
#
# Pre-flight checks for the harmonized-parity-check job, run on the Jenkins agent BEFORE any EC2
# instance is provisioned: the legacy file exists and is readable.
#
# Environment:
#   TF_VAR_harmonization  required   e.g. dcc
#   TF_VAR_legacy_uri     required   the legacy completed allConcepts file
#   AWS_REGION            optional   default us-east-1
#
# Exit: 0 clean | 10 clean but with warnings | 1 problems found
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/lib.sh
source "$HERE/../common/lib.sh"

HARMONIZATION="$(trim "${TF_VAR_harmonization:-}")"
LEGACY="$(trim "${TF_VAR_legacy_uri:-}")"
REGION="${AWS_REGION:-us-east-1}"

echo "Pre-flight: harmonized-parity-check"
echo "  harmonization: $HARMONIZATION"
echo "  legacy:        $LEGACY"
echo ""

check "harmonization is a lowercase id" bash -c '[[ "$1" =~ ^[a-z][a-z0-9_]*$ ]]' _ "$HARMONIZATION"
check "legacy is an s3://<bucket>/<key> URI" bash -c '[[ "$1" =~ ^s3://[^/]+/.+[^/]$ ]]' _ "$LEGACY"
if [[ "$LEGACY" =~ ^s3://([^/]+)/(.+)$ ]]; then
    check "legacy file exists and is readable" aws s3api head-object --bucket "${BASH_REMATCH[1]}" \
        --key "${BASH_REMATCH[2]}" --region "$REGION"
fi

summary
