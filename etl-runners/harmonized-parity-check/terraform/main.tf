provider "aws" {
  region = var.aws_region
  # Refuse to touch any account but the environment's: a wrong-profile apply fails fast.
  allowed_account_ids = [var.aws_account_id]
}

# Harmonized data, run standalone. Compares the harmonization's rows from the participant database
# with the legacy completed allConcepts file, on a self-terminating EC2 instance. Read-only.
module "etl_runner" {
  source = "../../../terraform-modules/etl-runner"

  aws_region                = var.aws_region
  module_name               = "harmonized-parity-check"
  name_suffix               = var.name_suffix
  stack_s3_bucket           = var.stack_s3_bucket
  ami_owner_id              = var.ami_owner_id
  ami_name_pattern          = var.ami_name_pattern
  instance_type             = var.instance_type
  vpc_id                    = var.vpc_id
  subnet_id                 = var.subnet_id
  vpc_security_group_ids    = var.vpc_security_group_ids
  iam_role_name             = var.iam_role_name
  iam_instance_profile_name = var.iam_instance_profile_name
  root_volume_size          = var.root_volume_size

  job_name  = "harmonized-parity-check"
  run_id    = var.run_id
  image_tar = var.image_tar
  java_opts = var.java_opts
  log_level = var.log_level

  uses_participant_db = true
  environment         = var.environment

  job_params = merge(
    { harmonization = var.harmonization, legacy = var.legacy_uri },
    var.studies != "" ? { studies = var.studies } : {},
    var.managed_inputs_uri != "" ? { managed_inputs = var.managed_inputs_uri } : {}
  )

  tags = merge({
    Project  = "PIC-SURE HPDS ETL"
    Pipeline = "harmonized"
  }, var.tags)
}
