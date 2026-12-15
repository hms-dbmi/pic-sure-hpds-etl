# Harmonized ETL Pipeline

Writes harmonized data sets (the TOPMed DCC harmonized phenotypes first) into each source study's
**own consent partitions**, so harmonized rows share the study's consents. Replaces the legacy
`harmonized-curation` Jenkins jobs, which built one `HRMN_allConcepts.csv` outside the consent
partitions and controlled access with a separate `\_harmonized_consent\` variable (now deprecated).

Orchestrated by [`/Jenkinsfile.harmonized`](../Jenkinsfile.harmonized) (Jenkins job
`harmonized-etl-pipeline`). Both [permanent](PERMANENT_PIPELINE.md#harmonized-data-sets) and
[migration](MIGRATION_PIPELINE.md#harmonized-data-sets) pipelines call it for the studies of their
run that managed inputs mark for a harmonization.

## Table of Contents

- [How It Works](#how-it-works)
- [From the Legacy Jobs](#from-the-legacy-jobs)
- [Harmonizations](#harmonizations)
- [S3 Layout](#s3-layout)
- [Pipeline DAG](#pipeline-dag)
- [Stage: Load Harmonized Source](#stage-load-harmonized-source)
- [Stage: Harmonized AllConcepts](#stage-harmonized-allconcepts)
- [Standalone: Parity Check](#standalone-parity-check)
- [Standalone: Importing a New DCC Release](#standalone-importing-a-new-dcc-release)
- [Parameters](#parameters)
- [Exit Codes](#exit-codes)

---

## How It Works

A harmonization's source data holds one row per value, keyed by the study it came from and the
subject's dbGaP id: `(source_study_accession, dbgap_subject_id, concept_path, nval, tval)`. For a
study S, `harmonized-all-concepts` resolves each of S's rows to the `DBGap` participant consented in
S (from the participant DB, which the SSTR load or the migration populated from the SSTR in S's
folder), and writes it into that participant's consent group of S:

```
{DATA_ROOT}/{S}/allConcepts/c{code}/{S}_allConcepts_c{code}.csv        the study's own rows
{DATA_ROOT}/{S}/allConcepts/c{code}/{S}_allConcepts_c{code}_dcc.csv    its DCC harmonized rows
{DATA_ROOT}/{S}/allConcepts/c{code}/{S}_c{code}_allConcepts_MERGED.csv  both, joined by the merge
```

Merge AllConcepts already joins every `*_allConcepts_*` source in a consent folder and re-merges
when one is added, changed or deleted, so the manifest needs nothing new: a partition is still
`{study}.c{code}`.

**Re-consenting.** Each run rebuilds a study's harmonized files from its participants' consents as
they are now. A participant who moved from `c1` to `c2` has their harmonized rows written under
`c2` only; a consent group left with none loses its file. Only the studies in the run are touched:
reloading one study never changes another study's partitions, even when a participant is in both
(a row goes only to the study named by its `source_study_accession`). Existing harmonized
files are merged as they are until this pipeline rewrites them. They are removed only when a study
loses its mark: the permanent pipeline's per-study generator then deletes that harmonization's files
for the study (`--remove-harmonizations`), so the merge stops publishing them.

---

## From the Legacy Jobs

| Legacy (`harmonized-curation` folder, EntityGenerator jars) | Now |
|---|---|
| *Curation - Import DCC Harmonized Datasets*: download the tarballs, create the `dccharmonized` DB | [`harmonized-import`](#standalone-importing-a-new-dcc-release) decodes a release into a SQL dump; `harmonized-db-load` loads it |
| *Curation - Update Subject Mappings for DCC Studies*: each study's `PatientMapping.v2.csv` into `hpds_mappings.merged_mappings (dbgap_id, phs, hpds_id)` | The participant DB: `participants` (`source = DBGap`) joined to `consents` |
| *Curation - Pull Telemetries and Mappings for DCC Studies*: SSTR API telemetry pulls | Dropped (nothing read them). SSTRs come from each study's folder, through the SSTR load |
| *Curation - Build Harmonized AllConcepts*: `decoded.*` ⋈ `merged_mappings` → `HRMN_allConcepts.csv`, `hrmn_metadata.json` | `harmonized-all-concepts`, per study and consent group; `hrmn_metadata.json` with `--metadata-output` |
| *ETL - Update DCC Harmonized* (the two above, in order) | `harmonized-etl-pipeline` |
| `ConsentGroupGenerator`'s `\_harmonized_consent\` | Deprecated: the rows are in the study's consent partitions |
| `HarmonizedMappingGenerator` (EAV + data dictionary decode) | `DccRelease` / `harmonized-import` (same rules) |
| `util.study_versions` ∩ managed inputs, minus MAYOVTE | Managed inputs: ready and `DCC Harmonized = Yes`, minus MAYOVTE (phs000289, phs001402) |

Kept from the legacy build query: a row is written only when its subject resolves and it has a
value (`nval`, or a `tval`), as `hpds_id, concept_path, nval, tval, 0`; a row with both writes both.
Changed: a blank `tval` (whitespace only) counts as no value, as in every other allConcepts file;
concept paths are `µ`-delimited like every other allConcepts file; and the studies are those managed
inputs mark ready and harmonized, not every study the DCC listed. Check the effect with the
[parity check](#standalone-parity-check).

---

## Harmonizations

A harmonization is a `HarmonizationSource` bean
([`DccHarmonization`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/harmonized/DccHarmonization.java)
for DCC) plus an entry in `harmonizations()` in
[`orchestrator.groovy`](../etl-runners/common/orchestrator.groovy):

| | DCC |
|---|---|
| id (`HARMONIZATION`, `--harmonization`) | `dcc` |
| managed-inputs column (`Yes` = part of it) | `DCC Harmonized` |
| participant-DB schema | `harmonized_dcc` |
| file suffix in the consent folders | `_dcc` |
| folder under `DATA_ROOT` | `dcc_harmonized/` |
| source dump | `dcc_harmonized/DCC_harmonized_backup.sql` |
| excluded studies | MAYOVTE: phs000289, phs001402 (incompatible consents) |

A new methodology needs a new bean and a new entry, and a source dump with its data set tables in
schema `decoded` (columns `source_study_accession, dbgap_subject_id, concept_path, nval, tval`). The
pipelines then trigger it for studies marked in its column, with no other change.

---

## S3 Layout

```
{DATA_ROOT}/
├── dcc_harmonized/
│   ├── DCC_harmonized_backup.sql          the legacy dccharmonized database (plain SQL dump): the source
│   ├── completed/HRMN_allConcepts.csv     the legacy output, for the parity check
│   ├── phs-mapping.tsv                    for harmonized-import: phs, topmed_study per DCC study
│   ├── releases/<name>/                   a new release's files, and the dump harmonized-import writes
│   └── metadata/hrmn_metadata.json        the source's data dictionary (standalone runs)
└── {study_id}/
    ├── rawData/sstr_{study_id}.v{n}.txt   the SSTR (loaded by the SSTR load; read by harmonized-import)
    └── allConcepts/c{code}/{study_id}_allConcepts_c{code}_dcc.csv
