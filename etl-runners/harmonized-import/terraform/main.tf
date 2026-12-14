provider "aws" {
  region = var.aws_region
  # Refuse to touch any account but the environment's: a wrong-profile apply fails fast.
  allowed_account_ids = [var.aws_account_id]
}

# Harmonized data, run standalone for a new DCC release. Decodes the release into a SQL dump for
# harmonized-db-load, on a self-terminating EC2 instance. Needs no database.
module "etl_runner" {
  source = "../../../terraform-modules/etl-runner"

  aws_region                = var.aws_region
  module_name               = "harmonized-import"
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

  job_name  = "harmonized-import"
  run_id    = var.run_id
  image_tar = var.image_tar
  java_opts = var.java_opts
  log_level = var.log_level

  uses_participant_db = false
  environment         = var.environment

  job_params = merge(
    {
      harmonization = var.harmonization
      release       = var.release_uri
      phs_mapping   = var.phs_mapping_uri
      data_root     = var.data_root
      output        = var.output_uri
    },
    var.documentation_uri != "" ? { documentation = var.documentation_uri } : {}
  )

  tags = merge({
    Project  = "PIC-SURE HPDS ETL"
    Pipeline = "harmonized"
  }, var.tags)
}
