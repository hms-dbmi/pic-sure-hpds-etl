# SHARED: the participant database every DB-backed runner reads and writes, a long-lived
# PostgreSQL container on the Jenkins host. See docs/PARTICIPANT_DB.md.
#
#   make start  [ENV=development] [OVERWRITE=true] [RESTORE_FROM=...] [IF_LAST_RUN_FAILED=continue]
#   make backup [ENV=development] PROMOTE=true|false
#   make status [ENV=development]
#   make harmonized-load [ENV=development] HARMONIZATION=dcc DUMP_URI=s3://... [FORCE=true]
#   make test                                   the scripts' tests (stubbed; no runtime or AWS needed)

ENV     ?= development
PROMOTE ?= true
HARMONIZATION ?= dcc
FORCE   ?= false

.PHONY: start backup status harmonized-load test

start:
	@OVERWRITE="$(OVERWRITE)" RESTORE_FROM="$(RESTORE_FROM)" IF_LAST_RUN_FAILED="$(IF_LAST_RUN_FAILED)" \
		./start.sh "$(ENV)"

backup:
	@./backup.sh "$(ENV)" "$(PROMOTE)"

status:
	@../common/require-db.sh "$(ENV)"

harmonized-load:
	@FORCE="$(FORCE)" ./harmonized-load.sh "$(ENV)" "$(HARMONIZATION)" "$(DUMP_URI)"

test:
	@./test/run-tests.sh
