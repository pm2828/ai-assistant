# Input variables for the AWS architecture (Phase 10).
# Copy terraform.tfvars.example to terraform.tfvars (git-ignored) and edit.
# Every variable has a default except alert_email, which AWS Budgets and the
# CloudWatch alarms need so that someone is notified.

# ---- General ----

variable "aws_region" {
  description = "AWS region. The defaults assume us-east-1 so one ACM certificate (which must live in us-east-1 for CloudFront) can be used by both CloudFront and the ALB."
  type        = string
  default     = "us-east-1"
}

variable "project_name" {
  description = "Short project name used as a prefix/name for every resource."
  type        = string
  default     = "ai-chatbot"
}

variable "environment" {
  description = "Deployment environment suffix (dev, staging, prod)."
  type        = string
  default     = "dev"
}

variable "alert_email" {
  description = "Email address subscribed to CloudWatch alarm and AWS Budget notifications."
  type        = string
}

variable "monthly_budget_usd" {
  description = "Monthly AWS cost budget in USD; alerts fire at 50%, 80%, 100% actual and 100% forecasted."
  type        = number
  default     = 100
}

# ---- Application ----

variable "backend_image_tag" {
  description = "Image tag of the backend in ECR to deploy (Phase 11 CI pushes git SHA tags; 'latest' works for the manual first deploy)."
  type        = string
  default     = "latest"
}

variable "openai_model" {
  description = "OpenAI model passed to the backend as OPENAI_MODEL."
  type        = string
  default     = "gpt-4o-mini"
}

variable "log_level" {
  description = "Application log level (LOG_LEVEL_APP). INFO in AWS; DEBUG spams CloudWatch and costs money."
  type        = string
  default     = "INFO"
}

variable "desired_count" {
  description = "Initial number of ECS tasks. Use 2 for production across two AZs."
  type        = number
  default     = 1
}

variable "min_capacity" {
  description = "Minimum number of ECS tasks for Application Auto Scaling."
  type        = number
  default     = 1
}

variable "max_capacity" {
  description = "Maximum number of ECS tasks for Application Auto Scaling."
  type        = number
  default     = 4
}

variable "task_cpu" {
  description = "Fargate task CPU units (512 = 0.5 vCPU)."
  type        = number
  default     = 512
}

variable "task_memory" {
  description = "Fargate task memory in MiB. The JVM heap is 75% of this (-XX:MaxRAMPercentage=75.0)."
  type        = number
  default     = 1024
}

variable "cpu_target_value" {
  description = "Target average ECS service CPU utilization (%) for scale-out."
  type        = number
  default     = 60
}

variable "memory_target_value" {
  description = "Target average ECS service memory utilization (%) for scale-out."
  type        = number
  default     = 75
}

# ---- Database (RDS MySQL) ----

variable "db_instance_class" {
  description = "RDS instance class. db.t4g.micro keeps the demo cheap; use r6g/t4g.large + multi_az for production."
  type        = string
  default     = "db.t4g.micro"
}

variable "db_engine_version" {
  description = "RDS MySQL engine version (major.minor; AWS resolves the latest minor patch)."
  type        = string
  default     = "8.4"
}

variable "db_allocated_storage" {
  description = "Initial RDS storage in GiB (gp3)."
  type        = number
  default     = 20
}

variable "db_max_allocated_storage" {
  description = "Upper limit in GiB for RDS storage autoscaling."
  type        = number
  default     = 100
}

variable "db_backup_retention_days" {
  description = "Automated RDS backup retention in days."
  type        = number
  default     = 7
}

variable "db_multi_az" {
  description = "Create a standby RDS instance in the second AZ. False for the demo, true for production."
  type        = bool
  default     = false
}

variable "db_deletion_protection" {
  description = "Block accidental RDS deletion. False for the demo so terraform destroy works."
  type        = bool
  default     = false
}

variable "db_skip_final_snapshot" {
  description = "Skip the final RDS snapshot on destroy. False for production."
  type        = bool
  default     = true
}

