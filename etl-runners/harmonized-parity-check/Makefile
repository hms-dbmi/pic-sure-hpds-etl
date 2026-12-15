# PERMANENT: ephemeral runner for the harmonized-parity-check job.
#
# Job parameters arrive as TF_VAR_* environment variables:
#   TF_VAR_run_id      required
#   TF_VAR_harmonization  TF_VAR_legacy_uri  required (see terraform/variables.tf)
#
# Run locally:
#   export TF_VAR_run_id=local-1 TF_VAR_name_suffix=local1 TF_VAR_harmonization=... TF_VAR_legacy_uri=...
#   make package && make run && make fetch-reports && make validate
NAME := harmonized-parity-check

include ../common.mk

.PHONY: preflight validate

preflight:
	@./preflight.sh

validate:
	@./validate.sh $(REPORTS_DIR) "$(TF_VAR_run_id)"
