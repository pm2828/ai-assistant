# CloudWatch dashboard: one overview pane for the API, AI provider, cache,
# database, queues and logs (Phase 13). Widgets mirror the alarms in
# monitoring.tf: AWS native namespaces for infrastructure and the custom
# AiChatbot/<name_prefix> namespace for application metrics.
#
# Custom metric names follow Micrometer's CloudWatch naming: a counter
# chatbot.x is published as chatbot.x.count and a timer chatbot.y as
# chatbot.y.avg / .max / .sum / .count (milliseconds).

resource "aws_cloudwatch_dashboard" "main" {
  dashboard_name = "${local.name_prefix}-overview"

  dashboard_body = jsonencode({
    widgets = concat(
      [
        # ---- Row 0: ALB traffic, errors and latency ----
        {
          type   = "metric"
          x      = 0
          y      = 0
          width  = 12
          height = 6
          properties = {
            title  = "ALB requests and errors"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              ["AWS/ApplicationELB", "RequestCount", "LoadBalancer", aws_lb.this.arn_suffix, { label = "Requests", stat = "Sum" }],
              ["AWS/ApplicationELB", "HTTPCode_Target_5XX_Count", "LoadBalancer", aws_lb.this.arn_suffix, { label = "Backend 5xx", stat = "Sum" }],
              ["AWS/ApplicationELB", "HTTPCode_ELB_5XX_Count", "LoadBalancer", aws_lb.this.arn_suffix, { label = "ALB 5xx", stat = "Sum" }],
              ["AWS/ApplicationELB", "HTTPCode_Target_4XX_Count", "LoadBalancer", aws_lb.this.arn_suffix, { label = "Backend 4xx", stat = "Sum" }],
            ]
          }
        },
        {
          type   = "metric"
          x      = 12
          y      = 0
          width  = 12
          height = 6
          properties = {
            title  = "ALB target response time (seconds)"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              ["AWS/ApplicationELB", "TargetResponseTime", "LoadBalancer", aws_lb.this.arn_suffix, { label = "avg", stat = "Average" }],
              ["AWS/ApplicationELB", "TargetResponseTime", "LoadBalancer", aws_lb.this.arn_suffix, { label = "p95", stat = "p95" }],
            ]
          }
        },

        # ---- Row 1: ECS tasks, resource usage and ERROR log lines ----
        {
          type   = "metric"
          x      = 0
          y      = 6
          width  = 12
          height = 6
          properties = {
            title  = "ECS service CPU and memory (%)"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              ["AWS/ECS", "CPUUtilization", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", aws_ecs_service.backend.name, { label = "CPU %", stat = "Average" }],
              ["AWS/ECS", "MemoryUtilization", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", aws_ecs_service.backend.name, { label = "Memory %", stat = "Average" }],
            ]
            annotations = {
              horizontal = [
                { label = "CPU scale-out target", value = var.cpu_target_value },
                { label = "Memory scale-out target", value = var.memory_target_value },
              ]
            }
          }
        },
        {
          type   = "metric"
          x      = 12
          y      = 6
          width  = 6
          height = 6
          properties = {
            title  = "ECS tasks (Container Insights)"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              ["ECS/ContainerInsights", "RunningTaskCount", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", aws_ecs_service.backend.name, { label = "Running", stat = "Average" }],
              ["ECS/ContainerInsights", "DesiredTaskCount", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", aws_ecs_service.backend.name, { label = "Desired", stat = "Average" }],
              ["ECS/ContainerInsights", "PendingTaskCount", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", aws_ecs_service.backend.name, { label = "Pending", stat = "Average" }],
            ]
          }
        },
        {
          type   = "metric"
          x      = 18
          y      = 6
          width  = 6
          height = 6
          properties = {
            title  = "Application ERROR log lines (metric filter)"
            region = var.aws_region
            view   = "timeSeries"
            period = 300
            metrics = [
              [local.metrics_namespace, "BackendErrors", { label = "ERROR lines", stat = "Sum" }],
            ]
          }
        },

        # ---- Row 2: business activity and AI provider outcomes ----
        {
          type   = "metric"
          x      = 0
          y      = 12
          width  = 12
          height = 6
          properties = {
            title  = "Chatbot activity (chatbot.* counters)"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              [local.metrics_namespace, "chatbot.messages.sent.count", { label = "Messages sent", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.messages.replayed.count", { label = "Idempotent replays", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.send.rate_limited.count", { label = "429 rate limited", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.idempotency.conflicts.count", { label = "409 conflicts", stat = "Sum" }],
            ]
          }
        },
        {
          type   = "metric"
          x      = 12
          y      = 12
          width  = 12
          height = 6
          properties = {
            title  = "AI provider calls by outcome (chatbot.ai.calls.count)"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              [local.metrics_namespace, "chatbot.ai.calls.count", "outcome", "success", { label = "success", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.ai.calls.count", "outcome", "error", { label = "error", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.ai.calls.count", "outcome", "circuit_open", { label = "circuit open (503)", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.ai.calls.count", "outcome", "bulkhead_full", { label = "bulkhead full (503)", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.ai.calls.count", "outcome", "rate_limited", { label = "self rate limited (429)", stat = "Sum" }],
            ]
          }
        },

        # ---- Row 3: AI latency, Redis cache health and token usage ----
        {
          type   = "metric"
          x      = 0
          y      = 18
          width  = 8
          height = 6
          properties = {
            title  = "AI provider latency (ms, successful calls)"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              [local.metrics_namespace, "chatbot.ai.latency.avg", { label = "avg", stat = "Average" }],
              [local.metrics_namespace, "chatbot.ai.latency.max", { label = "max", stat = "Maximum" }],
            ]
          }
        },
        {
          type   = "metric"
          x      = 8
          y      = 18
          width  = 8
          height = 6
          properties = {
            title  = "Redis chat-list cache and rate-limit fail-open"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              [local.metrics_namespace, "chatbot.cache.hits.count", { label = "cache hits", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.cache.misses.count", { label = "cache misses", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.cache.errors.count", { label = "cache errors", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.rate_limiter.fail_open.count", { label = "rate-limit fail-open", stat = "Sum" }],
            ]
          }
        },
        {
          type   = "metric"
          x      = 16
          y      = 18
          width  = 8
          height = 6
          properties = {
            title  = "Token usage reported by provider"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              [local.metrics_namespace, "chatbot.tokens.prompt.count", { label = "prompt tokens", stat = "Sum" }],
              [local.metrics_namespace, "chatbot.tokens.completion.count", { label = "completion tokens", stat = "Sum" }],
            ]
          }
        },

        # ---- Row 4: RDS CPU, connections, storage and memory ----
        {
          type   = "metric"
          x      = 0
          y      = 24
          width  = 12
          height = 6
          properties = {
            title  = "RDS CPU (%) and connections"
            region = var.aws_region
            view   = "timeSeries"
            period = 60
            metrics = [
              ["AWS/RDS", "CPUUtilization", "DBInstanceIdentifier", aws_db_instance.this.identifier, { label = "CPU %", stat = "Average" }],
              ["AWS/RDS", "DatabaseConnections", "DBInstanceIdentifier", aws_db_instance.this.identifier, { label = "Connections", stat = "Average", yAxis = "right" }],
            ]
          }
        },
        {
          type   = "metric"
          x      = 12
          y      = 24
          width  = 12
          height = 6
          properties = {
            title  = "RDS free storage and freeable memory (bytes)"
            region = var.aws_region
            view   = "timeSeries"
            period = 300
            metrics = [
              ["AWS/RDS", "FreeStorageSpace", "DBInstanceIdentifier", aws_db_instance.this.identifier, { label = "Free storage", stat = "Average" }],
              ["AWS/RDS", "FreeableMemory", "DBInstanceIdentifier", aws_db_instance.this.identifier, { label = "Freeable memory", stat = "Average" }],
            ]
          }
        },

        # ---- Row 5: SQS usage analytics ----
        {
          type   = "metric"
          x      = 0
          y      = 30
          width  = 12
          height = 6
          properties = {
            title  = "Usage analytics queues (no consumer yet: messages expire after 4 days)"
            region = var.aws_region
            view   = "timeSeries"
            period = 300
            metrics = [
              ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", aws_sqs_queue.usage.name, { label = "usage queue visible", stat = "Average" }],
              ["AWS/SQS", "ApproximateNumberOfMessagesNotVisible", "QueueName", aws_sqs_queue.usage.name, { label = "usage queue in flight", stat = "Average" }],
              ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", aws_sqs_queue.usage_dlq.name, { label = "DLQ visible", stat = "Average" }],
            ]
          }
        },
      ],
      # ---- Optional Redis widget (only when ElastiCache is enabled) ----
      var.enable_elasticache ? [{
        type   = "metric"
        x      = 12
        y      = 30
        width  = 12
        height = 6
        properties = {
          title  = "ElastiCache Redis CPU (%) and connections"
          region = var.aws_region
          view   = "timeSeries"
          period = 60
          metrics = [
            ["AWS/ElastiCache", "CPUUtilization", "ReplicationGroupId", aws_elasticache_replication_group.redis[0].replication_group_id, { label = "CPU %", stat = "Average" }],
            ["AWS/ElastiCache", "CurrConnections", "ReplicationGroupId", aws_elasticache_replication_group.redis[0].replication_group_id, { label = "Connections", stat = "Average", yAxis = "right" }],
          ]
        }
      }] : [],
      # ---- Row 6: recent ERROR log lines from Logs Insights ----
      [{
        type   = "log"
        x      = 0
        y      = 36
        width  = 24
        height = 8
        properties = {
          title  = "Recent ERROR log lines (backend)"
          region = var.aws_region
          view   = "table"
          query  = "SOURCE '${aws_cloudwatch_log_group.backend.name}' | fields @timestamp, @message | filter @message like / ERROR / | sort @timestamp desc | limit 20"
        }
      }]
    )
  })
}
