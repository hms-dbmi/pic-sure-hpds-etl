#!/bin/bash
#
# harmonized-db-load: loads a harmonization's source dump into the participant database as schema
# harmonized_<id>, where harmonized-all-concepts joins it with participants and consents.
#
#   1. The dump's current S3 version is compared with harmonized_<id>._load_state. When that version
#      is already loaded nothing is done (FORCE=true loads it again). With KEEP_LOADED=true (the
#      pipeline's default when no dump is named) a schema loaded from a different dump is kept: the
#      dump given is only the one to load when nothing is, so a newer release loaded on purpose is
#      not replaced by the legacy backup.
#   2. The dump is copied into the container (its size checked against S3) and restored into a
#      scratch database, harmonized_<id>_restore: a plain SQL dump (the legacy dccharmonized backup,
#      or one harmonized-import wrote) through psql, a custom-format one through pg_restore. Ownership
#      and privilege statements, and any CREATE DATABASE or \connect, are dropped: the roles and
#      databases they name do not exist here.
#   3. There its data set tables (schema decoded) and data dictionary (dict.metadata, if any) are moved
#      into schema harmonized_<id> (the dictionary as _metadata), each data set indexed on
#      source_study_accession, and _load_state records the dump and its version.
#   4. That schema replaces the one in the participant database in a single transaction (psql -1), so
#      a reader sees the old data or the new, never part of either. The app role gets read access.
#   5. The scratch database and the staged files are removed, also when a step fails.
#
# The schema is not in the participant DB backups (they dump schema etl only), so a database restored
# from one has none: the next load finds no _load_state and loads again.
#
# Usage:  harmonized-load.sh <env> <harmonization-id> <dump s3:// URI>
# Env:    FORCE=true|false  KEEP_LOADED=true|false
# Exit:   0 loaded, or already current | 1 anything else
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
source "$HERE/lib.sh"

pdb_init "${1:?usage: harmonized-load.sh <env> <harmonization-id> <dump s3:// URI>}"
HRMN_ID="${2:?usage: harmonized-load.sh <env> <harmonization-id> <dump s3:// URI>}"
DUMP_URI="${3:?usage: harmonized-load.sh <env> <harmonization-id> <dump s3:// URI>}"
FORCE="${FORCE:-false}"
KEEP_LOADED="${KEEP_LOADED:-false}"

hrmn_log() { echo "[$(date -u +%H:%M:%S)] [harmonized-db] $*"; }

[[ "$HRMN_ID" =~ ^[a-z][a-z0-9_]*$ ]] || pdb_die "harmonization id must be lowercase letters, digits and _, got '$HRMN_ID'"
[[ "$DUMP_URI" =~ ^s3://[A-Za-z0-9._-]+/[A-Za-z0-9._/:@+=,-]+$ ]] \
    || pdb_die "the dump must be an s3://<bucket>/<key> URI (letters, digits and . _ / : @ + = , - only), got '$DUMP_URI'"
case "$FORCE" in true|false) ;; *) pdb_die "FORCE must be true or false, got '$FORCE'" ;; esac
case "$KEEP_LOADED" in true|false) ;; *) pdb_die "KEEP_LOADED must be true or false, got '$KEEP_LOADED'" ;; esac

SCHEMA="harmonized_$HRMN_ID"
SCRATCH="${SCHEMA}_restore"
STAGE_DIR="/tmp/hrmn-load-$HRMN_ID"
DUMP_REST="${DUMP_URI#s3://}"
DUMP_BUCKET="${DUMP_REST%%/*}"
DUMP_KEY="${DUMP_REST#*/}"

[[ "$(pdb_state)" == up ]] || pdb_die "$CONTAINER is not up: run participant-db-start first"

# ---- 1. already loaded? -----------------------------------------------------------------------