```

---

## Pipeline DAG

```
                                   CALLED_BY=standalone      CALLED_BY=permanent | migration
Resolve studies                    ✔                          ✔   (STUDY_IDS from the caller)
Build ▸ Tests ▸ Package image      ✔                          –   (the caller's image)
Start participant DB               ✔ (no run id: read only)   –   (the caller started it)
Load harmonized source             ✔ harmonized-db-load       ✔
Harmonized allConcepts             ✔ harmonized-all-concepts  ✔
Merge AllConcepts                  ✔ the run's studies        –   (the caller merges)
AllConcepts manifest               ✔                          –   (the caller publishes)
```

**Resolve studies** checks the parameters and reads managed inputs: `STUDY_IDS`, each of which must
be marked for the harmonization, or every ready, marked study. The job skips the harmonization's
excluded studies.

A standalone run only reads the participant DB (the harmonization's schema is not in its backups),
so it neither marks it dirty nor backs it up. Never run it while `/Jenkinsfile` or
`Jenkinsfile.migration` runs: they share the participant DB and the partitions.

Per-study outcomes land in `downstream-artifacts/study-outcomes/harmonized-<id>.tsv`
(`study_id, result, rows, reason`).

---

## Stage: Load Harmonized Source

**Job:** `harmonized-db-load` ([`Jenkinsfile.harmonized-load`](../etl-runners/participant-db/Jenkinsfile.harmonized-load),
[`harmonized-load.sh`](../etl-runners/participant-db/harmonized-load.sh))

Loads the source dump into the participant DB as schema `harmonized_<id>`, unless
`harmonized_<id>._load_state` already records that S3 version (`FORCE_SOURCE_RELOAD` reloads it).
Which dump:

| `HARMONIZED_SOURCE_DUMP` | Loaded |
|---|---|
| set | that dump (switches releases) |
| blank, nothing loaded | `{DATA_ROOT}/dcc_harmonized/DCC_harmonized_backup.sql` |
| blank, the default loaded | the default again only if its S3 version changed |
| blank, another dump loaded | nothing: it is kept, with a warning in the load's log (`KEEP_LOADED`) |

The permanent and migration pipelines leave it blank, so a release loaded standalone stays loaded
until another dump is named.

```
copy exactly the S3 version checked into the container (size checked against S3)
  ─▶ restore into a scratch database harmonized_<id>_restore
       plain SQL through psql, without ownership/privilege statements, \connect or cluster-wide statements (database, role, tablespace, ALTER SYSTEM);
       pg_dump custom format through pg_restore --no-owner --no-privileges
  ─▶ move decoded.* into harmonized_<id> (indexed on source_study_accession);
     dict.metadata, if any, becomes harmonized_<id>._metadata; record _load_state
  ─▶ replace harmonized_<id> in etl_db in ONE transaction; grant the app role SELECT
  ─▶ drop the scratch database (also on failure)
```

A reader sees the old data or the new, never part of either. Since the backups dump schema `etl`
only, a participant DB restored from a backup has no `harmonized_<id>`: the next run loads it again.

---

## Stage: Harmonized AllConcepts

**Job:** `harmonized-all-concepts`
**Class:** [`HarmonizedAllConceptsJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/harmonized/HarmonizedAllConceptsJob.java)
**Runs:** once, on one runner, for every study in the run.

