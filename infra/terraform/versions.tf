# Terraform version and provider constraints for the AWS deployment (Phase 10).
#
# State: local by default so a first `terraform apply` works with zero setup.
# For team / CI use, copy backend.tf.example to backend.tf (S3 state bucket +
# DynamoDB lock table) before the first init.

terraform {
  required_version = ">= 1.9.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.6"
    }
  }
}
