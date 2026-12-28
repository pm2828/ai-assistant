# Useful values after `terraform apply`. Used by the deploy runbook
# (docs/aws/README.md) and by Phase 11 CI/CD.

output "frontend_url" {
  description = "Public URL of the React SPA (custom domain when configured, otherwise the CloudFront domain)."
  value       = local.ui_custom_domain ? "https://${var.app_domain}" : "https://${aws_cloudfront_distribution.this.domain_name}"
}

output "cloudfront_distribution_id" {
  description = "CloudFront distribution ID for cache invalidations."
  value       = aws_cloudfront_distribution.this.id
}

output "frontend_bucket_name" {
  description = "S3 bucket that receives the Vite build output (frontend/dist)."
  value       = aws_s3_bucket.frontend.id
}

output "alb_dns_name" {
  description = "ALB DNS name (only reachable through CloudFront: CloudFront prefix list + X-Origin-Verify header)."
  value       = aws_lb.this.dns_name
}

output "ecr_repository_url" {
  description = "ECR repository URL for the backend image."
  value       = aws_ecr_repository.backend.repository_url
}

output "backend_image_uri" {
  description = "Full image URI deployed by the current task definition."
  value       = local.backend_image_uri
}

output "ecs_cluster_name" {
  description = "ECS cluster name."
  value       = aws_ecs_cluster.this.name
}

output "ecs_service_name" {
  description = "ECS service name."
  value       = aws_ecs_service.backend.name
}

output "rds_endpoint" {
  description = "RDS MySQL endpoint (private: reachable only from the backend and db-init security groups)."
  value       = aws_db_instance.this.address
}

output "rds_master_secret_arn" {
  description = "ARN of the RDS-managed Secrets Manager secret holding the master password."
  value       = aws_db_instance.this.master_user_secret[0].secret_arn
  sensitive   = true
}

output "openai_secret_arn" {
  description = "Secrets Manager ARN of OPENAI_API_KEY; set its value before sending messages."
  value       = aws_secretsmanager_secret.openai_api_key.arn
}

output "openai_key_update_command" {
  description = "AWS CLI command to store the real OpenAI API key in Secrets Manager."
  value       = "aws secretsmanager put-secret-value --secret-id ${aws_secretsmanager_secret.openai_api_key.arn} --secret-string <YOUR_OPENAI_API_KEY>"
}

output "sqs_usage_queue_url" {
  description = "URL of the usage analytics queue (published by the backend with the task role)."
  value       = aws_sqs_queue.usage.url
}

output "sqs_usage_dlq_url" {
  description = "URL of the usage analytics dead-letter queue."
  value       = aws_sqs_queue.usage_dlq.url
}

output "db_init_task_definition_arn" {
  description = "ARN of the one-off db-init task definition that applies schema.sql."
  value       = aws_ecs_task_definition.db_init.arn
}

output "db_bootstrap_command" {
  description = "Complete aws ecs run-task command that applies backend/src/main/resources/db/schema.sql to RDS."
  value       = "aws ecs run-task --region ${var.aws_region} --cluster ${aws_ecs_cluster.this.name} --launch-type FARGATE --task-definition ${aws_ecs_task_definition.db_init.arn} --network-configuration \"awsvpcConfiguration={subnets=[${join(",", local.private_app_subnet_ids)}],securityGroups=[${aws_security_group.db_init.id}],assignPublicIp=DISABLED}\""
}

output "github_actions_role_arn" {
  description = "IAM role ARN the CD workflow assumes via OIDC (store as the AWS_ROLE_ARN GitHub secret). Empty when enable_github_oidc = false."
  value       = var.enable_github_oidc ? aws_iam_role.github_actions_deploy[0].arn : ""
}

# ---- Phase 13: monitoring ----

output "cloudwatch_dashboard_name" {
  description = "CloudWatch dashboard with ALB, ECS, RDS, Redis, SQS, custom chatbot metrics and ERROR logs."
  value       = aws_cloudwatch_dashboard.main.dashboard_name
}

output "cloudwatch_dashboard_url" {
  description = "Console URL of the CloudWatch overview dashboard."
  value       = "https://${var.aws_region}.console.aws.amazon.com/cloudwatch/home?region=${var.aws_region}#dashboards:name=${aws_cloudwatch_dashboard.main.dashboard_name}"
}

output "alarms_sns_topic_arn" {
  description = "SNS topic that delivers every CloudWatch alarm to alert_email."
  value       = aws_sns_topic.alarms.arn
}

output "metrics_namespace" {
  description = "Custom CloudWatch namespace for application metrics, the BackendErrors log metric and their alarms."
  value       = local.metrics_namespace
}

output "backend_log_group_name" {
  description = "CloudWatch Logs group of the backend tasks (for Logs Insights queries)."
  value       = aws_cloudwatch_log_group.backend.name
}
