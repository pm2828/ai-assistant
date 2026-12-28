# Shared data sources and computed names/values.

data "aws_caller_identity" "current" {}

data "aws_availability_zones" "available" {
  state = "available"
}

locals {
  name_prefix = "${var.project_name}-${var.environment}"
  account_id  = data.aws_caller_identity.current.account_id

  # Two AZs keep the demo cheap; every tier spans both for ALB/ECS placement.
  azs = slice(data.aws_availability_zones.available.names, 0, 2)

  public_subnet_ids      = aws_subnet.public[*].id
  private_app_subnet_ids = aws_subnet.private_app[*].id
  private_db_subnet_ids  = aws_subnet.private_db[*].id

  # Custom domains are opt-in: without an ACM certificate the demo uses the
  # default *.cloudfront.net certificate and an HTTP CloudFront -> ALB origin.
  ui_custom_domain    = var.app_domain != "" && var.acm_certificate_arn != ""
  api_uses_https      = var.api_domain != "" && var.acm_certificate_arn != ""
  api_origin_domain   = local.api_uses_https ? var.api_domain : aws_lb.this.dns_name
  api_origin_protocol = local.api_uses_https ? "https-only" : "http-only"
  api_listener_arn    = local.api_uses_https ? aws_lb_listener.https[0].arn : aws_lb_listener.http[0].arn

  frontend_bucket_name = "${var.project_name}-${var.environment}-frontend-${local.account_id}"
  logs_bucket_name     = "${var.project_name}-${var.environment}-logs-${local.account_id}"

  backend_image_uri = "${aws_ecr_repository.backend.repository_url}:${var.backend_image_tag}"

  # Custom CloudWatch namespace for application metrics (Micrometer export),
  # the ERROR log metric filter and their alarms/dashboard widgets (Phase 13).
  metrics_namespace = "AiChatbot/${local.name_prefix}"

  # Browsers send an Origin header on same-origin POSTs. CloudFront forwards it
  # to the ALB, where Spring sees the ALB origin host (not the CloudFront host)
  # and treats the request as cross-origin. Whitelisting the public CloudFront
  # origin(s) keeps Spring Security's CorsFilter happy (same class of bug as the
  # nginx $host issue in Phase 9).
  cors_allowed_origins = join(",", compact([
    "https://${aws_cloudfront_distribution.this.domain_name}",
    local.ui_custom_domain ? "https://${var.app_domain}" : "",
  ]))

  # Environment variables for the backend container. Secrets are injected
  # separately through ECS `secrets` (Secrets Manager), never here.
  backend_environment = {
    SERVER_PORT                = "8080"
    DB_URL                     = "jdbc:mysql://${aws_db_instance.this.address}:3306/ai_chatbot?sslMode=REQUIRED&serverTimezone=UTC"
    DB_USERNAME                = var.db_username
    JPA_DDL_AUTO               = "validate"
    DB_CONNECTION_TIMEOUT      = "3000"
    DB_VALIDATION_TIMEOUT      = "2000"
    DB_POOL_MAX_SIZE           = "10"
    DB_POOL_MIN_IDLE           = "2"
    REDIS_HOST                 = var.enable_elasticache ? aws_elasticache_replication_group.redis[0].primary_endpoint_address : "127.0.0.1"
    REDIS_PORT                 = "6379"
    REDIS_TIMEOUT              = "2s"
    REDIS_CONNECT_TIMEOUT      = "2s"
    CHAT_LIST_CACHE_TTL        = "60s"
    SEND_RATE_LIMIT_PER_MINUTE = "30"
    # Redis is optional: without ElastiCache the readiness probe must not fail
    # because of a cache the app can run without (fail-open, Phase 6).
    MANAGEMENT_HEALTH_REDIS_ENABLED = var.enable_elasticache ? "true" : "false"
    OPENAI_MODEL                    = var.openai_model
    OPENAI_BASE_URL                 = "https://api.openai.com/v1"
    OPENAI_CONNECT_TIMEOUT          = "5s"
    OPENAI_READ_TIMEOUT             = "30s"
    OPENAI_MAX_RETRIES              = "2"
    OPENAI_MAX_HISTORY_MESSAGES     = "20"
    OPENAI_SYSTEM_PROMPT            = "You are a helpful assistant."
    JWT_EXPIRATION                  = "15m"
    CORS_ALLOWED_ORIGINS            = local.cors_allowed_origins
    USAGE_ANALYTICS_SQS_ENABLED     = "true"
    USAGE_ANALYTICS_QUEUE_URL       = aws_sqs_queue.usage.url
    AWS_REGION                      = var.aws_region
    LOG_LEVEL_APP                   = var.log_level
    IDEMPOTENCY_RETENTION           = "24h"
    # Phase 13: ship chatbot.* meters to CloudWatch through the task role.
    CLOUDWATCH_METRICS_ENABLED   = "true"
    CLOUDWATCH_METRICS_NAMESPACE = local.metrics_namespace
  }

  # One-off `db-init` ECS task: runs the same schema.sql the local MySQL
  # container applies at first boot, so Hibernate's ddl-auto=validate finds the
  # tables. mysql:8.4 already ships the client and `sh`; the SQL is passed via a
  # quoted heredoc so no shell expansion happens inside it.
  schema_sql     = file("${path.module}/../../backend/src/main/resources/db/schema.sql")
  db_init_script = "mysql --protocol=TCP -h \"$DB_HOST\" -P 3306 -u \"$DB_USERNAME\" -p\"$DB_PASSWORD\" \"$DB_NAME\" <<'SCHEMA_EOF'\n${local.schema_sql}\nSCHEMA_EOF\n"
}