LOADED=""
if [[ "$(PDB_PSQL_DB="$DB_NAME" pdb_psql -tAc "SELECT to_regclass('$SCHEMA._load_state') IS NOT NULL" | tr -d '[:space:]')" == t ]]; then
    LOADED=$(PDB_PSQL_DB="$DB_NAME" pdb_psql -tAc \
        "SELECT dump_uri || ' ' || version_id FROM $SCHEMA._load_state ORDER BY loaded_at DESC LIMIT 1" | tr -d '\r')
fi
if [[ "$KEEP_LOADED" == true && "$FORCE" != true && -n "$LOADED" && "${LOADED% *}" != "$DUMP_URI" ]]; then
    hrmn_log "WARNING: $SCHEMA holds ${LOADED% *} (version ${LOADED##* }), not $DUMP_URI: keeping it." \
        "Name the dump to switch sources."
    exit 0
fi

read -r DUMP_VERSION DUMP_BYTES DUMP_ETAG < <(aws s3api head-object --bucket "$DUMP_BUCKET" --key "$DUMP_KEY" \
    --region "$REGION" --query '[VersionId, ContentLength, ETag]' --output text 2>/dev/null || echo missing missing missing)
[[ "$DUMP_BYTES" =~ ^[0-9]+$ ]] || pdb_die "cannot read $DUMP_URI (missing, or no access)"
# An unversioned bucket reports VersionId None: the ETag then tells versions apart. Either one pins
# the download below, so the version recorded is the version loaded.
DUMP_ETAG="${DUMP_ETAG//\"/}"
if [[ -z "$DUMP_VERSION" || "$DUMP_VERSION" == None || "$DUMP_VERSION" == null ]]; then
    DUMP_VERSION="etag-$DUMP_ETAG"
    PIN=(--if-match "\"$DUMP_ETAG\"")
else
    PIN=(--version-id "$DUMP_VERSION")
fi
[[ "$DUMP_VERSION" =~ ^[A-Za-z0-9._-]+$ ]] || pdb_die "unexpected version id '$DUMP_VERSION' for $DUMP_URI"
hrmn_log "Source $DUMP_URI: version $DUMP_VERSION, $DUMP_BYTES bytes"

if [[ "$LOADED" == "$DUMP_URI $DUMP_VERSION" && "$FORCE" != true ]]; then
    hrmn_log "$SCHEMA already holds $DUMP_URI version $DUMP_VERSION: nothing to do (FORCE=true reloads it)"
    exit 0
fi
hrmn_log "Loading $SCHEMA (currently: ${LOADED:-nothing loaded})"

# Staged dump, its restore, and the copy moved into the participant DB, with room to spare.
FREE_KB=$(pdb_free_kb)
if [[ "$FREE_KB" =~ ^[0-9]+$ ]] && (( FREE_KB * 1024 < DUMP_BYTES * 4 )); then
    pdb_die "not enough space in $CONTAINER for the load: $((FREE_KB / 1024)) MB free, the dump is $((DUMP_BYTES / 1048576)) MB (needs 4x)"
fi

