# Migration Pipeline (Temporary)

A one-off pipeline that migrates legacy HPDS data into the new participant database. It
populates the `participants`/`consents`/`samples` tables from legacy mapping files, splits
existing allConcepts files by consent group (replacing old HPDS ids with the new integer
HPDS ids), then generates the global AllConcepts, VCF indexes, and merged allConcepts from the
migrated data.

Orchestrated by [`/Jenkinsfile.migration`](../Jenkinsfile.migration) (Jenkins job
`new-hpds-etl-participant-migration-pipeline` in the `hpds-etl` folder). The first two jobs
have `JobType.MIGRATION`; the rest are `JobType.PERMANENT` jobs reused here to build the
derived artifacts from newly migrated data.

**This pipeline is temporary.** Once the migration has run in every environment, delete:
- `Jenkinsfile.migration`
- `etl-runners/participants-migration/`
- `etl-runners/split-allconcepts/`
- `src/.../jobs/migration/ParticipantsMigrationJob.java` (and its tests)
- `src/.../jobs/migration/SplitAllConceptsJob.java` (and its tests)
- The `etl.pipelines.migrate-all` entry in `application.yml`
- The migration job flags in `application.yml`

## Table of Contents

- [Pipeline DAG](#pipeline-dag)
- [Public Studies](#public-studies)
- [S3 Layout](#s3-layout)
- [Pre-flight Only](#pre-flight-only)
- [Stage 1: Build and Test](#stage-1-build-and-test)
- [Stage 2: Start Participant DB](#stage-2-start-participant-db)
- [Stage 3: Migrate Participants](#stage-3-migrate-participants)
- [Stage 4: Split AllConcepts](#stage-4-split-allconcepts)
- [Stage 5: Generate Global AllConcepts](#stage-5-generate-global-allconcepts)
- [Stage 6: Create VCF Indexes](#stage-6-create-vcf-indexes)
- [Harmonized Data Sets](#harmonized-data-sets)
- [Stage 7: Merge AllConcepts](#stage-7-merge-allconcepts)
- [Stage 8: AllConcepts Manifest](#stage-8-allconcepts-manifest)
- [Stage 9: Back Up Participant DB](#stage-9-back-up-participant-db)
- [Stage 10: QA Pipeline Counts](#stage-10-qa-pipeline-counts)
- [Post: Migration Report](#post-migration-report)
- [Data Flow Summary](#data-flow-summary)
- [Parameters](#parameters)
- [Exit Codes](#exit-codes)
- [Local Execution](#local-execution)

---

## Pipeline DAG

```
Build ▸ Tests
      │
      ▼
┌─────────────────────────┐
│  Start participant DB    │  participant-db-start: restore participant_db.tar from S3
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  Migrate participants    │  (ready, unprocessed studies, one run)
│  participants-migration  │
└────────────┬────────────┘
             │  produces {studyid}_hpds_id_mapping.csv per study,
             │  uploaded by the orchestrator to {DATA_ROOT}/{study_id}/mappings/<build-tag>/
             ▼
┌─────────────────────────┐
│  Split AllConcepts       │  (planned, largest first: runner pool + own instances for large)
│  split-allconcepts       │
└────────────┬────────────┘
             │  produces {study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}.csv per consent
             ▼
┌─────────────────────────┐
│  Generate global         │  (all ready studies, one run)
│  AllConcepts             │
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  Create VCF indexes      │  (genomic studies only, one run)
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  Harmonized data sets    │  (the split's studies marked DCC Harmonized = Yes)
│  harmonized-etl-pipeline │  their harmonized rows back in their own consent partitions
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  Merge AllConcepts       │  (consent folders of ready studies whose sources changed)
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  AllConcepts manifest    │  verifies every ready consent group, then writes
│                          │  allConcepts_manifest.csv at the merge input root (versioned)
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  Back up participant DB  │  stops the runner pool; pg_dump to S3, DB stays up;
│                          │  participant_db.tar overwritten only on SUCCESS/UNSTABLE
└────────────┬────────────┘
             ▼
┌─────────────────────────┐
│  QA pipeline counts      │  every ready study vs its dbGaP summary (findings: UNSTABLE)
└─────────────────────────┘

post { always }:  migration-report       (downstream-artifacts/migration-report/)
                  participant-db-backup  (only when the build stopped before its stage)
                  qa-pipeline-counts     (only when the run stopped because some split studies failed)
```

Stage ordering is strict: each stage runs only if the previous stage succeeded (UNSTABLE
continues). `split-allconcepts` depends on the mapping files from `participants-migration`.
The global AllConcepts and VCF index stages read the tables populated by
`participants-migration`. The participant database exists only for the run; see
[`PARTICIPANT_DB.md`](PARTICIPANT_DB.md).

The per-study stages (participants, split, VCF indexes) run every study marked **ready** in managed
inputs, those marked **"Data Processed"** included: the migration sheet marks the studies the legacy
system already processed, which are what the migration regenerates (`INCLUDE_PROCESSED`, default
checked). Uncheck it only to re-run over a sheet this pipeline has since marked processed: the
per-study stages then skip those studies, like the permanent pipeline's loads. The global
AllConcepts, merge and manifest stages cover every ready study either way.

`STUDY_FILTER` limits the participants and split stages to the listed studies; the global
AllConcepts stage always covers all ready studies from the database, so a filtered rerun still
ends with complete artifacts.

The first four jobs can also be run locally via `--pipeline=migrate-all`, which uses the
in-process `PipelineRunner` defined in `application.yml`.

---

## Public Studies

A study whose managed-inputs `Study Type` is `public` has no dbGaP consents and aligns to nothing
else. Its id need not be `phs######` (letters, digits, `_` and `-`, no period). Throughout both pipelines:

| What | Public study |
|---|---|
| `participants` | one row per patient id, `source` = the study id |
| `consents` | one row per participant, `consent_code` = `public`, blank abbreviation |
| `samples` | only when `Data Type` is `P/G`: sample id = subject id, `sample_source` = the study id |
| allConcepts folder | `{study_id}/allConcepts/cpublic/` (the ordinary `c{code}` rule) |
| Partition (manifest, VCF index) and `_consents` value | the study id alone, e.g. `ORCHID` |
| `_studies_consents` | `\_studies_consents\{study_id}\`, no consent level below it |
| VCF indexes | every sample, no `NWD` filter |
| QA pipeline counts | not checked: dbGaP has no summary of it |

From the participant DB on, the consent code `public` is what marks the study (`ConsentGroups`), so
`split-allconcepts`, `all-concepts-data-generator`, `generate-global-all-concepts`, `create-vcf-indexes`
and the manifest need no flag. They accept a non-`phs` id only when the study's consents are all `public`.

In the migration, a public study needs only its patient mapping
(`legacy/data/{ABV}_PatientMapping.v2.csv`) and legacy allConcepts in the usual places: no SSTR or
MULTI. `participants-migration` runs `public-populate-rds-participants` on the patient mapping's ids,
then maps each row's legacy HPDS id to the id its own patient id got (`source` = `public` in the
reports, metric `publicStudyIds`; a failed load is `PUBLIC_LOAD_FAILED`). The split keeps every row
whose first node is not a global (`_…`) and names no other study's accession.

---

## S3 Layout

Everything per-study lives in one folder per study id under `DATA_ROOT` (currently
`s3://bdc-etl-data-d0d6191/avillach-73-bdcatalyst-etl/BAM_testing`; eventually the bucket
prefix itself):

```
{DATA_ROOT}/
└── {study_id}/
    ├── legacy/
    │   ├── allConcepts/{study_id,,}_allConcepts_new_search_with_data_analyzer.csv   split input (study id lowercased)
    │   └── data/{ABV}_PatientMapping.v2.csv                   participants-migration input
    ├── rawData/sstr_{study_id}.{v}.txt                        SSTR (preferred source; or
    │                                                          {study_id}*telemetry_report.tsv)
    ├── rawData/{study_id}*Subject.MULTI.txt                   MULTI fallback (+ *Sample.MULTI.txt,
    │                                                          *Subject.data_dict*.xml, optional)
    ├── mappings/<build-tag>/
    │   └── {study_id}_hpds_id_mapping.csv                     participants-migration → split
    └── allConcepts/c{code}/
        ├── {study_id}_allConcepts_c{code}.csv                 split / generator output
        └── {study_id}_c{code}_allConcepts_MERGED.csv          merge output
```

The global AllConcepts and VCF index outputs are not per-study and keep their own prefixes.

---

## Pre-flight Only

Same behaviour as the permanent pipeline: `PREFLIGHT_ONLY=true` starts no database, triggers
`participants-migration`, `split-allconcepts`, and `create-vcf-indexes` in their pre-flight
mode, and skips `Generate global AllConcepts`, `Merge AllConcepts` and `AllConcepts manifest`.
Mapping URIs are
computed but nothing is uploaded, so the split runner's mapping check is a soft warning.

---

## Stage 1: Build and Test

```
./mvnw clean package -DskipTests
./mvnw verify                       (or ./mvnw test if RUN_INTEGRATION_TESTS is off)
```

Same gate as the permanent pipeline: the full test suite runs once here, and downstream
jobs skip tests. It also runs `make -C etl-runners/participant-db test`,
`make -C etl-runners/split-allconcepts test` and `make -C etl-runners/migration-report test`.

---

## Stage 2: Start Participant DB

**Job:** `participant-db-start`. Makes sure the long-lived database container on the Jenkins host
is up, and saves its connection details on the Jenkins server for the runners. A clean running
database is kept. `OVERWRITE_DB` replaces it from `DB_RESTORE_FROM` (blank = the latest clean
backup), and after a failed run `IF_LAST_RUN_FAILED` decides between restoring the clean backup
and continuing. A start that comes up with a warning (`Notice:` in its build description, e.g.
sample rows the one-off per-study samples migration could not attribute) marks the run UNSTABLE.
See [`PARTICIPANT_DB.md`](PARTICIPANT_DB.md), including where the initial seed dump of the legacy
RDS database must be placed.

---

## Stage 3: Migrate Participants

**Job:** `participants-migration`
**Class:** [`ParticipantsMigrationJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/migration/ParticipantsMigrationJob.java)
**Runs:** once, processing every ready study (only those not yet marked "Data Processed" with `INCLUDE_PROCESSED` unchecked; or `STUDY_FILTER`) internally

### Input

| File | Location | Description |
|------|----------|-------------|
| Managed inputs CSV | `--managed-inputs` | Study master list with readiness flags |
| `{ABV}_PatientMapping.v2.csv` | `{DATA_FOLDER}/{study_id}/legacy/data/` | Per-study mapping (headerless: id, abv, legacy HPDS id). Required |
| `sstr_{studyid}.{v}.txt` | `{DATA_FOLDER}/{study_id}/rawData/` | Per-study SSTR: the preferred participant source. Matched case-insensitively; the alternative `{study_id}*telemetry_report.tsv` and legacy `SSTR__sstr_*` / `BDC-ingestion-only__sstr_*` names accepted; canonical preferred, then the telemetry report |
| `{studyid}*Subject.MULTI.txt` | `{DATA_FOLDER}/{study_id}/rawData/` | dbGaP subject table: the fallback source when there is no SSTR, or the SSTR is malformed. `#` preamble, then tab-delimited; `dbGaP_Subject_ID` (or the older `dbGaP SubjID`) plus a numeric consent column named `consent`, `consent_1217`, `consentcol`, `gencons`, `consent_code` or `consent_group` (any case, preferred in that order) |
| `{studyid}*Sample.MULTI.txt` | `{DATA_FOLDER}/{study_id}/rawData/` | dbGaP sample table (optional, fallback only): `dbGaP_Subject_ID`, `dbGaP_Sample_ID`, usually `SAMPLE_ID` (older releases: `dbGaP SubjID`, `dbGaP SampID`, `SAMPID`) |
| `{studyid}*Subject.data_dict*.xml` | `{DATA_FOLDER}/{study_id}/rawData/` | dbGaP data dictionary (optional, fallback only): decodes the numeric consent codes. When there is none, `{studyid}*Subject*data_dict*.xml` is used. Without a usable dictionary the study still loads, with blank consent abbreviations and a warning |

All rawData names are matched case-insensitively. When several MULTI files or dictionaries match,
the newest release (highest version numbers) is used and the others are reported; a dictionary
sharing the Subject.MULTI's table accession (`pht######`) is preferred.

### Flow

```
Read managed inputs ─▶ filter to ready, unprocessed studies
        │
        ▼
For each of them:
        │
        ├─── SSTR file? ── Yes ──▶ SstrPopulateRdsParticipantsJob (sub-job)
        │                              │
        │                              ├── succeeds ──────────────────────────▶ source = sstr
        │                              ├── data, validation or config error ("malformed";
        │                              │   its transaction rolls back) ─▶ fall through ▼
        │                              └── any other error (infrastructure, unknown) ─▶ abort the run
        │
        ├─── Subject.MULTI? ── Yes ──▶ MultiPopulateRdsParticipantsJob (sub-job)
        │                              │
        │                              ├── succeeds ──────────────────────────▶ source = multi
        │                              ├── data, validation or config error ─▶ study FAILS (MULTI_LOAD_FAILED)
        │                              └── any other error (infrastructure, unknown) ─▶ abort the run
        │
        ├─── malformed SSTR, no Subject.MULTI ──▶ study FAILS (NO_PARTICIPANT_SOURCE)
        └─── no SSTR and no Subject.MULTI at all ──▶ study SKIPPED (NO_PARTICIPANT_FILES): a warning,
             the run goes on, and the pipeline's later stages get a managed-inputs copy that marks
             it not ready
        │
        ▼
Read {ABV}_PatientMapping.v2.csv; join its id against the source's dbGaP subject id
(only: the study's own subject id is never matched)
        │
        ├─── no row resolves ──▶ study SKIPPED (NEEDS_DATA_REVIEW): a warning, its mapping file is
        │                        header-only, and later stages leave it out as above
        ▼
Write {studyid}_hpds_id_mapping.csv and studies/{studyid}.json, then (once, for the run)
the source and issue reports
```

Studies run `--parallelism` at a time, largest patient mapping first, so the biggest studies
are not left running alone at the end; reports still list them in managed-inputs order.

**Resuming.** The runner uploads its reports and log to S3 every five minutes while the job
runs, so a run that times out or loses its instance still leaves the studies it finished. A new
run with `RESUME_FROM_RUN_ID` (orchestrator: `PARTICIPANTS_RESUME_FROM_RUN_ID`) set to that run's
id copies each study the earlier run migrated successfully, with its mapping file, instead of
loading it again; studies it failed or never reached are migrated. A study the earlier run read
from a different data folder is migrated again. An infrastructure-error retry (exit 4) resumes
from the failed attempt automatically. Copied studies carry a `REUSED_FROM_PREVIOUS_RUN` issue
and are listed in the `reusedStudyIds` metric.

The MULTI sub-job writes the same rows the SSTR job would:

- one `participants` row per subject with a usable consent, keyed by `dbGaP_Subject_ID` with
  source `DBGap`. Consent `0` (not consented) subjects are dropped;
- one `consents` row per participant: the numeric code, and as the abbreviation the text in the
  trailing parentheses of its data-dictionary label (`General Research Use (GRU)` → `GRU`), the
  full label if it has none, or blank when there is no dictionary or it doesn't decode that code;
- from the Sample.MULTI, a `DBGap` sample per `dbGaP_Sample_ID` and a `submitted` sample per
  `SAMPLE_ID`, for loaded subjects only. No Sample.MULTI, or an unreadable one, loads no samples.

Like the SSTR job it purges the study's `consents` and `samples` first, in the same transaction
as the load, and writes the samples under the study's id.
It is migration-only (`JobType.MIGRATION`); the permanent pipeline never reads MULTI files.

Studies are processed independently. A data failure in one study does not stop the rest. A
sub-job failure that is not about the study's data aborts the run: an infrastructure error with
exit 4 (retried), anything unclassified (e.g. a database that can't open a transaction) with exit 1.
The MULTI job requires a `phs######` study id, as the SSTR job does. The job exits with `VALIDATION_FAILED` if any
study failed while others succeeded, and `SUCCESS_WITH_WARNINGS` if a study fell back from a
malformed SSTR or its MULTI files had problems.

### Output

- Populated participant database tables: `participants`, `consents`, `samples`
- One `{studyid}_hpds_id_mapping.csv` per succeeded study with columns:
  - `old_hpds_id` -- the legacy integer HPDS id
  - `new_hpds_id` -- the new integer HPDS id (from `hpds_id_seq`)
  - `common_dbgap_id` -- the dbGaP subject id
- `participants_migration_sources.csv`: one row per migrated (ready, unprocessed) study -- outcome, source used
  (`sstr`/`multi`/`none`), the SSTR/MULTI/dictionary files found, whether the SSTR was used or
  malformed, the consent column read, mapping and unresolved row counts, and the error if it failed
- `participants_migration_file_issues.csv`: every problem found in those files, one row per
  study and issue code, with severity, file, count and the first few examples
- `participants_migration_consent_counts.csv`: participants loaded per consent code
  (`study_id,abv,outcome,source,consent_code,participants_loaded`), from the SSTR/MULTI sub-job;
  a `--resume-from` run carries a reused study's counts over from the earlier run
- `participants_migration_file_report.md`: both of the above for a person to read, studies
  grouped by source and outcome
- `studies/{studyid}.json`: each study's result and the data folder it came from, written as
  the study finishes; what a resumed run reads back
- Metrics `sstrStudyIds`, `multiStudyIds`, `sstrFallbackStudyIds`, `noParticipantSourceStudyIds`,
  `reusedStudyIds`, `skippedStudies`/`skippedStudyIds` (no participant files or needing data
  review; not counted in `failedStudies`), `needsReviewStudyIds`

Issue codes in the file issues report:

| Code | Severity | Meaning |
|------|----------|---------|
| `SSTR_MALFORMED` | warning | The SSTR sub-job failed on its data; the study fell back to MULTI |
| `NO_SAMPLE_ID_COLUMN` | warning (genomic) / info | The SSTR has no `dbgap_sample_id` column; it still loads, without dbGaP sample rows. A warning only for a study whose managed-inputs `Data Type` includes `G` (`P/G`) |
| `NO_PARTICIPANT_FILES` | warning | No SSTR and no Subject.MULTI at all; the study was skipped (not migrated), and the run and pipeline carried on |
| `NEEDS_DATA_REVIEW` | warning | The source loaded, but no patient mapping row resolved to a loaded subject (counts given: not in the file, no participant id, consent 0); the study was skipped, its mapping file is header-only, and a resumed run migrates it again |
| `NO_PARTICIPANT_SOURCE` | error | The SSTR is malformed and there is no Subject.MULTI to fall back to; the study failed |
| `MULTI_LOAD_FAILED` | error | The MULTI sub-job failed (e.g. no consent column, no consented subject); the study failed |
| `MULTIPLE_SUBJECT_MULTI_CANDIDATES`, `MULTIPLE_SAMPLE_MULTI_CANDIDATES`, `MULTIPLE_DATA_DICT_CANDIDATES` | warning | Several files matched; the one used is named (several SSTRs is not reported: the preferred one is used) |
| `MULTIPLE_CONSENT_COLUMNS` | warning | Several known consent headers; the first of `consent`, `consent_1217`, `consentcol`, `gencons`, `consent_code`, `consent_group` was used |
| `CONSENT_ZERO_DROPPED` | info | Consent-0 subjects, dropped by design |
| `BLANK_CONSENT`, `NON_NUMERIC_CONSENT`, `BLANK_DBGAP_SUBJECT_ID`, `CONFLICTING_CONSENT` | warning | Subject rows skipped (or, for a conflict, the first consent kept) |
| `NO_SAMPLE_MULTI` | info | No Sample.MULTI; no samples loaded |
| `SAMPLE_MULTI_UNREADABLE`, `NO_SAMPLE_ROWS` | warning | Sample.MULTI unusable or empty; no samples loaded |
| `NO_SUBMITTED_SAMPLE_ID_COLUMN` | info | Only dbGaP sample ids loaded |
| `BLANK_DBGAP_SAMPLE_ID`, `BLANK_SAMPLE_SUBJECT_ID` | warning | Sample rows with missing ids |
| `SAMPLES_OF_UNCONSENTED_SUBJECTS` | info | Samples of consent-0 subjects, not loaded |
| `SAMPLES_OF_UNKNOWN_SUBJECTS` | warning | Samples whose subject has no usable consent in the Subject.MULTI, not loaded |
| `NO_DATA_DICT`, `DATA_DICT_UNREADABLE`, `CONSENT_VARIABLE_NOT_IN_DATA_DICT` | warning | Abbreviations left blank |
| `CONSENT_CODE_NOT_DECODED` | warning | Codes the dictionary doesn't decode; their abbreviations are blank |
| `CONSENT_LABEL_WITHOUT_ABBREVIATION` | warning | Labels with no trailing `(ABBREV)`; the full label was used |
| `PATIENT_MAPPING_NOT_CONSENTED` | info | Patient mapping rows naming a consent-0 subject; not mapped |
| `REUSED_FROM_PREVIOUS_RUN` | info | Copied from the `--resume-from` run, which migrated it; not loaded again |

Patient mapping rows that match no subject in the source file are not reported as an issue: studies
sharing an abbreviation shared one patient mapping, and old mappings linger, so they are expected
(the log has one info line per study, with the first few ids). Only a study none of whose rows
match is a warning (`NEEDS_DATA_REVIEW`).

The job report's `SUBJECTS_WITHOUT_CONSENT` issue counts a study's patient mapping rows that were
not migrated (consent 0, or not in the source file). That is often expected, so it is **info**,
unless a consent group the source file loaded participants for matched none of the patient mapping
rows: then it is a **warning** naming those consent codes (context `unmatchedConsents`), and the
run comes back UNSTABLE.

The orchestrator copies the mapping files from the runner's artifacts and uploads them, in one
recursive copy, to `{DATA_ROOT}/{study_id}/mappings/<build-tag>/` for the split stage — the split container cannot
see the orchestrator's workspace. The source and issue reports stay with the runner's archived
artifacts.

---

## Stage 4: Split AllConcepts

**Job:** `split-allconcepts`
**Class:** [`SplitAllConceptsJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/migration/SplitAllConceptsJob.java)
**Runs:** once per ready study (with `INCLUDE_PROCESSED` unchecked, not yet marked "Data Processed"). The stage is planned, then run in two lanes in parallel, largest
studies first, then consolidated into one report. Every step is a script under
[`etl-runners/split-allconcepts/`](../etl-runners/split-allconcepts/) with its own tests
(`make -C etl-runners/split-allconcepts test`, also run in the Tests stage).

#### 1. Plan ([`plan-studies.sh`](../etl-runners/split-allconcepts/plan-studies.sh))

One parallel pass of S3 HEAD requests checks and sizes every study's legacy allConcepts input, then
orders the studies largest first, so the longest runs start first instead of trailing the stage.
Each study gets a lane:

| Lane | Which studies | Runs on |
|---|---|---|
| Runner pool | input under `SPLIT_LARGE_STUDY_GB` (default 5 GiB) | `SPLIT_CONCURRENCY` long-lived workers, one study after another |
| Own instance | input of `SPLIT_LARGE_STUDY_GB` or more | a `split-allconcepts` build per study on a `SPLIT_LARGE_INSTANCE_TYPE` instance with a root volume of twice the input plus 50 GiB (at least 100), at most `SPLIT_LARGE_CONCURRENCY` at once |

A study with no input, or an id that is not `phs######`, fails here and is not run. An S3 error
other than not-found (access, network) stops the stage before anything is provisioned. The plan is
archived as `downstream-artifacts/split-plan/` (`plan.tsv`, `missing.tsv`). With `PREFLIGHT_ONLY`,
the stage stops after planning and fails if any study has no usable input.

#### 2. Run

**Runner image:** built once for the whole stage and used by both lanes (`PREBUILT_IMAGE_TAR`); the
orchestrator deletes it (S3 tarball, local tarball, and the host's podman image) in `post { always }`.

**Pool lane** ([`etl-runners/runner-pool`](../etl-runners/runner-pool/),
[`run-pooled-study.sh`](../etl-runners/split-allconcepts/run-pooled-study.sh)): the shared,
job-agnostic pool, provisioned here with `TF_VAR_uses_participant_db=true` and
`TF_VAR_instance_type=r6i.large` (the default-size split runner's type). The workers boot, load the
image and read the participant DB credentials from SSM once. The orchestrator itself hands each
study to a free worker through that worker's S3 mailbox
(`etl-runner/pools/<pool-id>/<instance-id>/task.json`, written by
[`pool-dispatch.sh`](../etl-runners/common/pool-dispatch.sh)), waits on its status sentinel with
`monitor-runner.sh`, fetches its reports and runs `validate.sh` on them. There is no Jenkins build per
pool-lane study.

- **Retries:** an exit 4 (infrastructure) is retried once on the same worker while it is running.
- **A worker that dies** fails its current study and takes no more; the others carry on. If every
  worker dies, the remaining pool-lane studies are recorded as not started.
- **Timeouts grow with the input:** each study gets `SPLIT_TIMEOUT_BASE_SECONDS` plus
  `SPLIT_TIMEOUT_SECONDS_PER_GB` per GiB of its allConcepts input (rounded up), and never less than
  its lane's minimum (`SPLIT_POOL_TIMEOUT_SECONDS`, or `SPLIT_LARGE_TIMEOUT_SECONDS` for the
  own-instance lane). With the defaults, a 4 GiB study gets 70 minutes, a 30 GiB one 5.5 hours and a
  60 GiB one 10.5 hours. Each study logs the timeout it was given.
- **A study that times out** may still be running on its worker, so
  that worker is terminated ([`pool-retire-worker.sh`](../etl-runners/common/pool-retire-worker.sh))
  and, like a dead one, takes no more studies -- even if terminating it failed. Otherwise the next
  study's clock would start while it could not run, and every study after it would be refused at
  dispatch.
- **Teardown:** the pool is destroyed as soon as the last study finishes, and again (idempotently) in
  `post { always }`. As a backstop, a worker with no task for 30 minutes terminates itself.
- `SPLIT_USE_RUNNER_POOL=false` runs every study through its own `split-allconcepts` build instead,
  `SPLIT_CONCURRENCY` at a time.

**Own-instance lane:** a `split-allconcepts` build per study (its usual Terraform runner, retried once
on exit 4), with `INSTANCE_TYPE`, `ROOT_VOLUME_GB` and `JOB_TIMEOUT_SECONDS` sized for it. Its reports
are copied back and validated like a pool-lane study's.

#### 3. One report ([`split-report.sh`](../etl-runners/split-allconcepts/split-report.sh))

Every study, whichever lane ran it and however it ended, leaves the same files in
`downstream-artifacts/split-allconcepts/<study_id>/`:

| File | What it is |
|---|---|
| `study-result.json` | outcome (`SUCCESS`, `SUCCESS_WITH_WARNINGS`, `FAILED`, `NOT_STARTED`), the stage it failed in (`preflight`, `dispatch`, `run`, `validation`, `not-started`) and why, the runner's exit code and attempts, the job's metrics, `errorMessage` and issues, every failed validation check and warning, and where to look next (runner log, worker log or build URL, reports, re-run setting) |
| `reports/` | the job's `split-allconcepts-<run-id>.json`, `container-status.json` and the runner's `status.json` (own-instance lane: under `build/etl-runners/split-allconcepts/reports/`) |
| `validation.txt` | `validate.sh`'s output |
| `monitor-attempt-<n>.log` | pool lane: the monitor's output per attempt, ending with the full runner log |

These are consolidated into **`downstream-artifacts/split-allconcepts-report-<build-tag>.md`** and
**`.json`**, archived on the orchestrator build as soon as the stage ends:

- **`.json`** has the shape of every job report (`jobName`, `runId`, `status`, `exitCode`,
  `inputValidation`, `outputValidation`, `metrics`, `errorMessage`) plus `studies`, each study's full
  result. A failed study is one of two kinds:
  - a **data failure** -- no usable input (preflight), the job rejected the study's data
    (`DATA_ERROR`/`VALIDATION_FAILED`), or its output failed `validate.sh` -- is a `WARNING`
    (`STUDY_INPUT_UNUSABLE` / `STUDY_EXCLUDED`), listed in `metrics.excludedStudyIds`, and left out
    of every later stage (see `laterStageManagedInputs`);
  - **any other failure** (infrastructure, timeout, unknown) or a study that did not start is an
    `ERROR` (`STUDY_FAILED` / `STUDY_NOT_STARTED`), listed in `metrics.rerunStudyIds`.

  A study with warnings is a `WARNING`, so `etl-runners/common/validate-report.sh` checks it like
  any job report: any `WARNING` (an excluded study included) makes it exit 10 (UNSTABLE), and any
  `ERROR` makes it fail. `metrics` totals the studies by outcome, lane, failure stage and exit code, plus
  rows, unmapped ids, rows without a consent and retried studies. Each study's job metrics include
  `rowsPerConsent` and `participantsPerConsent` (distinct participants written to each partition).
- **`.md`** is the version to read: the result and totals first, then **each failed study** with its
  reason, the job's error, the failed checks, the runner exit code and attempts, the runner and worker
  logs or build, its artifacts folder and the `STUDY_FILTER` value to re-run it, then the studies that
  did not start or had warnings, then a table of every study.

The console shows one `[<study_id>]` line per step for each study (the last 40 lines of the monitor
output when an attempt fails), and the report's summary at the end. The stage fails if any study
failed for a non-data reason or did not start, and is unstable if any was excluded for its data or
had warnings.

#### Debugging one study

1. Open the `.md` report on the orchestrator build; failed studies are at the top, each with its
   reason and log locations.
2. The study's folder in the build's artifacts (`downstream-artifacts/split-allconcepts/<study_id>/`)
   has everything listed above.
3. Re-run only that study with `STUDY_FILTER=<study_id>`, or run the `split-allconcepts` job on its own
   for a single study on a fresh instance (it also accepts `POOL_INSTANCE_ID` and `POOL_MAILBOX` to
   reuse a running pool worker).

### Input

| File | Source | Description |
|------|--------|-------------|
| Legacy allConcepts CSV | `{DATA_ROOT}/{study_id}/legacy/allConcepts/{study_id,,}_allConcepts_new_search_with_data_analyzer.csv` | The study's unified allConcepts file. The file name has the study id in lowercase (`open_access-1000Genomes` → `open_access-1000genomes_allConcepts_...`) |
| `{studyid}_hpds_id_mapping.csv` | `{DATA_ROOT}/{study_id}/mappings/<build-tag>/` | Maps legacy ids to new HPDS ids |
| `consents` table | Participant database | Consent assignments for the study |

### Flow

```
Read hpds_id_mapping.csv ─▶ build lookup: legacy HPDS id → new hpds_id
        │
        ▼
Read legacy allConcepts CSV (streaming)
        │
        ▼
For each row:
  ├─ Drop it if its concept path does not start and end with the same µ or \ delimiter
  ├─ Drop it unless every accession in its concept path's first node is the study id (µ{study_id}µ…)
  ├─ Replace the legacy HPDS id with the new hpds_id (via mapping)
  └─ Look up the patient's consent group
        │
        ▼
Route row to the appropriate per-consent output file
        │
        ▼
Write per-consent files:
  {DATA_ROOT}/{study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}.csv
```

### Output

Per-consent allConcepts files at
`{DATA_ROOT}/{study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}.csv` — the same layout
`all-concepts-data-generator` uses, so the merge stage treats both alike. (Split output from
earlier runs sits under `split_allconcepts/{study_id}/c{code}/` or
`__migration__/split_allconcepts/`; copy it across if it should be merged.)

- Legacy HPDS ids replaced by new HPDS ids
- Only the study's own concepts
- One file per consent group instead of one unified file

### Error Handling

- Rows whose concept path has no node structure are dropped, with a `MALFORMED_CONCEPT_PATHS`
  warning: the path must start and end with the same delimiter, `µ` or `\`, with at least one
  node between them (`µaµ`). Metric `malformedPathRows`; the warning carries up to 10 of the
  paths. Checked first, so these rows are never counted as other studies' (below). `validate.sh`
  soft-fails "no malformed concept paths", the split report totals them, and the migration report
  lists the study for review (`SPLIT_MALFORMED_CONCEPT_PATHS`, `PARTIAL_DATA`)
- Rows whose concept path's first node is not the study's are dropped, with a
  `FOREIGN_CONCEPTS` warning. Some legacy allConcepts files carry other studies' concepts for the
  participants they share. The first node is the text up to the path's second delimiter. It
  belongs to the study when it names at least one accession (`phs` and digits, any case) and every
  accession it names is the study id: `phs000123`, `PHS000123.v1.p1` and `phs000123_v2` are kept;
  `phs0001234`, and `phs000123 (parent phs000280)`, are not. A first node with no accession is
  dropped too: `\_…\` globals have their own allConcepts, and harmonized data sets are handled
  separately. The job's metrics have
  `foreignConceptRows` and `foreignFirstNodes` (rows per first node, the 50 largest, the rest under
  `(other)`); the warning also carries up to 10 of the dropped paths. These rows are not counted as
  unmapped or without consent. The study's `validate.sh` soft-fails "no concepts from other
  studies", the split report totals them, and the migration report lists the study for review
  (`SPLIT_FOREIGN_CONCEPTS`, `PARTIAL_DATA`)
- Rows with unmapped HPDS ids are logged as warnings and skipped
- `CONTINUE_ON_STUDY_FAILURE` (default `true`) lets the remaining studies finish when one
  fails; off, no new study is started after a failure (runs already in progress finish), and the
  studies never started are recorded as `NOT_STARTED` in the report
- `DATA_ROOT`, `ALL_CONCEPTS_OUTPUT`, and `VCF_INDEXES_OUTPUT` must
  be `s3://` URIs — checked before any split is scheduled

---

## Stage 5: Generate Global AllConcepts

**Job:** `generate-global-all-concepts`
**Class:** [`GenerateGlobalAllConceptsJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/allconcepts/GenerateGlobalAllConceptsJob.java)
**Runs:** once, covering all ready studies (skipped under `PREFLIGHT_ONLY`)

The same job as the permanent pipeline (see
[`PERMANENT_PIPELINE.md`](PERMANENT_PIPELINE.md#stage-5-generate-global-allconcepts)),
reused here to generate the global AllConcepts from the newly migrated data. Writes
`global_AllConcepts.csv` to `ALL_CONCEPTS_OUTPUT`.

---

## Stage 6: Create VCF Indexes

**Job:** `create-vcf-indexes`
**Class:** [`CreateVCFIndexesJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/genomic/CreateVCFIndexesJob.java)
**Runs:** once, genomic studies only

The same job as the permanent pipeline (see
[`PERMANENT_PIPELINE.md`](PERMANENT_PIPELINE.md#stage-6-create-vcf-indexes)), run with
the pipeline's `INCLUDE_PROCESSED`: like the other per-study stages, it covers every ready study,
or only those not yet marked "Data Processed" when that is unchecked. Writes
`{studyId}.c{code}_vcfIndex.tsv` and `{studyId}.c{code}_SampleIds.csv` to
`VCF_INDEXES_OUTPUT`.

---

## Harmonized Data Sets

**Job:** `harmonized-etl-pipeline` ([`Jenkinsfile.harmonized`](../Jenkinsfile.harmonized)), called
with `CALLED_BY=migration`; see [`HARMONIZED_PIPELINE.md`](HARMONIZED_PIPELINE.md)

The split drops every `\DCC Harmonized data set\` path from a study's legacy allConcepts
([Stage 4](#stage-4-split-allconcepts)). This stage puts the harmonized rows back, written from the
harmonization's own source with the study's migrated consents, into each study's own consent
partitions (`{study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}_dcc.csv`), which the merge
then joins with the split's file. It covers the split's studies (ready, not excluded, `STUDY_FILTER`
and `INCLUDE_PROCESSED` applied) that managed inputs mark `DCC Harmonized = Yes`; with
`HARMONIZED_PIPELINE_JOB` blank, their partitions have no harmonized rows. With `MANAGED_INPUTS`
blank no study can be matched to a harmonization: the stage does nothing and marks the build
UNSTABLE. A failure fails the build before the merge. Skipped under `PREFLIGHT_ONLY`.

---

## Stage 7: Merge AllConcepts

**Job:** `merge-allconcepts`
**Class:** [`MergeAllConceptsJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/allconcepts/MergeAllConceptsJob.java)
**Runs:** once (skipped under `PREFLIGHT_ONLY`)

For every study marked ready in `MANAGED_INPUTS`, keeps one
`{study_id}_c{code}_allConcepts_MERGED.csv` per `{study_id}/allConcepts/c{code}/` folder under
`MERGE_ALLCONCEPTS_INPUT` (blank = `DATA_ROOT`): merges a folder that has none, re-merges one whose
`*_allConcepts_*` files were added, overwritten or deleted since (detected from S3 version ids, so
the bucket must be versioned), and skips the rest. Folders are merged
`MERGE_ALLCONCEPTS_PARALLELISM` at a time (default 8). See
[`PERMANENT_PIPELINE.md`](PERMANENT_PIPELINE.md#stage-8-merge-allconcepts).

---

## Stage 8: AllConcepts Manifest

**Job:** `generate-allconcepts-manifest`
**Class:** [`GenerateAllConceptsManifestJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/allconcepts/GenerateAllConceptsManifestJob.java)
**Runs:** once, after the merge (skipped under `PREFLIGHT_ONLY`)

Verifies that every ready consent group's MERGED file is the merge of exactly its current source
files, and that `global_AllConcepts.csv` under `ALL_CONCEPTS_OUTPUT` exists. Then it writes the
versioned `allConcepts_manifest.csv` at the root of `MERGE_ALLCONCEPTS_INPUT` (blank =
`DATA_ROOT`): `partition, s3_uri, version_id, last_updated, md5`, with a `_global` row for the
global file first and `{study_id}.c{code}` (e.g. `phs000001.c1`) for each consent group. If any check fails, no manifest is written and the build fails. See
[`PERMANENT_PIPELINE.md`](PERMANENT_PIPELINE.md#stage-10-allconcepts-manifest).

---

## Stage 9: Back Up Participant DB

**Job:** `participant-db-backup`, skipped under `PREFLIGHT_ONLY`. Once the run is complete, this
stage stops the runner pool and backs the database up, before QA, so QA's hours (waiting out a
dbGaP outage) never delay the backup or, under the pipeline's 72 h timeout, cut it short. When the
build stops earlier, `post { always }` does both instead, whenever this build's start succeeded.
Dumps the database to S3 and leaves it running. The dump becomes `participant_db.tar` only if the
build is SUCCESS or UNSTABLE; otherwise it goes to `participant_db_not_promoted.tar`, and the next
start acts on `IF_LAST_RUN_FAILED`. A backup that fails, or does not finish in 4 h, fails the build.
See [`PARTICIPANT_DB.md`](PARTICIPANT_DB.md).

---

## Stage 10: QA Pipeline Counts

**Job:** [`qa-pipeline-counts`](JENKINS.md#qa-pipeline-counts-end-of-both-pipelines)
(`QA_PIPELINE_COUNTS_JOB`; blank skips it), the last stage, after the backup, skipped under
`PREFLIGHT_ONLY`. A run stopped only because some split studies failed (`CONTINUE_ON_STUDY_FAILURE`)
never reaches it, so it runs from `post`, after the backup; any other failure skips it. It first
writes the [migration report](#post-migration-report), whose counts it reads (`post` writes it again
with the final result). It only reads the database (it writes only cached dbGaP summaries). It is
the same code as the permanent pipeline's (`etl-runners/common/orchestrator.groovy`).

For **every study marked ready** in `MANAGED_INPUTS` -- excluded studies and those this run did not
process included, as a regression check -- it compares each consent group's counts with that study
version's dbGaP summary: the participant DB for every study (distinct participants vs
`subject_count`, and for a genomic (`P/G`) study its own dbGaP samples vs `sample_count`), and for the studies this run
processed, what `participants-migration` loaded, the split's `participantsPerConsent`, and the migration report's `participants_loaded` and `participants_split` (vs `subject_count`), collected from `downstream-artifacts/` by
`etl-runners/qa-pipeline-counts/collect-run-counts.py`.

Consent 0 is compared like any other group, except where it is dropped by design: a study
`participants-migration` loaded from its MULTI files (the DB and the load counts), and the split,
which counts consented participants only. A migration-report count that repeats its job's wrong
count is `SAME_AS_JOB`, not a second finding. See
[JENKINS.md](JENKINS.md#qa-pipeline-counts-end-of-both-pipelines).

Summaries are staged by hand as `{DATA_ROOT}/{study_id}/rawData/{study_id}_{version}_summary.json`
or a `{study_id}*study_summary.json` for the study's version there (summaries earlier runs cached
under `{study_id}/qa/` are read too). dbGaP's API is never asked: a study with no usable summary
file is `SUMMARY_MISSING` and flagged for **manual intervention** (the console, the report's
`manualIntervention` metric and `qa-pipeline-report.md` name the file to stage). Stage it, then
re-run `qa-pipeline-counts` on its own.

Any discrepancy, or a study without a summary, makes the build **UNSTABLE**; so does QA failing to
run (never FAILED: the ETL itself succeeded). The counts go in the build description, e.g.
`QA: 3 finding(s) (2 in this run), 5 need manual intervention (no summary file)`. The readable `qa-pipeline-report.md` and its CSVs are
in `downstream-artifacts/qa-pipeline-counts/` and under
`s3://<DATA_ROOT bucket>/etl-runner/reports/migration-pipeline/<build-tag>/qa-pipeline-counts/`.

---

## Post: Migration Report

**Script:** `etl-runners/migration-report/migration-report.py`, first in `post { always }`, so it is
written whatever stage the build stopped at (a stage that did not run is reported as such, and the
studies it would have handled as `NOT_REACHED`). It reads only what the stages left under
`downstream-artifacts/` and never changes the build's result. Output in
`downstream-artifacts/migration-report/` (archived) and
`s3://<DATA_ROOT bucket>/etl-runner/reports/migration-pipeline/<build-tag>/migration-report/`:

| File | One row per | What it is for |
|---|---|---|
| `migration_consent_counts.csv` | study and consent code | comparing against production: `participants_loaded` (written to the participant DB), `participants_split` (distinct participants in the split partition -- what HPDS will hold), `split_rows`, `in_manifest`, `manifest_version_id`, `study_status` |
| `migration_study_outcomes.csv` | ready study | its `status` and each stage's outcome and counts |
| `migration_review.csv` | problem | every study needing follow-up: `stage`, `category`, `code`, `detail`, `action` |
| `migration-report.json` | -- | all of the above, plus each stage's result, under one schema (`reportVersion` 1) for QA jobs |
| `migration-report.md` | -- | the same, to read: totals, stages, the follow-up list grouped by status, then the counts |

Study `status`, most severe first: `NOT_MIGRATED` (its data is missing, malformed or does not match
the patient mapping -- fix the data), `RERUN_NEEDED` (a stage failed for a non-data reason, or an
output is missing -- re-run it with `STUDY_FILTER`), `NOT_REACHED` (the pipeline stopped first),
`MIGRATED_WITH_GAPS` (migrated, but patients, rows or outputs were dropped -- review before
sign-off), `MIGRATED`. Review `category`: `MISSING_DATA`, `MALFORMED_DATA`, `DATA_MISMATCH`,
`PARTIAL_DATA`, `PIPELINE_FAILURE`, `OUTPUT_WARNING`.

`migration_consent_counts.csv` (or participants-migration's own
`participants_migration_consent_counts.csv`) can be passed to the standalone
[`qa-consent-counts`](JENKINS.md#qa-consent-counts-standalone) job as `LOAD_COUNTS`, to check the
participant DB against dbGaP and against what this run loaded. Tests:
`make -C etl-runners/migration-report test`.

---

## Data Flow Summary

```
LEGACY SYSTEM                             PARTICIPANT DATABASE
─────────────                             ────────────────────

{ABV}_PatientMapping.v2.csv ────┐
                                │
                                ├──▶ participants-migration ──▶ participants,
sstr_{studyid}.{v}.txt, or ────┤                            │  consents, samples
*Subject/Sample.MULTI.txt       │                            │
                                │                            │  (dumped to S3 at the end)
Managed inputs CSV ─────────────┘                            │
                                                             │
                                            ┌────────────────┼──────────────────┐
                                            │                │                  │
                                            ▼                ▼                  ▼
                                   {studyid}_hpds_     global_AllConcepts   VCF indexes
                                   id_mapping.csv         .csv             + SampleIds
                                            │                                  .csv/.tsv
Legacy allConcepts CSV ────────────────────┤
                                            ▼
                                   split-allconcepts
                                            │
                                            ▼
                                   {study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}.csv
                                            │
                                            ▼
                                   merge-allconcepts ─▶ {study_id}_c{code}_allConcepts_MERGED.csv
                                            │
                                            ▼
                                   generate-allconcepts-manifest ─▶ allConcepts_manifest.csv
```

---

## Parameters

Data paths below are under `s3://bdc-etl-data-d0d6191/avillach-73-bdcatalyst-etl/`
(abbreviated `…/`).

| Parameter | Default | Description |
|-----------|---------|-------------|
| `MANAGED_INPUTS` | `…/__migration__/managed_inputs.csv` | Study list CSV |
| `DATA_ROOT` | `…/BAM_testing` | Root of the per-study folders (see [S3 Layout](#s3-layout)); passed to `participants-migration` as `DATA_FOLDER`, used for the split input, mapping uploads, and split output (must be `s3://`) |
| `BATCH_SIZE` | `1000` | Rows per batch insert |
| `STUDY_FILTER` | (blank) | Comma-separated study ids for the participants and split stages; blank = all ready (unprocessed only with `INCLUDE_PROCESSED` unchecked) |
| `INCLUDE_PROCESSED` | `true` | The participants, split and VCF stages also run studies marked "Data Processed" (the legacy system's mark). Unchecked, they skip them; global AllConcepts, merge and manifest cover every ready study either way |
| `PARTICIPANTS_PARALLELISM` | `4` | Studies migrated at once (1-8). Each wants about a vCPU on the participants runner, whose size is that job's `INSTANCE_TYPE` |
| `PARTICIPANTS_RESUME_FROM_RUN_ID` | (blank) | Run id of an earlier participants-migration run over the same `DATA_ROOT` (e.g. `<build-tag>-participants` of one that timed out); studies it migrated are copied, not loaded again |
| `PARTICIPANTS_TIMEOUT_SECONDS` | `43200` | How long participants-migration waits for its runner. Passed explicitly: a downstream job gets a parameter left out of the build call from its previous build, not its current Jenkinsfile |
| `PARTICIPANTS_MIGRATION_JOB` | `participants-migration` | Participants runner job |
| `SPLIT_ALLCONCEPTS_JOB` | `split-allconcepts` | Split runner job |
| `ALL_CONCEPTS_JOB` | `generate-global-all-concepts` | Global AllConcepts runner job |
| `ALL_CONCEPTS_OUTPUT` | (blank) | Output for global AllConcepts (`s3://`); blank is `{DATA_ROOT}/_global/` |
| `VCF_INDEXES_JOB` | `create-vcf-indexes` | VCF index runner job |
| `VCF_INDEXES_OUTPUT` | `…/__migration__/vcf_indexes/` | Output for VCF indexes (must be `s3://`) |
| `HARMONIZED_PIPELINE_JOB` | `harmonized-etl-pipeline` | Puts harmonized rows back in the migrated studies' partitions ([Harmonized Data Sets](#harmonized-data-sets)); blank skips it |
| `GLOBAL_ALLCONCEPTS_TIMEOUT_SECONDS` | `10800` | How long generate-global-all-concepts may run before it is failed as stuck (exit 124), inside its own 4 h limit |
| `MERGE_ALLCONCEPTS_JOB` | `merge-allconcepts` | Merge runner job |
| `MERGE_ALLCONCEPTS_INPUT` | (blank) | Prefix to merge and write the manifest at; blank = `DATA_ROOT` |
| `MERGE_ALLCONCEPTS_PARALLELISM` | `8` | Consent folders merged at once, 1-16 |
| `MERGE_ALLCONCEPTS_TIMEOUT_SECONDS` | `14400` | How long the merge may run before it is failed as stuck (exit 124) |
| `ALLCONCEPTS_MANIFEST_JOB` | `generate-allconcepts-manifest` | Manifest runner job |
| `DB_START_JOB` | `participant-db-start` | Job that starts the participant database |
| `DB_BACKUP_JOB` | `participant-db-backup` | Job that dumps it at the end of the run (it stays up) |
| `QA_PIPELINE_COUNTS_JOB` | `qa-pipeline-counts` | [QA](#stage-10-qa-pipeline-counts) run last; blank skips it |
| `OVERWRITE_DB` | `false` | Replace the database before this run from `DB_RESTORE_FROM` (blank = the latest clean backup), saving a running one first (see [`PARTICIPANT_DB.md`](PARTICIPANT_DB.md#start-rules)) |
| `DB_RESTORE_FROM` | (blank) | What a new or replaced database is loaded from: blank = latest clean backup, `none`, a file under `backups/`, or an `s3://` URI |
| `IF_LAST_RUN_FAILED` | `restore-clean` | If the previous run failed: `restore-clean` replaces its data from the latest clean backup; `continue` builds on it |
| `SPLIT_USE_RUNNER_POOL` | `true` | Run studies under `SPLIT_LARGE_STUDY_GB` on `SPLIT_CONCURRENCY` long-lived worker instances that take study after study, instead of one fresh instance per study |
| `SPLIT_CONCURRENCY` | `5` | Runner-pool workers (at most 50); with the pool off, the most split builds at once |
| `SPLIT_LARGE_STUDY_GB` | `5` | Studies with an input this large or larger run on their own right-sized instance; `0` sends every study to the pool |
| `SPLIT_LARGE_CONCURRENCY` | `2` | Most large studies at once, alongside the pool |
| `SPLIT_LARGE_INSTANCE_TYPE` | `r6i.xlarge` | Instance type for large studies |
| `SPLIT_LARGE_TIMEOUT_SECONDS` | `14400` | Least time one large study gets before it is failed as stuck (exit 124) |
| `SPLIT_POOL_TIMEOUT_SECONDS` | `3600` | Least time one pool-lane study gets before it is failed as stuck (exit 124) and its worker retired; includes the worker's boot for its first study |
| `SPLIT_TIMEOUT_BASE_SECONDS` | `1800` | Size-scaled timeout: this plus `SPLIT_TIMEOUT_SECONDS_PER_GB` per GiB of input, never below the lane minimum above |
| `SPLIT_TIMEOUT_SECONDS_PER_GB` | `600` | Seconds per GiB of allConcepts input (a 30 GiB study gets 5.5 hours); raise it if large studies time out while still progressing |
| `CONTINUE_ON_STUDY_FAILURE` | `true` | Keep splitting remaining studies when one fails |
| `RUN_INTEGRATION_TESTS` | `true` | Run Testcontainers IT suites |
| `PREFLIGHT_ONLY` | `false` | Validate inputs and stop without provisioning (see [Pre-flight Only](#pre-flight-only)) |
| `ENV` | `development` | Selects `etl-runners/environments/<ENV>.tfvars` |

Job-name parameters resolve relative to the `hpds-etl` Jenkins folder.

---

## Exit Codes

| Code | Name | Meaning |
|-----:|------|---------|
| 0 | `SUCCESS` / `SUCCESS_WITH_WARNINGS` | Migration completed; warnings mark the build UNSTABLE |
| 1 | `UNKNOWN` | Unhandled failure |
| 2 | `VALIDATION_FAILED` | Some studies failed while others succeeded |
| 3 | `DATA_ERROR` | Data-level failure |
| 4 | `INFRASTRUCTURE_ERROR` | Retryable infrastructure issue |
| 5 | `CONFIG_ERROR` | Missing parameter, disabled job, or participant database not running |

---

## Local Execution

The migration jobs can be run locally using the in-process pipeline runner, against any
reachable Postgres (`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`):

```bash
java -jar target/hpds-etl.jar \
  --pipeline=migrate-all \
  --managed-inputs=/path/to/managed_inputs.csv \
  --data-folder=/path/to/migration/data \
  --output=/path/to/output \
  --batch-size=1000
```

This uses `PipelineRunner` to execute `participants-migration`, `split-allconcepts`,
`generate-global-all-concepts`, and `create-vcf-indexes` sequentially, stopping at the
first failure. (`merge-allconcepts` is not part of `migrate-all`.)

---

## References

- [`docs/JENKINS.md`](JENKINS.md) -- runner infrastructure and deployment details
- [`docs/PARTICIPANT_DB.md`](PARTICIPANT_DB.md) -- participant database lifecycle and dumps
- [`docs/PERMANENT_PIPELINE.md`](PERMANENT_PIPELINE.md) -- the ongoing ingestion pipeline
- [`application.yml`](../src/main/resources/application.yml) -- job enablement flags and
  pipeline definition
