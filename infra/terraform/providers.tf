provider "aws" {
  region = var.aws_region

  # Every resource created by this configuration carries these tags, so cost
  # allocation reports and the budget filter can group them by Project.
  default_tags {
    tags = {
      Project     = var.project_name
      Environment = var.environment
      ManagedBy   = "terraform"
    }
  }
}