FIFO_DIR=$(mktemp -d)
cleanup() {
    rm -rf "$FIFO_DIR"
    "$DOCKER" exec -u postgres "$CONTAINER" rm -rf "$STAGE_DIR" >/dev/null 2>&1 || true
    pdb_psql -c "DROP DATABASE IF EXISTS $SCRATCH" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# ---- 2. restore into the scratch database -----------------------------------------------------

pdb_psql -c "DROP DATABASE IF EXISTS $SCRATCH" -c "CREATE DATABASE $SCRATCH" \
    || pdb_die "could not create the scratch database $SCRATCH"
"$DOCKER" exec -u postgres "$CONTAINER" sh -c "rm -rf $STAGE_DIR && mkdir -p $STAGE_DIR" \
    || pdb_die "could not prepare $STAGE_DIR"

hrmn_log "Copying the dump into $CONTAINER"
# get-object writes only to a file: a FIFO streams it into the container without a host copy.
mkfifo "$FIFO_DIR/dump"
"$DOCKER" exec -i -u postgres "$CONTAINER" sh -c "cat > $STAGE_DIR/dump" < "$FIFO_DIR/dump" &
STAGER=$!
if ! aws s3api get-object --bucket "$DUMP_BUCKET" --key "$DUMP_KEY" "${PIN[@]}" --region "$REGION" \
        "$FIFO_DIR/dump" >/dev/null; then
    kill "$STAGER" 2>/dev/null || true
    wait "$STAGER" 2>/dev/null || true
    pdb_die "download of $DUMP_URI version $DUMP_VERSION failed"
fi
wait "$STAGER" || pdb_die "copying $DUMP_URI into $CONTAINER failed"
STAGED=$("$DOCKER" exec "$CONTAINER" stat -c %s "$STAGE_DIR/dump" | tr -d '[:space:]')
[[ "$STAGED" == "$DUMP_BYTES" ]] || pdb_die "staged dump is $STAGED bytes; $DUMP_URI is $DUMP_BYTES"

# Statements naming roles or databases that do not exist here, psql meta-commands a newer pg_dump
# writes that psql 16 does not know, and an older pg_dump's CREATE SCHEMA public (which already
# exists). COPY data blocks pass through untouched.
# Cluster-wide statements go too: a --clean --create dump of a database named postgres starts with
# DROP DATABASE postgres, which runs from the scratch database and removes the server's own.
"$DOCKER" exec -i -u postgres "$CONTAINER" sh -c "cat > $STAGE_DIR/filter.awk" <<'AWK' || pdb_die "could not stage the dump filter"
incopy { print; if ($0 == "\\.") incopy = 0; next }
/^COPY .* FROM stdin;$/ { incopy = 1; print; next }
/^ALTER .* OWNER TO / { next }
/^(GRANT|REVOKE) / { next }
/^ALTER DEFAULT PRIVILEGES / { next }
/^(CREATE|ALTER|DROP) (DATABASE|ROLE|USER|GROUP|TABLESPACE) / { next }
/^ALTER SYSTEM / { next }
/^\\(connect|restrict|unrestrict)( |$)/ { next }
/^SET transaction_timeout/ { next }
/^COMMENT ON EXTENSION / { next }
/^CREATE SCHEMA public;$/ { print "CREATE SCHEMA IF NOT EXISTS public;"; next }
{ print }
AWK

FORMAT=$("$DOCKER" exec "$CONTAINER" head -c 5 "$STAGE_DIR/dump" 2>/dev/null || true)
hrmn_log "Restoring into $SCRATCH ($([[ "$FORMAT" == PGDMP ]] && echo custom || echo plain) format)"
if [[ "$FORMAT" == PGDMP ]]; then
    "$DOCKER" exec -u postgres "$CONTAINER" pg_restore --no-owner --no-privileges --exit-on-error \
        -d "$SCRATCH" "$STAGE_DIR/dump" || pdb_die "pg_restore of $DUMP_URI failed"
else
    "$DOCKER" exec -u postgres "$CONTAINER" sh -c \
        "awk -f $STAGE_DIR/filter.awk $STAGE_DIR/dump | psql -X -q -v ON_ERROR_STOP=1 -d $SCRATCH" >/dev/null \
        || pdb_die "restoring $DUMP_URI failed (the statement psql stopped at is above)"
fi
"$DOCKER" exec -u postgres "$CONTAINER" rm -f "$STAGE_DIR/dump" || true

# ---- 3. reshape it into the harmonization's schema --------------------------------------------

PDB_PSQL_DB="$SCRATCH" pdb_psql <<SQL || pdb_die "the dump does not hold the expected tables (above)"
DROP SCHEMA IF EXISTS $SCHEMA CASCADE;
CREATE SCHEMA $SCHEMA;
DO \$\$
DECLARE
    t record;
    moved int := 0;
BEGIN
    IF to_regnamespace('decoded') IS NULL THEN
        RAISE EXCEPTION 'the dump has no schema "decoded" (its data set tables)';
    END IF;
    FOR t IN SELECT table_name FROM information_schema.tables
             WHERE table_schema = 'decoded' AND table_type = 'BASE TABLE' ORDER BY table_name LOOP
        IF left(t.table_name, 1) = '_' THEN
            RAISE EXCEPTION 'data set table decoded.% starts with _, which is reserved for the loader', t.table_name;
        END IF;
        EXECUTE format('ALTER TABLE decoded.%I SET SCHEMA $SCHEMA', t.table_name);
        IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = '$SCHEMA'
                   AND table_name = t.table_name AND column_name = 'source_study_accession') THEN
            EXECUTE format('CREATE INDEX ON $SCHEMA.%I (source_study_accession)', t.table_name);
        END IF;
        moved := moved + 1;
    END LOOP;
    IF moved = 0 THEN
        RAISE EXCEPTION 'schema "decoded" holds no tables';
    END IF;
    IF to_regclass('dict.metadata') IS NOT NULL THEN
        ALTER TABLE dict.metadata RENAME TO _metadata;
        ALTER TABLE dict._metadata SET SCHEMA $SCHEMA;
    END IF;
    RAISE NOTICE '% data set table(s) moved into $SCHEMA', moved;