### Input

- `--harmonization`, `--output` (`DATA_ROOT`), `--studies` (blank: every ready, marked study),
  `--metadata-output` (optional)
- schema `harmonized_<id>` (every table not starting `_` is a data set, and must have the five
  columns above), and `participants` / `consents`

### Flow

```
every named study excluded? (then done: nothing to write)
DATA_ROOT on S3: bucket versioning Enabled? (else exit 5)
_load_state present? (else exit 5: run harmonized-db-load)
every data set table has the five columns? (else exit 3)
For each study S:
  S's DBGap participants with a consent in S                 none: NO_CONSENTS, files left as they are
  for each consent group c of S:
    S's rows ⋈ participants consented in c                    dbgap_subject_id as text (a numeric
    ─▶ {S}_allConcepts_c{code}_dcc.csv when it has rows       column without its fraction), paths µ
  delete S's _dcc file in every other consent folder of S
A sweep: list source accessions not in the run (UNTARGETED_ACCESSIONS)
--metadata-output: _metadata as hrmn_metadata.json
```

### Report

`harmonized-all-concepts-<runId>.json`: per study (`studyResults`) its status (`HARMONIZED`,
`NO_ROWS`, `NO_CONSENTS`, `FAILED`), rows per consent group, participants per consent group, source
rows that did not resolve (and how many subjects), and the files written and removed.

| Code | Severity | Meaning |
|---|---|---|
| `NOT_FLAGGED`, `UNKNOWN_STUDY`, `BAD_STUDY_ID`, `NO_STUDIES` | error | bad `--studies`, or a sweep with no ready, marked study (nothing read) |
| `EXCLUDED_STUDY` | info | a named study the harmonization never covers; skipped |
| `NO_STUDIES` | info | every named study is excluded: success, nothing read or written |
| `STUDY_FAILED` | error | the study's writes failed; the others still ran |
| `NO_CONSENTS` | warning | the study is not in the participant DB; its files are unchanged |
| `NO_HARMONIZED_ROWS` | warning | none of its rows resolved (check `source_study_accession`) |
| `UNRESOLVED_SUBJECTS`, `BOTH_VALUES`, `UNTARGETED_ACCESSIONS` | info | expected; counts in the report |

---

## Standalone: Parity Check

