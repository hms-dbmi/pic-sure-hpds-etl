# --- Infrastructure (from split-allconcepts.tfvars) --------------------------

variable "aws_region" {
  type        = string
  description = "AWS region"
}

variable "stack_s3_bucket" {
  type        = string
  description = "Bucket holding the container tarball, run logs, and job reports"
}

variable "ami_owner_id" {
  type        = string
  description = "AMI owner account id (or 'aws-marketplace')"
}

variable "ami_name_pattern" {
  type        = string
  description = "Glob selecting the most recent matching AMI"
}

variable "instance_type" {
  type        = string
  default     = "r6i.large"
  description = <<-EOT
    Instance type. The job streams the allConcepts CSV to per-consent temp files
    on disk; only the id mapping and consent assignments live in memory, so the
    job is disk/network-bound, not memory-bound.
  EOT
}

variable "aws_account_id" {
  type        = string
  description = "Account the environment lives in; the provider refuses any other"
}

variable "vpc_id" {
  type        = string
  default     = ""
  description = "VPC to launch in; its lowest-id subnet is used when subnet_id is blank"
}

variable "subnet_id" {
  type        = string
  default     = ""
  description = "Subnet to launch the runner in. Must reach the participant DB and S3. Blank = looked up from vpc_id."
}

variable "iam_role_name" {
  type        = string
  default     = "bdc-etl-jenkins-role"
  description = "Instance profile role; the job does all S3 work as this role"
}

variable "iam_instance_profile_name" {
  type        = string
  default     = ""
  description = "Pre-existing instance profile to attach (environments/<ENV>.tfvars). Blank creates one around iam_role_name."
}

variable "vpc_security_group_ids" {
  type        = list(string)
  default     = []
  description = "Security group IDs to attach to the runner. When empty, the VPC default is used."
}

variable "root_volume_size" {
  type        = number
  default     = 50
  description = "Root EBS size in GiB (Jenkins ROOT_VOLUME_GB). Holds the container image plus the per-consent temp spool, which totals roughly the input size (phs000200's legacy allConcepts is 34 GiB). The migration orchestrator passes twice the input plus 50 GiB, at least 100, for studies of SPLIT_LARGE_STUDY_GB or more; smaller studies run on the runner pool."
}

variable "environment" {
  type        = string
  description = "ETL environment (common.mk sets TF_VAR_environment from ENV). Names the participant DB credentials' SSM parameter, /hpds-etl/<environment>/participant-db/app-credentials."
}

variable "tags" {
  type        = map(string)
  default     = {}
  description = "Additional resource tags"
}

# --- Per-run (supplied by Jenkins as TF_VAR_*) --------------------------------

variable "run_id" {
  type        = string
  description = "Correlation id passed to the job as --run-id (Jenkins BUILD_TAG)"
}

variable "name_suffix" {
  type        = string
  default     = ""
  description = "Per-run suffix keeping AWS resource names unique (Jenkins BUILD_NUMBER)"
}

variable "study_id" {
  type        = string
  description = "--study-id: the phs###### study identifier"
}

variable "abbreviation" {
  type        = string
  description = "--abbreviation: study abbreviated name"
}

variable "input_uri" {
  type        = string
  description = <<-EOT
    --input: S3 URI of the study's allConcepts CSV, e.g.
    s3://bdc-etl-data-d0d6191/avillach-73-bdcatalyst-etl/{study_id}/legacy/allConcepts/{study_id,,}_allConcepts_new_search_with_data_analyzer.csv (study id lowercased)
  EOT
}

variable "mapping_uri" {
  type        = string
  description = "--mapping: S3 URI of the hpds_id_mapping.csv produced by participants-migration. Must be an s3:// URI (the data bucket); the container resolves local paths against its own filesystem, where only /reports is mounted."
}

variable "output_uri" {
  type        = string
  description = <<-EOT
    --output: root of the per-study folders. Structure:
    {output}/{study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}.csv
  EOT
}

variable "image_tar" {
  type        = string
  default     = "hpds-etl-runner.tar.gz"
  description = <<-EOT
    Container tarball under s3://<stack_s3_bucket>/etl-runner/container/. Jenkins passes a
    per-run name so two pipelines building different commits cannot overwrite each other's
    image between upload and instance boot.
  EOT
}

variable "java_opts" {
  type        = string
  default     = "-XX:MaxRAMPercentage=75"
  description = "JAVA_OPTS for the container JVM"
}

variable "log_level" {
  type        = string
  default     = "INFO"
  description = "LOG_LEVEL for the hpds loggers"
}