variable "db_username" {
  description = "RDS master username (max 16 chars). The password is generated and stored by RDS in Secrets Manager."
  type        = string
  default     = "chatbot_admin"
}

variable "rds_connections_alarm_threshold" {
  description = "Average RDS DatabaseConnections per minute that triggers the connections alarm. With DB_POOL_MAX_SIZE=10 and max_capacity=4 tasks the ceiling is ~40; the default leaves headroom for the db-init task and deploys."
  type        = number
  default     = 60
}

# ---- Redis (ElastiCache) ----

variable "enable_elasticache" {
  description = "Create a single-node ElastiCache Redis for the chat-list cache and per-user send limit. Set false to save ~$12/month; the app degrades gracefully and the Redis health indicator is disabled."
  type        = bool
  default     = true
}

variable "redis_node_type" {
  description = "ElastiCache node type."
  type        = string
  default     = "cache.t4g.micro"
}

# ---- Network ----

variable "vpc_cidr" {
  description = "CIDR block of the VPC. Subnets are carved out as /24s: public 0-1, private app 10-11, private db 20-21."
  type        = string
  default     = "10.20.0.0/16"
}

variable "single_nat_gateway" {
  description = "Use one NAT gateway for both AZs (~$33/month vs ~$66 for two). False gives per-AZ NAT for production HA."
  type        = bool
  default     = true
}

# ---- Domain / TLS (optional) ----

variable "app_domain" {
  description = "Custom domain for the frontend, e.g. app.example.com. Requires acm_certificate_arn."
  type        = string
  default     = ""
}

variable "api_domain" {
  description = "Custom domain for the ALB API origin, e.g. api.example.com. Requires acm_certificate_arn; enables HTTPS between CloudFront and the ALB."
  type        = string
  default     = ""
}

variable "acm_certificate_arn" {
  description = "ARN of an issued ACM certificate in us-east-1 covering app_domain and api_domain (e.g. a wildcard). Leave empty for the demo mode using the default *.cloudfront.net certificate."
  type        = string
  default     = ""
}

variable "route53_zone_id" {
  description = "Optional Route 53 hosted zone ID for the alias records of app_domain and api_domain. Leave empty to manage DNS elsewhere."
  type        = string
  default     = ""
}

variable "cloudfront_price_class" {
  description = "CloudFront price class (PriceClass_100 = US/Europe only, cheapest)."
  type        = string
  default     = "PriceClass_100"
}

# ---- Operations ----

variable "log_retention_days" {
  description = "CloudWatch Logs retention for the ECS log groups."
  type        = number
  default     = 14
}

variable "secret_recovery_window_days" {
  description = "Secrets Manager recovery window. 0 deletes immediately on destroy (demo); use 7-30 in production."
  type        = number
  default     = 0
}

variable "enable_deletion_protection" {
  description = "Enable ALB deletion protection. False for the demo so terraform destroy works."
  type        = bool
  default     = false
}

variable "force_destroy_buckets" {
  description = "Allow terraform destroy to delete non-empty S3 buckets (demo convenience; false in production)."
  type        = bool
  default     = true
}

# ---- CI/CD: GitHub Actions OIDC (Phase 11) ----

variable "enable_github_oidc" {
  description = "Create the GitHub Actions OIDC provider + least-privilege deploy role (no static AWS keys). If the account already has GitHub's OIDC provider, import it or set this to false."
  type        = bool
  default     = true
}

variable "github_repository" {
  description = "GitHub repository allowed to assume the deploy role, in owner/name form."
  type        = string
  default     = "pm2828/ai-assistant"
}

variable "github_branch" {
  description = "Branch whose workflows may assume the deploy role (only the CD workflow on main should deploy)."
  type        = string
  default     = "main"
}

variable "github_oidc_thumbprints" {
  description = "TLS thumbprints for token.actions.githubusercontent.com. AWS trusts GitHub's OIDC issuer and does not validate these for GitHub; override only if AWS changes the requirement."
  type        = list(string)
  default     = ["6938fd4d98bab03faadb97b34396831e3780aea1", "1c58a3a8518e8759bf075b76b750d4f2df264fcd"]
}
