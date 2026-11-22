# adapt-allconcepts-csvloader

**Temporary.** A bridge between the per-study allConcepts layout that `generate-allconcepts-manifest` describes and the input the
in-boundary runner `hpds-pheno-load` (flow `csvloader-split`) and the stock pic-sure `CSVLoader` accept. It reads the files, checks
every row, routes the global rows into the consent partitions and writes the flat split layout the runner stages. No database.

Contents: [Purpose and removal](#purpose-and-removal) | [Inputs](#inputs) | [Outputs](#outputs) | [Routing](#routing-of-the-global-file) |
[Row rules and reject codes](#row-rules-and-reject-codes) | [Failures and exit codes](#failures-and-exit-codes) |
[Memory and disk](#memory-and-disk) | [Local proof of concept](#local-proof-of-concept-v1-vector-only) | [Running it](#running-it)

## Purpose and removal

The per-study pipeline writes one `{study}_c{code}_allConcepts_MERGED.csv` per consent group plus `global_AllConcepts.csv`, pinned by
S3 version id and MD5 in `allConcepts_manifest.csv`. The runner expects `<partition>-allConcepts.csv` files with every global row
already placed in the partitions of the patients it belongs to, and a `split_manifest.json` (it was written for the splitter of
`split-by-consent`). This job produces exactly that, so neither the runner nor CSVLoader changes.

Delete the job (`jobs/adapter/`, its tests and vectors, `etl-runners/adapt-allconcepts-csvloader/`, the `application.yml` flag) when
**any** of these holds:

- the per-study pipeline writes the runner's split layout itself;
- the runner reads the manifest layout directly (the `picsureloader-combined` flow or a manifest-aware staging step);
- the PICSURELoader replaces CSVLoader for this load and no longer needs the split input.

Its job type is `MIGRATION` ("temporary, delete when no longer needed") although it lives in `jobs/adapter/`, and it has no stage in
either orchestrator: it is started by hand from its own Jenkins job.

## Inputs

`--k=v` parameters (any other `--k=v` is passed on by `JobLauncher` and ignored by this job, so check the spelling):

| parameter | default | meaning |
|---|---|---|
| `--manifest=` | required | `allConcepts_manifest.csv`: `s3://` of a versioned bucket (a local path works for the proof of concept) |
| `--output=` | required | prefix or directory for the result; must be **empty** and must not contain `avillach-73-bdcatalyst-etl` |
| `--studies=` | all | comma list of study ids to adapt; unknown ids are refused |
| `--max-reject-fraction=` | `0` | largest share of all input rows that may be rejected |
| `--allow-consent-codes=` | none | consent codes accepted although they are not positive integers (`0`, `public`) |
| `--global-mode=` | `both` | where the rows of the global file go: `split` (into the study partitions of their patients), `global` (only into one partition named `global`; the study partitions hold their data rows only) or `both`. See [Global mode](#global-mode) |
| `--multi-study-ids=` | `copy` | `copy`: without `--identity-studies`, ids of patients in several studies go to every partition they hold when they are patient-level (with a warning); `refuse`: any such patient stops the run |
| `--identity-studies=` | none (the Jenkins job requires it: `IDENTITY_STUDIES`, an `s3://` URI or the word `none`, which passes no flag) | the generator's `global_allconcepts_identity_studies.csv` (`s3://` of a versioned bucket, or a local path): which studies each source-id row applies to. When given it decides every id row, in every global mode. Read by its current version id, recorded with its md5, and it must not change during the run (`IDENTITY_STUDIES_CHANGED`, exit 3); see [the report's pin](#the-identity-reports-pin). Without it an id row can reach a study it does not belong to, so every id row written without it is counted (`report.json` `identityStudies.idRowsWrittenWithoutReport`) and the run ends `SUCCESS_WITH_WARNINGS` |
| `--foreign-study-rows=` | `reject` | `reject`: a data row whose first node is another study than its partition's is rejected (`STUDY_PARTITION_MISMATCH`); `drop`: **stopgap**, see [Stopgap drops](#stopgap-drops-for-a-generator-bug) |
| `--unmatched-consent-rows=` | `reject` | `reject`: a global `_consents` row naming no partition of the manifest is rejected (`CONSENT_NOT_IN_MANIFEST`); `drop`: **stopgap**, see below |
| `--zero-timestamps=` | `blank` | the only accepted value; it is a parameter so the choice shows in the logs |
| `--work-dir=` | system temp | where the output is built before upload; needs room for the whole output |

The manifest is read as `GenerateAllConceptsManifestJob` writes it: header `partition,s3_uri,version_id,last_updated,md5`, row `global`
(the global file) and one row `{study}.c{code}` per consent group. Columns after the fifth are ignored. A relative local `s3_uri` is
taken from the manifest's directory.

The identity report has header `concept,hpds_id,value,study_count,study_ids`, one row per source-subject and source-sample id row
(the concept as the global file writes it, `µ` or `\`), `study_ids` the studies joined with `;`. A file that is not in that form is a
data error (`IDENTITY_STUDIES_FORMAT`, exit 3), a report that does not exist is exit 5. The generator lists every id row it writes,
those of a single study too. The rows of patients that hold a partition in scope are kept in memory (the id rows themselves are not);
an id row listed twice with the same studies is read once, and with different studies is a data error (`IDENTITY_STUDIES_CONFLICT`,
exit 3). Conflicts are checked among the kept rows only.

### The identity report's pin

The report is read by its current version id at the start, and the run fails if that version moved by the end. Its md5 is computed and
recorded in `report.json` and `split_manifest.json`, but it is **not checked** against anything: `allConcepts_manifest.csv` lists the
global file and the consent groups only, not the report (`GenerateAllConceptsManifestJob` writes no row for it), so there is no
expected version id or md5 to compare with. The report is therefore pinned by version only and is not tied to the manifest or to the
global file it was written with. A report from another run of the generator is accepted if its rows match; give the report written
with the global file, and compare the recorded md5 with the generator's. This is a known limit.

Every file is fetched **by its manifest `version_id`** (a versioned `GetObject`, not the current object) and its MD5 is computed
while streaming; a mismatch with the manifest's `md5` ends the run (exit 3) naming the partition. The manifest's own current version
id is read first and again at the end; if it moved, the run fails (exit 3).

### What is refused before any data file is read (exit 2)

- the output contains `avillach-73-bdcatalyst-etl` (the legacy bucket and its in-boundary mirror), or holds any object/file;
- a bad parameter value;
- no `global` row; a duplicate partition (case-insensitive); an `s3://` row without a version id; a row without a 32-digit md5;
- a partition name the runner would refuse (`^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`, no `..`), one that contains `-`
  (`HYPHENATED_PARTITION`), or one that is not `{study}.c{code}` with the code matching `[A-Za-z0-9_]+`;
- a consent code that is not a positive integer (`^[1-9][0-9]*$`), such as `0` or `public`, unless listed in
  `--allow-consent-codes`. All codes seen are in the report (`consentCodesSeen`) either way.

## Outputs

Under `--output`, uploaded only after every check has passed, `split_manifest.json` last (a prefix that holds it is complete):

| object | content |
|---|---|
| `global-allConcepts.csv` | the partition `global` (kind `global`), unless `--global-mode=split`: every accepted global row once, in the same form |
| `<partition>-allConcepts.csv` | `{study}.c{code}`; no header; five fields per record, **every field double-quoted** (`"` doubled), LF, UTF-8; **not sorted** (the runner sorts by column 2); timestamp `""` when 0 |
| `split_manifest.json` | the runner's contract: `partitions[] = {name, kind: "study" \| "global", file, rows, patients}` (the partition `global` last; in `global` mode a study partition's `patients` is the number of patients that hold its consent, whose `_consents` rows are not in its file), `globals` (`"split"`, `"global"` or `"both"`) plus `job`, `runId`, `generatedAt`, `input {uri, versionId, md5, rowCount}`, `rows {input, globalCopies, written, rejected, dropped, balanced}`, `rejects`, `multiStudyPatients`, `consentCodesSeen`, `warnings` |
| `report.json` | the same numbers with the detail: dropped by reason, per-partition counts, the first message per reject code, timestamp conversions, `globalPartition` (written, rows, patients) and `identityStudies` (whether the report was given, its version id and md5, rows read and kept, how id rows were routed, the copy warning) |
| `rejects/<partition>.csv`, `rejects/global.csv` | only when non-empty: `"CODE",<record number>,"<original record>"`, capped at 100 000 lines per file (the counts are complete) |

`rowCount` in `input` is the number of rows of the manifest; the data rows read are `rows.input`.

The runner's gates it satisfies **with `--global-mode=split`** (checked by `etl-runners/adapt-allconcepts-csvloader/test/run-tests.sh` against
the runner's own scripts as vendored; the runner as vendored refuses a partition of kind `global`, so an output of mode `both` or
`global` is not loadable by it until it accepts or skips that kind): a non-empty `partitions[]`; `name` matching the regex with no `..`; `kind` `study`, never `global`; `file` =
`<name>-allConcepts.csv`; `rows` a whole number above 0; in the container, the file's CSV record count equals `rows` and so does its
count of non-empty lines (hence no field may hold a line break).

What a failed run leaves in `--output`:

- **A run that fails before publishing** (a refusal, any check, a failed read): nothing; `--output` is as it was, and a retry runs
  at once.
- **A run whose upload fails part-way**: the objects it had already written are deleted again, newest first, each one logged, and the
  run exits with the upload's own code (4 for S3 or network). `--output` is empty again and Jenkins' automatic retry is safe. (On a
  versioned bucket a delete leaves a delete marker; the prefix reads as empty.)
- **A run whose upload fails and whose cleanup also fails**: exit **3** (`PUBLISH_CLEANUP_FAILED`), which Jenkins does not retry,
  and the message names the keys that are still there. `--output` is NOT empty: remove those keys, or use a new prefix, before
  running again.
- A run that is killed (instance lost, timeout) while uploading cannot clean up. A prefix with partition files but no
  `split_manifest.json` is incomplete; the next run's guard refuses it as not empty.

In every case the failed run's `report.json` and rejects are in the reports directory of the run
(`adapt-allconcepts-csvloader-<runId>-report.json`, `...-rejects/`), which Jenkins archives; a successful run writes the same report
there too. The JobResult is `adapt-allconcepts-csvloader-<runId>.json`.

## Routing of the global file

The patient index is built first from the `_consents` rows (a first pass over the global file); then the global file is read again and
each row is routed; then each partition file is read. D1 is *study-scoped* (a study's rows follow the patient's consent of that
study); D2 is *copy* (an id row goes to every partition the patient holds).

| global row | goes to | when it does not |
|---|---|---|
| `_consents` with text `S.cN`, empty number | partition `S.cN` only (D1) | text not a partition of the manifest: reject `CONSENT_NOT_IN_MANIFEST`; a number in the numeric column: reject `NUMERIC_NVAL`; a partition left out by `--studies`: dropped |
| `_studies_consents\S\...` (any depth below `S`) | every partition of study `S` the patient holds (D1) | study not in the manifest: reject `CONSENT_NOT_IN_MANIFEST`; study left out: dropped; the patient holds no partition of `S`: dropped (`studyNotHeld`) |
| `_source_subject_id`, `_source_sample_id` | with the identity report: the held partitions of the studies it lists for the row (D2), for a patient in one study as in several. Without it: a patient in one study: every partition it holds, as read; in several studies: see below | see below |
| any other path | rejected `UNKNOWN_GLOBAL_PATH` (a case variant of a reserved path: `NON_CANONICAL_PATH`) | |
| any global row of a patient with no `_consents` row in scope | dropped, counted (`globalNoConsent`) | |

Id rows: the global file does not say which study an id row belongs to, and the generator writes each source-subject and
source-sample row **once** for all studies (the order of rows is not meaningful). The report `global_allconcepts_identity_studies.csv`
says which, for every id row (those of a patient in one study too).

- **With `--identity-studies`** the report decides **every** id row, of a patient in one study as of one in several. The patient index
  counts only the consents that are partitions of the manifest, so it cannot tell that a patient it sees in one study also belongs to
  another (a consent that is no partition, or whose `_consents` row was rejected); trusting it would copy a study-B id into the
  patient's study-A partition. Each id row is written once to the held partitions of the studies the report lists for it, and to no
  others: an id of study A never lands in the patient's study-B partition, nor in a study the patient holds no partition of. A row the
  report does not list is rejected (`ID_ROW_NOT_IN_IDENTITY_STUDIES`, listed in `rejects/global.csv`, counted against
  `--max-reject-fraction`); a row whose studies the patient holds no partition of is dropped (`droppedDetail.studyNotHeld`), or
  `excludedStudy` when the studies were left out by `--studies`. Repeats of a row of a patient in several studies are duplicates,
  merged and counted (`duplicateIdRows`) with a warning; repeats of a row of a patient in one study are copied as read (that would need
  a memory entry per row). The report's version id and md5 are in `report.json` (`identityStudies`) and `split_manifest.json`
  (`identityStudies`).
- **Without it** (`--multi-study-ids=copy`, the default; in Jenkins only with the explicit `IDENTITY_STUDIES=none`, which says the
  input's ids are patient-level as in the old generator) the id rows of a patient in a **single** study are copied as read to every
  partition it holds. The id rows of a patient in several studies are copied to every partition the patient holds, which is right only
  when the ids are patient-level. That is checked as before: for a patient in *k* studies each distinct id row (same path, values and
  timestamp) must occur **exactly k times** (more is a duplicate, merged and counted). If any occurs fewer than *k* times, which is
  what the generator's single write looks like, the ids are study-specific, and the run fails (exit 3, `ID_ROWS_NOT_PATIENT_LEVEL`,
  naming up to ten patient ids and paths, never values, and pointing to `--identity-studies`).
  The global file alone cannot say which study an id row of a single-study patient is for, so without the report an id row can reach
  a study it does not belong to: for example a patient who holds `A.c1` and a consent of study B that is not a partition (code `0`
  dropped by `--unmatched-consent-rows=drop`, a rejected consent row, or B not in the manifest) has B's id written once and copied
  into `A.c1`. Nothing in the input shows that. So every id row written to a partition without the report, those of single-study
  patients included, is counted (`report.json` `identityStudies.idRowsWrittenWithoutReport`; `idRowsCopiedWithoutReport` is the part of
  patients in several studies), and whenever that count is above 0 the run ends `SUCCESS_WITH_WARNINGS` with one warning line (also
  `identityStudies.warning`). Give the report whenever the manifest's patients may hold consents of studies that are not partitions.
- **`--multi-study-ids=refuse`**: any patient in two or more studies fails the run (`MULTI_STUDY_PATIENTS`), with or without the
  report.

*k* counts the studies of the whole manifest, so a patient in a study that `--studies` left out is still multi-study.

A data row in a partition file is accepted only if its first path node equals the partition's study (else `STUDY_PARTITION_MISMATCH`,
or dropped with `--foreign-study-rows=drop`) and its patient has a `_consents` row for exactly that partition (else
`DATA_ROW_WITHOUT_CONSENT`).

### Reject or drop

A row ends as written, rejected or dropped. Rejected rows are listed in `rejects/` and count against `--max-reject-fraction`; dropped
rows are only counted (in `rows.dropped` and `droppedDetail`) and, for the two stopgap categories, named in a warning.

| situation | default | with the option |
|---|---|---|
| data row of a partition file under another study's tree (`STUDY_PARTITION_MISMATCH`) | rejected | `--foreign-study-rows=drop`: dropped (`droppedDetail.foreignStudy`, per partition `dropped.foreignStudy`), not in `rejects/`, not in the reject fraction |
| global `_consents` row whose value is not a manifest partition (`CONSENT_NOT_IN_MANIFEST`) | rejected | `--unmatched-consent-rows=drop`: dropped (`droppedDetail.consentNotInManifest`), same |
| `_studies_consents` row of a study with no partition (`CONSENT_NOT_IN_MANIFEST`) | rejected | rejected (no option) |
| every other reject code (`EMBEDDED_LINE_BREAK`, `MALFORMED_RECORD`, `NON_CANONICAL_PATH`, `DATA_ROW_WITHOUT_CONSENT`, ...) | rejected | rejected, also in a row that is under another study's tree (the row check comes first) |
| header, blank line, global row of a patient with no consent in scope, row of a study left out by `--studies`, merged id row | dropped | dropped |

## Stopgap drops for a generator bug

`--foreign-study-rows=drop` and `--unmatched-consent-rows=drop` exist so a run can publish while a bug upstream of this job is fixed;
they are not a design. Delete them with the bug.

- **Foreign-study rows.** The per-study generator selects a consent group's rows by participant, not by study. A participant in two
  studies therefore brings the rows of the other study into this study's file: in the real run that found it, the files of one study
  (`phs002611.c1` and `.c2`) held, next to their own rows, about fifteen thousand rows per shared participant under the concept tree of
  Framingham (`\phs000007\...`). Loading them would show that study's data to users who are authorised for `phs002611` only, so they
  are never written to a partition, with either value. `reject` (the default) refuses the run unless the reject fraction allows them;
  `drop` counts them as dropped and warns once per partition:
  `N row(s) of <partition> under another study's tree dropped (first nodes: phs999999 (12), phs123456 (3), ... top 5)`. The report keeps
  `partitions[].foreignStudyNodes`, the dropped rows per first node (at most 1000 distinct nodes, the rest under `(other)`).
  The rows of that study that belong to it still come from its own partitions.
- **Unmatched consents.** A global `_consents` row whose value is a consent code with no partition (for example consent code 0, "no
  consent", which has none) is rejected by default; with `drop` it is dropped and a warning lists the top five values with their
  row counts, and `global.consentsNotInManifest` in the report the rest.
- The status is `SUCCESS_WITH_WARNINGS` (exit 0, `validate.sh` exit 10, build UNSTABLE) whenever a row was dropped this way. Check the
  numbers in the warning before loading: a foreign node that is not the study you expect is a different problem.

## Global mode

`--global-mode` decides where a global row goes once it is accepted (it passed the row check and the routing above would write it to at
least one study partition). Rows of a patient with no consent in scope, of a study `--studies` left out, and rejected rows are in no
partition, in any mode.

| `--global-mode` | study partitions `{study}.c{code}` | partition `global` |
|---|---|---|
| `split` | their own data rows and the global rows of their patients (D1/D2, as above) | none |
| `global` | their own data rows only | every accepted global row, once |
| `both` (default) | their own data rows and the global rows of their patients | every accepted global row, once |

- The partition `global` is `global-allConcepts.csv`, kind `global` in `split_manifest.json`, last in `partitions[]`; its `patients` is
  the number of distinct patients with a row in it. Its rows are the accepted global rows in the form the study partitions use. An id row
  of a patient in several studies is in it once.
- Its content does not depend on the mode: a row is in `global` exactly when the routing above would write it to at least one study
  partition. So `global` mode reads and applies `--identity-studies` like the others (an id row the report does not list is rejected,
  one of a study the patient holds no partition of is dropped, a conflict stops the run), and without the report applies the rule
  `both` would: study-specific ids stop the run in every mode (`ID_ROWS_NOT_PATIENT_LEVEL`). `--studies` limits `global` the same way.
- In `global` mode a study partition's `patients` count still comes from the consent index (the patients granted it by a valid
  `_consents` row), although their `_consents` rows are not in that partition's file: the number says who holds the consent, not who has
  a row in the file.
- `EMPTY_PARTITION` in `global` mode: a study partition holds data rows only, which is allowed, but it still needs at least one data
  row, since the runner refuses an empty partition. A consent group that has consents but no data rows therefore fails in `global`
  mode, while in `split` and `both` its `_consents` rows are rows and the partition passes. The partition `global` needs at least one
  row in `both` and `global`.
- Accounting: rows count once per file, so a row routed to *n* study partitions and the global partition is *n+1* written and *n*
  `globalCopies`; `rows.balanced` holds in every mode.
- The study partitions of `both` are byte for byte those of `split`. `split` is byte for byte what the adapter wrote before the mode
  existed (`AdapterSplitGoldenTest`).
- Who can read what is decided where the output is loaded, not here: a partition `global` is served only to a user granted a partition
  of that name, and an open stack reads every partition. The adapter writes it; it does not decide whether it is loaded.

## Row rules and reject codes

`AdapterRowCheck` (modelled on `SplitRowCheck` of `split-by-consent`; nothing is imported from it) takes the first check that fails.
A row is never silently changed: the only edits are the timestamp rules below and re-quoting. Paths are written exactly as read
(`µ` or `\`; CSVLoader turns `µ` into `\`).

| code | check |
|---|---|
| `MALFORMED_RECORD` | not exactly 5 fields, or a line that is not one CSV record (unterminated quote, text after a closing quote) |
| `EMBEDDED_LINE_BREAK` | a CR or LF inside a field (a quoted field spanning lines) |
| `BAD_PATIENT_ID` | patient id not an integer in [0, 2147483647] |
| `NON_CANONICAL_PATH` | path not wrapped (starts and ends with the same delimiter `µ` or `\`); mixed delimiters; an empty segment; a `.` or `..` segment; a control character; first node with a leading/trailing character up to U+0020 or U+FFFD (ADR-0014 R1/R2) |
| `NUMERIC_NVAL` | numeric column neither empty nor a finite decimal (`nan`, `inf`, `12L`, whitespace) |
| `BAD_TIMESTAMP` | not empty, an integer, or an ISO-8601 date/date-time |
| `STUDY_PARTITION_MISMATCH`, `DATA_ROW_WITHOUT_CONSENT` | partition files, see above |
| `CONSENT_NOT_IN_MANIFEST`, `UNKNOWN_GLOBAL_PATH`, `ID_ROW_NOT_IN_IDENTITY_STUDIES` | global file, see the routing table |

Timestamps: empty or `0` is written empty; another integer is kept; an ISO instant with `Z` or an offset, a zoneless date-time
(`uuuu-MM-dd HH:mm:ss[.fraction]` or ISO `T`, read as UTC) or a bare date (midnight UTC) becomes epoch milliseconds (0 after
conversion is written empty too). A **header line** (the first record of a file whose first field is `patient_num` or `hpds_id`, any
case) is dropped and counted, not rejected; blank lines are dropped and counted. The file must be valid UTF-8 (exit 3 otherwise).

Accounting: every record read ends as written, rejected or dropped, and a global row routed to *n* partitions counts *n−1*
`globalCopies`, so `rows.input + rows.globalCopies = rows.written + rows.rejected + rows.dropped` for each file and for the run (with the partition `global`, a
row also adds one written and one copy, see [Global mode](#global-mode));
`rows.balanced` must be true.

## Failures and exit codes

| exit | cases |
|---|---|
| 0 | done; notes such as dropped headers, rows dropped by a stopgap option or rejects within the allowed fraction are warnings in the report (`SUCCESS_WITH_WARNINGS`, still exit 0, which `validate.sh` turns into an UNSTABLE build) |
| 2 | the refusals listed under Inputs (including a row of an `s3://` manifest that does not name an `s3://` object, `MANIFEST_BAD_URI`) |
| 3 | `MD5_MISMATCH`; `VERSION_NOT_FOUND` (a version the manifest pins no longer exists); `PUBLISH_CLEANUP_FAILED`; `MANIFEST_CHANGED`; `ID_ROWS_NOT_PATIENT_LEVEL`; `MULTI_STUDY_PATIENTS`; `IDENTITY_STUDIES_FORMAT`; `IDENTITY_STUDIES_CONFLICT`; `IDENTITY_STUDIES_CHANGED`; `INVALID_UTF8`; `REJECT_FRACTION_EXCEEDED` (more rejects than `--max-reject-fraction` of the input rows); `EMPTY_PARTITION` (a partition ends with 0 rows; in `global` mode a study partition with 0 data rows); `ROW_ACCOUNTING_UNBALANCED` |
| 4 | S3 or disk failure, including a read that breaks part-way (`READ_FAILED`, naming the object) and an upload that fails once its cleanup worked (Jenkins retries once) |
| 5 | an input does not exist (the manifest, the identity report, a local file), or a version id is missing |

Rejected rows are kept out of the data and listed in `rejects/`; set `--max-reject-fraction` deliberately, and only after reading the
report of a run at `0`.

## Memory and disk

Files are streamed (a record at a time), never loaded. What is kept: the patient-to-consents index (about 100 bytes per patient that
holds a consent), the id rows of patients in more than one study, with `--identity-studies` the report's rows for the patients that hold a partition in scope (about 150 bytes a row; the id rows of the other patients are not held), and counters. The patient count of a partition is the number of
patients granted it by a valid `_consents` row (every such patient has that row written to the partition, and no other patient has a
row there), counted in the index as a patient gains the partition: one `long` per partition, whatever the patient ids are. The distinct patients of the partition `global` are counted from the index (the patients that hold a partition in scope: each has its `_consents` row there and no other patient has a row there), with no structure sized by patient id. At most
64 output files are open at once. The output is
built in `--work-dir`, so the disk needs room for the **whole output**, which is about the size of the partition files plus the
global rows copied into them, plus the partition `global` (one more copy of the global rows) unless `--global-mode=split` (the runner's root volume is `ROOT_VOLUME_GB`, default 500). **500 GiB fits a proof of concept of a few
partitions, not a full manifest**; pre-flight sums the sizes of the in-scope manifest objects and refuses when
`2 x sum + 10 GiB` (plus the size of the global file once more in `both` and `global` mode) exceeds `ROOT_VOLUME_GB` (it prints the numbers). The root volume is gp3 at its default 125 MiB/s, which bounds
the throughput, and so the duration, of a full run (no Terraform change is made for it here). The global file is read twice and each
partition file once, each time with its MD5 checked.

## Local proof of concept (v1 vector only)

On the committed synthetic vector only. **Real data never runs on a laptop.**

```bash
cd pic-sure-hpds-etl && ./mvnw -DskipTests package
V=src/test/resources/adapter-vectors/v1
java -jar target/hpds-etl.jar --job=adapt-allconcepts-csvloader --manifest=$V/inputs/allConcepts_manifest.csv --global-mode=split --output=/tmp/adapted-v1

# CSVLoader wants each file sorted by concept path (column 2), as the runner does
for f in /tmp/adapted-v1/*-allConcepts.csv; do LC_ALL=C sort -t, -k2 "$f" -o "$f"; done

# CSVLoader image from the pic-sure feature-harmonization branch (services/pic-sure-hpds/docker/pic-sure-hpds-etl/Dockerfile);
# it walks the mounted directory for *allConcepts.csv and writes one directory per partition next to each file.
# The directory needs an `encryption_key` file (a test-only 32-character key for this vector).
docker run --rm -v /tmp/adapted-v1:/opt/local/hpds -e LOADER_NAME=CSVLoader -e LOADER_ARGS=/opt/local/hpds <hpds-etl image>
```

The `docker run` line is the documented entrypoint contract of that image; it is not exercised by this repository's tests. The
runner-side gates are, by `etl-runners/adapt-allconcepts-csvloader/test/run-tests.sh` (`make -C etl-runners/adapt-allconcepts-csvloader test`).

## Running it

Jenkins job `adapt-allconcepts-csvloader` (`etl-runners/adapt-allconcepts-csvloader/Jenkinsfile`): `MANIFEST`, `OUTPUT` and `IDENTITY_STUDIES` are required
(`IDENTITY_STUDIES` is the `s3://` URI of the identity report, or the word `none`, which passes no `--identity-studies` and is only for
an input whose ids are known to be patient-level; pre-flight refuses an empty value, and a `none` run is UNSTABLE when it wrote any id row);
`GLOBAL_MODE` (default `both`) passes `--global-mode`; choose `split` for a runner that
does not yet accept a partition of kind `global`;
pre-flight refuses an output under the legacy bucket prefix or not empty, refuses a root volume too small for the in-scope input
(above), and probes `ListBucketVersions` / `GetObjectVersion` on the
manifest's bucket once. `RUN_ID` (when set) and `OUTPUT` must be unique among running builds: builds may run in parallel, every runner name derives from the
build number, but the terraform state of a run is named by its run id and an output prefix is checked empty, not locked. Start it by hand; it is in no orchestrator. Then load with the in-boundary runner `hpds-pheno-load`:

```
FLOWS=csvloader-split PIC_SURE_REF=feature-harmonization SPLIT_URI=<OUTPUT>
```

The runner stages `<OUTPUT>split_manifest.json` and the files it lists, so `OUTPUT` needs its trailing slash (the runner adds one).