END
\$\$;
CREATE TABLE $SCHEMA._load_state (
    dump_uri   TEXT NOT NULL,
    version_id TEXT NOT NULL,
    loaded_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO $SCHEMA._load_state (dump_uri, version_id) VALUES ('$DUMP_URI', '$DUMP_VERSION');
SQL

# ---- 4. swap it into the participant database -------------------------------------------------

hrmn_log "Moving $SCHEMA into $DB_NAME"
"$DOCKER" exec -u postgres "$CONTAINER" pg_dump --no-owner --no-privileges --no-comments \
    --schema="$SCHEMA" --file="$STAGE_DIR/schema.sql" "$SCRATCH" \
    || pdb_die "pg_dump of $SCHEMA from $SCRATCH failed"
"$DOCKER" exec -u postgres "$CONTAINER" psql -X -q -v ON_ERROR_STOP=1 -d "$DB_NAME" --single-transaction \
    -c "DROP SCHEMA IF EXISTS $SCHEMA CASCADE" \
    -f "$STAGE_DIR/schema.sql" \
    -c "GRANT USAGE ON SCHEMA $SCHEMA TO $DB_USERNAME" \
    -c "GRANT SELECT ON ALL TABLES IN SCHEMA $SCHEMA TO $DB_USERNAME" >/dev/null \
    || pdb_die "replacing $SCHEMA in $DB_NAME failed; the schema there is unchanged"
# pg_dump carries no planner statistics: gather them now rather than on the first job's queries.
PDB_PSQL_DB="$DB_NAME" pdb_psql <<SQL >/dev/null || hrmn_log "WARNING: ANALYZE of $SCHEMA failed; autovacuum will gather its statistics"
DO \$\$
DECLARE t record;
BEGIN
    FOR t IN SELECT table_name FROM information_schema.tables WHERE table_schema = '$SCHEMA' LOOP
        EXECUTE format('ANALYZE $SCHEMA.%I', t.table_name);
    END LOOP;
END
\$\$;
SQL
TABLES=$(PDB_PSQL_DB="$DB_NAME" pdb_psql -tAc \
    "SELECT string_agg(table_name, ', ' ORDER BY table_name) FROM information_schema.tables WHERE table_schema = '$SCHEMA'" \
    | tr -d '\r')
hrmn_log "Loaded $DUMP_URI (version $DUMP_VERSION) into $DB_NAME.$SCHEMA: ${TABLES:-no tables}"