**Job:** `harmonized-parity-check`
**Class:** [`HarmonizedParityCheckJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/harmonized/HarmonizedParityCheckJob.java)

Compares, per concept path, the rows `harmonized-all-concepts` produces from the loaded source with
the legacy `completed/HRMN_allConcepts.csv` (`LEGACY`): rows, distinct participants, numeric rows and
their sum, text values and a digest of their sorted values. HPDS ids differ between the two, so
participants are compared as counts. The harmonization's excluded studies are left out, named or
not. Read-only; writes `harmonized-parity-<id>.csv` (one row per
concept path: `MATCH`, `DIFFERENT` with the measures that differ, `ONLY_LEGACY`, `ONLY_CURRENT`).
Any difference makes the build UNSTABLE.

Expected differences: the legacy file covered every DCC study managed inputs named (ready or not),
used the consents of its time, and kept blank text values. Run `harmonized-db-load` first.

---

## Standalone: Importing a New DCC Release

**Job:** `harmonized-import`
**Class:** [`HarmonizedImportJob`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/harmonized/HarmonizedImportJob.java)
(rules in [`DccRelease`](../src/main/java/edu/harvard/hms/dbmi/avillach/hpds/etl/jobs/harmonized/DccRelease.java))

1. Copy the release (`topmed_dcc_harmonized_*.tar.gz`, or their `*_eav.txt` and `*_variable_DD.txt`)
   from the NHLBI bucket to `{DATA_ROOT}/dcc_harmonized/releases/<name>/`, and the UW-GAC
   `phs-mapping.tsv` for it to `{DATA_ROOT}/dcc_harmonized/phs-mapping.tsv`.
2. Run `harmonized-import` (`RELEASE`, `PHS_MAPPING`, `DATA_ROOT`, `OUTPUT` =
   `{DATA_ROOT}/dcc_harmonized/releases/<name>/DCC_harmonized_<name>.sql`, optionally
   `DOCUMENTATION`: the UW-GAC per-variable JSON, for descriptions).
3. Run `harmonized-etl-pipeline` standalone with `HARMONIZED_SOURCE_DUMP` set to that dump. The
   other pipelines keep it loaded from then on. Copy it over `dcc_harmonized/DCC_harmonized_backup.sql`
   too (the bucket is versioned), so a participant DB restored from a backup, which has no
   `harmonized_<id>`, loads it rather than the legacy data.

The import follows the legacy `HarmonizedMappingGenerator`: per data set, the EAV file's subject key
(column 2), variable and value (the last two columns); values of an `encoded` variable decoded with
the data dictionary's `code=value` pairs (columns 9 on); concept path
`\DCC Harmonized data set\<data set>\<variable>\`, the data set named from the file
(`topmed_dcc_harmonized_<data set>_v<n>_…`). A subject key is `<topmed_study>_<subject id>`: the
phs mapping names the study's accession(s), and each accession's SSTR in its study folder maps the
subject id (`SUBJECT_ID`) to its `dbgap_subject_id`. No SSTR API call. A numeric variable's value is
`nval` when it parses, else `tval`.

The report lists, per data set, the values that did not resolve (per DCC study), keys naming a
study not in the phs mapping, values with no code in the dictionary, and accessions with no SSTR.
`STUDY_UNRESOLVED` (none of a DCC study's values matched its SSTR) usually means its subject ids are
in another column: the legacy job read JHS from `SOURCE_SUBJECT_ID2`, CARDIA from `SUBJID` and GOLDN
from `SUBJECT_ID` in their Subject MULTI files.

---

## Parameters

`Jenkinsfile.harmonized`. Data paths are under `s3://bdc-etl-data-d0d6191/avillach-73-bdcatalyst-etl/` (`…/`).

| Parameter | Default | Description |
|-----------|---------|-------------|
| `HARMONIZATION` | `dcc` | Which harmonization |
| `STUDY_IDS` | (blank) | Studies to (re)harmonize; blank = every ready, marked study |
| `CALLED_BY` | `standalone` | `permanent` / `migration` when a pipeline calls it |
| `MANAGED_INPUTS` | (blank) | **Required.** Managed inputs CSV (`s3://`) |
| `DATA_ROOT` | `…/BAM_testing` | Per-study folders (`s3://`, versioned) |
| `HARMONIZED_SOURCE_DUMP` | (blank) | Source dump; blank keeps the one loaded, else `{DATA_ROOT}/dcc_harmonized/DCC_harmonized_backup.sql` ([table](#stage-load-harmonized-source)) |
| `FORCE_SOURCE_RELOAD` | `false` | Reload the dump even if that version is loaded |
| `WRITE_METADATA` | `true` | Standalone: write `dcc_harmonized/metadata/hrmn_metadata.json` |
| `HARMONIZED_JOB` / `HARMONIZED_DB_LOAD_JOB` | `harmonized-all-concepts` / `harmonized-db-load` | Child jobs |
| `HARMONIZED_TIMEOUT_SECONDS` | `10800` | Runner timeout (exit 124) |
| `PREBUILT_IMAGE_TAR` | (blank) | The caller's runner image |
| `PREFLIGHT_ONLY` | `false` | Resolve the studies and stop |
| `RUN_INTEGRATION_TESTS`, `MERGE_ALLCONCEPTS_*`, `ALLCONCEPTS_MANIFEST_JOB`, `ALL_CONCEPTS_OUTPUT`, `DB_START_JOB` | as `/Jenkinsfile` | Standalone only |

---

## Exit Codes

As every job (see `ExitCode.java`): `0` success, `2` validation (a bad study list, a failed study, an
empty legacy file, nothing resolved), `3` data (a data set table lacks a column; an unreadable release
file), `4` infrastructure (retried once), `5` config (the source is not loaded), `124` timeout.
