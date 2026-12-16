#!/bin/bash
#
# Pre-flight checks for the participants-migration job, run on the Jenkins agent BEFORE any
# EC2 instance is provisioned.
#
# ParticipantsMigrationJob discovers its per-study files by convention and treats a missing or
# malformed file as a per-study failure at run time. Those failures are knowable from the input
# layout alone, so checking here costs seconds instead of a partial migration.
#
# Environment:
#   TF_VAR_managed_inputs_uri   required   the --managed-inputs CSV
#   TF_VAR_data_folder_uri      required   the --data-folder folder
#   TF_VAR_include_processed    optional   "true": studies marked Data Processed are migrated too
#   AWS_REGION                  optional   default us-east-1
#   PREFLIGHT_PARALLELISM       optional   studies probed at once, default 16
#
# Exit: 0 clean | 10 clean but with warnings | 1 problems found
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/lib.sh
source "$HERE/../common/lib.sh"

MANAGED_INPUTS="${TF_VAR_managed_inputs_uri:?TF_VAR_managed_inputs_uri is required}"
MANAGED_INPUTS="$(trim "$MANAGED_INPUTS")"
DATA_FOLDER="${TF_VAR_data_folder_uri:?TF_VAR_data_folder_uri is required}"
DATA_FOLDER="$(trim "$DATA_FOLDER")"
REGION="${AWS_REGION:-us-east-1}"
PARALLELISM="${PREFLIGHT_PARALLELISM:-16}"

DATA_FOLDER="${DATA_FOLDER%/}"
INCLUDE_PROCESSED="$(trim "${TF_VAR_include_processed:-false}")"

