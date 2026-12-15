#!/bin/bash
#
# Pre-flight checks for the harmonized-all-concepts job, run on the Jenkins agent BEFORE any EC2
# instance is provisioned: the parameters are well-formed and the output root is reachable. Whether
# the source is loaded is the job's own first check (a config error, exit 5).
#
# Environment:
#   TF_VAR_harmonization  required   e.g. dcc
#   TF_VAR_output_uri     required   DATA_ROOT
#   TF_VAR_studies        optional   comma-separated study ids
#   AWS_REGION            optional   default us-east-1
#
# Exit: 0 clean | 10 clean but with warnings | 1 problems found
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/lib.sh
source "$HERE/../common/lib.sh"

HARMONIZATION="$(trim "${TF_VAR_harmonization:-}")"
OUTPUT="$(trim "${TF_VAR_output_uri:-}")"
STUDIES="$(trim "${TF_VAR_studies:-}")"
REGION="${AWS_REGION:-us-east-1}"

echo "Pre-flight: harmonized-all-concepts"
echo "  harmonization: $HARMONIZATION"
echo "  output:        $OUTPUT"
echo "  studies:       ${STUDIES:-(every ready study marked for it)}"
echo ""

check "harmonization is a lowercase id" bash -c '[[ "$1" =~ ^[a-z][a-z0-9_]*$ ]]' _ "$HARMONIZATION"
check "output is an s3:// URI (a local path resolves inside the runner and is lost with it)" \
    bash -c '[[ "$1" == s3://?* ]]' _ "$OUTPUT"
if [[ "$OUTPUT" == s3://* ]]; then
    BUCKET="${OUTPUT#s3://}"
    BUCKET="${BUCKET%%/*}"
    check "S3 bucket '$BUCKET' is reachable (else: check credentials and region)" \
        aws s3api head-bucket --bucket "$BUCKET" --region "$REGION"
fi
if [[ -n "$STUDIES" ]]; then
    bad=$(tr ',' '\n' <<<"$STUDIES" | sed 's/^ *//;s/ *$//' | grep -v '^$' | grep -cv '^phs[0-9]\{6\}$' || true)
    check "every study id is phs###### ($STUDIES)" test "$bad" -eq 0
fi

summary
