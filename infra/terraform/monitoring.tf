# CloudWatch Logs, alarms and the SNS topic that notifies alert_email.
# Phase 13 adds: an ERROR log metric filter, ECS/RDS/Redis/SQS/AI/cache
# alarms on top of the Phase 10 baseline, and the dashboard in dashboard.tf.

# ---- Log groups ----

resource "aws_cloudwatch_log_group" "backend" {
  name              = "/aws/ecs/${local.name_prefix}/backend"
  retention_in_days = var.log_retention_days
  tags              = { Name = "${local.name_prefix}-backend-logs" }
}

resource "aws_cloudwatch_log_group" "db_init" {
  name              = "/aws/ecs/${local.name_prefix}/db-init"
  retention_in_days = var.log_retention_days
  tags              = { Name = "${local.name_prefix}-db-init-logs" }
}

# ---- Alarm notifications ----

resource "aws_sns_topic" "alarms" {
  name = "${local.name_prefix}-alarms"
  tags = { Name = "${local.name_prefix}-alarms" }
}

resource "aws_sns_topic_subscription" "alarm_email" {
  topic_arn = aws_sns_topic.alarms.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

# ---- Alarms ----
# Every alarm publishes to the SNS topic; any alarm state (OK -> ALARM) sends
# an email. treat_missing_data = notBreaching avoids false alarms while the
# service has not emitted metrics yet.

resource "aws_cloudwatch_metric_alarm" "alb_elb_5xx" {
  alarm_name          = "${local.name_prefix}-alb-elb-5xx"
  alarm_description   = "ALB returned 5xx errors to CloudFront (no healthy backend / listener problem)"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HTTPCode_ELB_5XX_Count"
  dimensions          = { LoadBalancer = aws_lb.this.arn_suffix }
  statistic           = "Sum"
  period              = 60
  evaluation_periods  = 5
  threshold           = 5
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "alb_target_5xx" {
  alarm_name          = "${local.name_prefix}-alb-target-5xx"
  alarm_description   = "Backend returned 5xx responses (AI provider errors, DB outage, ...)"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HTTPCode_Target_5XX_Count"
  dimensions          = { LoadBalancer = aws_lb.this.arn_suffix }
  statistic           = "Sum"
  period              = 60
  evaluation_periods  = 5
  threshold           = 10
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "unhealthy_hosts" {
  alarm_name        = "${local.name_prefix}-unhealthy-hosts"
  alarm_description = "All backend targets are failing the /actuator/health readiness check"
  namespace         = "AWS/ApplicationELB"
  metric_name       = "UnHealthyHostCount"
  dimensions = {
    LoadBalancer = aws_lb.this.arn_suffix
    TargetGroup  = aws_lb_target_group.backend.arn_suffix
  }
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 2
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "rds_cpu" {
  alarm_name          = "${local.name_prefix}-rds-cpu-high"
  alarm_description   = "RDS CPU utilization above 80% for 10 minutes"
  namespace           = "AWS/RDS"
  metric_name         = "CPUUtilization"
  dimensions          = { DBInstanceIdentifier = aws_db_instance.this.identifier }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 80
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "rds_free_storage" {
  alarm_name          = "${local.name_prefix}-rds-free-storage-low"
  alarm_description   = "RDS free storage space below 2 GiB"
  namespace           = "AWS/RDS"
  metric_name         = "FreeStorageSpace"
  dimensions          = { DBInstanceIdentifier = aws_db_instance.this.identifier }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 1
  threshold           = 2147483648 # 2 GiB in bytes
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

# ---- Phase 13: deeper incident metrics ----

# Turns ERROR log lines (unexpected exceptions logged by
# GlobalExceptionHandler.handleUnexpected) into a countable custom metric in the
# same namespace the backend exports its Micrometer metrics to.
resource "aws_cloudwatch_log_metric_filter" "backend_errors" {
  name           = "${local.name_prefix}-backend-errors"
  log_group_name = aws_cloudwatch_log_group.backend.name
  pattern        = "ERROR"

  metric_transformation {
    name          = "BackendErrors"
    namespace     = local.metrics_namespace
    value         = "1"
    default_value = "0"
    unit          = "Count"
  }
}

resource "aws_cloudwatch_metric_alarm" "backend_errors" {
  alarm_name          = "${local.name_prefix}-backend-errors"
  alarm_description   = "Backend logged ERROR lines (unexpected exceptions). See the incident playbook: docs/operations/incident-playbook.md"
  namespace           = local.metrics_namespace
  metric_name         = "BackendErrors"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "ecs_cpu_high" {
  alarm_name        = "${local.name_prefix}-ecs-cpu-high"
  alarm_description = "ECS service average CPU above 85% for 10 minutes (autoscaling target is ${var.cpu_target_value}%)"
  namespace         = "AWS/ECS"
  metric_name       = "CPUUtilization"
  dimensions = {
    ClusterName = aws_ecs_cluster.this.name
    ServiceName = aws_ecs_service.backend.name
  }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 85
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "ecs_memory_high" {
  alarm_name        = "${local.name_prefix}-ecs-memory-high"
  alarm_description = "ECS service average memory above 85% for 10 minutes (autoscaling target is ${var.memory_target_value}%; check for a leak or runaway conversation history)"
  namespace         = "AWS/ECS"
  metric_name       = "MemoryUtilization"
  dimensions = {
    ClusterName = aws_ecs_cluster.this.name
    ServiceName = aws_ecs_service.backend.name
  }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 85
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "rds_connections_high" {
  alarm_name          = "${local.name_prefix}-rds-connections-high"
  alarm_description   = "Average RDS connections above ${var.rds_connections_alarm_threshold} for 10 minutes (Hikari pool exhaustion or connection leak)"
  namespace           = "AWS/RDS"
  metric_name         = "DatabaseConnections"
  dimensions          = { DBInstanceIdentifier = aws_db_instance.this.identifier }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = var.rds_connections_alarm_threshold
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

# Custom Micrometer metrics: a counter chatbot.ai.calls is published as
# chatbot.ai.calls.count with dimension outcome=success|error|circuit_open|
# bulkhead_full|rate_limited (see observability/ChatbotMetrics.java).
resource "aws_cloudwatch_metric_alarm" "ai_errors" {
  alarm_name          = "${local.name_prefix}-ai-provider-errors"
  alarm_description   = "AI provider calls failing (timeouts, 429/5xx after retries). Check OpenAI status and backend logs"
  namespace           = local.metrics_namespace
  metric_name         = "chatbot.ai.calls.count"
  dimensions          = { outcome = "error" }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 2
  threshold           = 5
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "ai_circuit_open" {
  alarm_name          = "${local.name_prefix}-ai-circuit-open"
  alarm_description   = "Resilience4j circuit breaker to OpenAI has been open for 3 minutes (users receive 503 circuit open)"
  namespace           = local.metrics_namespace
  metric_name         = "chatbot.ai.calls.count"
  dimensions          = { outcome = "circuit_open" }
  statistic           = "Sum"
  period              = 60
  evaluation_periods  = 3
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

# Redis is optional: when enable_elasticache=false REDIS_HOST points at
# 127.0.0.1, so cache errors are expected and the alarm is not created.
resource "aws_cloudwatch_metric_alarm" "cache_errors" {
  count               = var.enable_elasticache ? 1 : 0
  alarm_name          = "${local.name_prefix}-redis-cache-errors"
  alarm_description   = "Redis chat-list cache operations failing. The API fails open to MySQL, but latency and the rate limiter degrade"
  namespace           = local.metrics_namespace
  metric_name         = "chatbot.cache.errors.count"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 5
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

# The usage queue has no consumer yet (events expire after 4 days), so only the
# DLQ is alarmed: messages reach it only when a consumer fails to process them.
resource "aws_cloudwatch_metric_alarm" "usage_dlq_not_empty" {
  alarm_name          = "${local.name_prefix}-usage-dlq-not-empty"
  alarm_description   = "Usage analytics dead-letter queue has messages (a consumer failed 5 times to process an event)"
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  dimensions          = { QueueName = aws_sqs_queue.usage_dlq.name }
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}

resource "aws_cloudwatch_metric_alarm" "redis_cpu_high" {
  count               = var.enable_elasticache ? 1 : 0
  alarm_name          = "${local.name_prefix}-redis-cpu-high"
  alarm_description   = "ElastiCache Redis CPU above 80% for 10 minutes"
  namespace           = "AWS/ElastiCache"
  metric_name         = "CPUUtilization"
  dimensions          = { ReplicationGroupId = aws_elasticache_replication_group.redis[0].replication_group_id }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 80
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
}