uri_exists() {
  local uri="$1"
  if [[ "$uri" == s3://* ]]; then
    local rest="${uri#s3://}"
    aws s3api head-object --bucket "${rest%%/*}" --key "${rest#*/}" --region "$REGION" >/dev/null 2>&1
  else
    [[ -f "$uri" ]]
  fi
}

# Lists file names under an S3 prefix or local directory.
uri_ls() {
  local uri="$1"
  if [[ "$uri" == s3://* ]]; then
    aws s3 ls "${uri%/}/" --region "$REGION" 2>/dev/null | awk '{print $NF}'
  else
    ls -1 "$uri" 2>/dev/null
  fi
}

read_uri() {
  local uri="$1"
  if [[ "$uri" == s3://* ]]; then
    aws s3 cp "$uri" - --region "$REGION" 2>/dev/null
  else
    cat "$uri" 2>/dev/null
  fi
}

echo "Pre-flight: participants-migration"
echo "  managed-inputs: $MANAGED_INPUTS"
echo "  data-folder:    $DATA_FOLDER"
echo ""

# --- managed-inputs ------------------------------------------------------
check "managed-inputs exists: $MANAGED_INPUTS" uri_exists "$MANAGED_INPUTS"
if ! uri_exists "$MANAGED_INPUTS"; then
  summary
  exit 1
fi

MANIFEST=$(mktemp)
PROBES=$(mktemp -d)
trap 'rm -rf "$MANIFEST" "$PROBES"' EXIT
read_uri "$MANAGED_INPUTS" > "$MANIFEST"

# Parsed with python3's csv module rather than awk: the study list is a spreadsheet export, so
# quoted fields containing commas are normal.
STUDIES=$(python3 - "$MANIFEST" "$INCLUDE_PROCESSED" <<'PY'
import csv, sys

ABV       = "Study Abbreviated Name"
SID       = "Study Identifier"
READY     = "Data is ready to process"
DATA_TYPE = "Data Type"
PROCESSED = "Data Processed"
STUDY_TYPE = "Study Type"  # optional; "public" (any case) marks a public study

REQUIRED = [ABV, SID, READY, DATA_TYPE, PROCESSED]
INCLUDE_PROCESSED = sys.argv[2] == "true"


def yes_no(row, column, sid):
    # As ManagedInputsService.parseYesNo: Yes or No (any case), blank is No, anything else fails.
    value = (row.get(column) or "").strip()
    if value.lower() in ("yes", "no", ""):
        return value.lower() == "yes"
    print(f"BAD_VALUE\t{sid}: '{value}' in '{column}' (expected Yes or No)")
    sys.exit(0)


with open(sys.argv[1], newline="", encoding="utf-8-sig") as fh:
    reader = csv.DictReader(fh)
    missing = [c for c in REQUIRED if c not in (reader.fieldnames or [])]
    if missing:
        print("MISSING_COLUMNS\t" + ", ".join(missing))
        sys.exit(0)
    for row in reader:
        abv = (row.get(ABV) or "").strip()
        sid = (row.get(SID) or "").strip()
        if not abv or not sid:
            continue
        # Mirrors ParticipantsMigrationJob: ready, and not already marked processed unless
        # processed studies are included.
        ready = yes_no(row, READY, sid)
        processed = yes_no(row, PROCESSED, sid) and not INCLUDE_PROCESSED
        kind = "public" if (row.get(STUDY_TYPE) or "").strip().lower() == "public" else "dbgap"
        print(f"{abv}\t{sid}\t{'processed' if ready and processed else 'ready' if ready else 'skip'}\t{kind}")
PY
) || { fail "could not parse managed-inputs as CSV"; summary; exit 1; }

if [[ "$STUDIES" == MISSING_COLUMNS* ]]; then
  fail "managed-inputs is missing required column(s): ${STUDIES#MISSING_COLUMNS$'\t'}"
  note "expected: 'Study Abbreviated Name', 'Study Identifier', 'Data is ready to process', 'Data Type', 'Data Processed'"
  summary
  exit 1
fi

if [[ "$STUDIES" == *BAD_VALUE* ]]; then
  fail "managed-inputs has a value that is not Yes or No: ${STUDIES##*BAD_VALUE$'\t'}"
  summary
  exit 1
fi

check "managed-inputs has the required columns" true

READY_COUNT=$(awk -F'\t' '$3=="ready"' <<<"$STUDIES" | grep -c . || true)
PROCESSED_COUNT=$(awk -F'\t' '$3=="processed"' <<<"$STUDIES" | grep -c . || true)
if [[ "$INCLUDE_PROCESSED" == true ]]; then
  check "at least one study is marked ready" test "$READY_COUNT" -gt 0
  note "$READY_COUNT of $(grep -c . <<<"$STUDIES") studies marked ready to process (those marked 'Data Processed' included)"
else
  check "at least one study is marked ready and not yet processed" test "$READY_COUNT" -gt 0
  note "$READY_COUNT of $(grep -c . <<<"$STUDIES") studies marked ready to process and not yet processed"
  note "$PROCESSED_COUNT ready study/studies already marked 'Data Processed' -- not migrated"
fi

# --- per-study files -----------------------------------------------------
# Layout: {base}/{studyId}/legacy/data/{ABV_UPPERCASE}_PatientMapping.v2.csv
#         {base}/{studyId}/rawData/sstr_*{studyId}*.txt                 (preferred source; or
#                                         {studyid}*telemetry_report.tsv)
#         {base}/{studyId}/rawData/{studyid}*Subject.MULTI.txt           (fallback source)
#         {base}/{studyId}/rawData/{studyid}*Sample.MULTI.txt            (optional, fallback only)
#         {base}/{studyId}/rawData/{studyid}*Subject.data_dict*.xml      (optional, fallback only;
#                                         else {studyid}*Subject*data_dict*.xml)
# A study with neither an SSTR nor a Subject.MULTI is skipped at run time. That is a warning here,
# not a failure: the job still migrates every other study and reports the ones it could not.
# A public study (Study Type public) has no SSTR or MULTI files: it loads from its patient mapping
# alone, so only the mapping is checked.
# Probing is two S3 round trips per study (~3s), and done one study at a time it took 28 minutes
# for ~580 studies. probe_study runs PARALLELISM at once, each writing $PROBES/<n>; the results
# are then printed in managed-inputs order, so the output reads exactly as a serial run's.
# A probe record is \037-separated (an empty field must survive `read`): sstr file, Subject.MULTI,
# Sample.MULTI, data dict, and 1/0 for whether the patient mapping exists.
US=$'\037'
READY_STUDIES="$PROBES/ready.tsv"
awk -F'\t' '$3=="ready"' <<<"$STUDIES" > "$READY_STUDIES"

probe_study() {
  local n="$1" abv sid state kind abv_upper mapping listing sstr_file subject_multi sample_multi data_dict mapping_ok
  IFS=$'\t' read -r abv sid state kind < <(sed -n "${n}p" "$READY_STUDIES")

  abv_upper=$(printf '%s' "$abv" | tr '[:lower:]' '[:upper:]')
  mapping="$DATA_FOLDER/${sid}/legacy/data/${abv_upper}_PatientMapping.v2.csv"

  # A public study's rawData is never read.
  [[ "$kind" == public ]] && listing="" || listing=$(uri_ls "$DATA_FOLDER/${sid}/rawData" 2>/dev/null || true)
  # Four naming families, all the same NHLBI artifact (canonical sstr_*, the alternative
  # {sid}*telemetry_report.tsv, legacy SSTR__sstr_* and BDC-ingestion-only__sstr_* folder-flattened
  # copies); match case-insensitively, preferring the canonical name, then the telemetry report --
  # mirrors the job's discovery.
  sstr_file=$( { grep -iF "$sid" <<<"$listing" | grep -iE "^(sstr_|bdc-ingestion-only__sstr_).*\.txt$";
                 grep -iE "^${sid}.*telemetry_report\.tsv$" <<<"$listing"; } \
              | awk '{ l = tolower($0); key = (l ~ /^sstr_[^_]/) ? 0 : (l ~ /telemetry_report\.tsv$/ ? 1 : 2); print key "\t" $0 }' \
              | sort | head -1 | cut -f2- || true)
  # ParticipantsMigrationJob.isSubjectMultiFileFor / isSampleMultiFileFor / isSubjectDataDictFor.
  # Only presence matters here; when several match, the job picks the newest and reports it.
  subject_multi=$(grep -iE "^${sid}.*subject\.multi\.txt$" <<<"$listing" | head -1 || true)
  sample_multi=$(grep -iE "^${sid}.*sample\.multi\.txt$" <<<"$listing" | head -1 || true)
  data_dict=$(grep -iE "^${sid}.*subject\.data_dict.*\.xml$" <<<"$listing" | head -1 || true)
  [[ -n "$data_dict" ]] || data_dict=$(grep -iE "^${sid}.*subject.*data_dict.*\.xml$" <<<"$listing" | head -1 || true)
  uri_exists "$mapping" && mapping_ok=1 || mapping_ok=0

  # Written whole, then renamed, so a probe that dies midway leaves no record at all.
  printf '%s\n' "$sstr_file$US$subject_multi$US$sample_multi$US$data_dict$US$mapping_ok" > "$PROBES/$n.tmp" \
    && mv "$PROBES/$n.tmp" "$PROBES/$n"
}
export -f probe_study uri_ls uri_exists
export READY_STUDIES PROBES DATA_FOLDER REGION US

READY_LINES=$(grep -c . "$READY_STUDIES" || true)
if (( READY_LINES > 0 )); then
  seq 1 "$READY_LINES" | xargs -P "$PARALLELISM" -I{} bash -c 'probe_study "$1"' _ {}
fi

# --- per-study files -----------------------------------------------------
# Layout: {base}/{studyId}/legacy/data/{ABV_UPPERCASE}_PatientMapping.v2.csv
#         {base}/{studyId}/rawData/sstr_*{studyId}*.txt                 (preferred source; or
#                                         {studyid}*telemetry_report.tsv)
#         {base}/{studyId}/rawData/{studyid}*Subject.MULTI.txt           (fallback source)
#         {base}/{studyId}/rawData/{studyid}*Sample.MULTI.txt            (optional, fallback only)
#         {base}/{studyId}/rawData/{studyid}*Subject.data_dict*.xml      (optional, fallback only;
#                                         else {studyid}*Subject*data_dict*.xml)
# A study with neither an SSTR nor a Subject.MULTI is skipped at run time. That is a warning here,
# not a failure: the job still migrates every other study and reports the ones it could not.
echo ""
echo "  Per-study inputs:"
SSTR_STUDIES=0
MULTI_STUDIES=0
PUBLIC_STUDIES=0
NO_SOURCE_STUDIES=0
n=0

while IFS=$'\t' read -r abv sid state kind; do
  n=$((n + 1))
  abv_upper=$(printf '%s' "$abv" | tr '[:lower:]' '[:upper:]')
  mapping="$DATA_FOLDER/${sid}/legacy/data/${abv_upper}_PatientMapping.v2.csv"
  raw_data_dir="$DATA_FOLDER/${sid}/rawData"

  if [[ ! -f "$PROBES/$n" ]]; then
    fail "$sid ($abv): could not probe its input files"
    continue
  fi
  IFS="$US" read -r sstr_file subject_multi sample_multi data_dict mapping_ok < "$PROBES/$n"

  if [[ "$kind" == public ]]; then
    PUBLIC_STUDIES=$((PUBLIC_STUDIES + 1))
    route="public"
  elif [[ -n "$sstr_file" ]]; then
    SSTR_STUDIES=$((SSTR_STUDIES + 1))
    route="sstr"
    note "$sid ($abv): found SSTR file '$sstr_file'"
    [[ -z "$subject_multi" ]] && note "$sid ($abv): no Subject.MULTI fallback -- the study fails if its SSTR is malformed"
  elif [[ -n "$subject_multi" ]]; then
    MULTI_STUDIES=$((MULTI_STUDIES + 1))
    route="multi"
    note "$sid ($abv): no SSTR; will load from '$subject_multi'"
    [[ -z "$sample_multi" ]] && note "$sid ($abv): no Sample.MULTI file -- no samples will be loaded"
    [[ -z "$data_dict" ]] && warn "$sid ($abv): no Subject data dictionary -- consent abbreviations will be blank"
  else
    NO_SOURCE_STUDIES=$((NO_SOURCE_STUDIES + 1))
    route="none"
    warn "$sid ($abv): no SSTR and no Subject.MULTI in $raw_data_dir -- this study will be skipped (not migrated)"
  fi

  # Required on every route that loads; it supplies the old-hpds-id -> new-hpds-id pairs. A study
  # with no participant source is skipped before its mapping is read, so it needs none.
  if [[ "$route" == none ]]; then
    [[ "$mapping_ok" == 1 ]] || note "$sid ($abv): no patient mapping either ($mapping)"
  else
    check "$sid ($abv, $route): $mapping" test "$mapping_ok" = 1
  fi
done < "$READY_STUDIES"

echo ""
note "$SSTR_STUDIES study/studies will load from their SSTR, $MULTI_STUDIES from their MULTI files, "
note "$PUBLIC_STUDIES public study/studies from their patient mapping alone, "
note "$NO_SOURCE_STUDIES have no participant source and will be skipped"

summary
