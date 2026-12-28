# Async usage analytics queue from Phase 6: the backend publishes one JSON
# usage event per assistant reply (USAGE_ANALYTICS_SQS_ENABLED=true). A DLQ
# captures messages that a future consumer cannot process (maxReceiveCount 5).

resource "aws_sqs_queue" "usage_dlq" {
  name                      = "${local.name_prefix}-usage-dlq"
  message_retention_seconds = 1209600 # 14 days
  sqs_managed_sse_enabled   = true
  tags                      = { Name = "${local.name_prefix}-usage-dlq" }
}

resource "aws_sqs_queue" "usage" {
  name                       = "${local.name_prefix}-usage"
  message_retention_seconds  = 345600 # 4 days
  visibility_timeout_seconds = 30
  sqs_managed_sse_enabled    = true
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.usage_dlq.arn
    maxReceiveCount     = 5
  })
  tags = { Name = "${local.name_prefix}-usage" }
}
