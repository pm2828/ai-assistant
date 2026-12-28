# IAM roles for ECS Fargate (task execution role vs task role).
#
# - Execution role: used by the ECS agent to pull the image from ECR, write
#   logs to CloudWatch and fetch Secrets Manager values before the container
#   starts. It needs AmazonECSTaskExecutionRolePolicy + GetSecretValue on the
#   three secrets the task references (two app secrets + the RDS-managed one).
# - Task role: the identity of the running application code. Least privilege:
#   only sqs:SendMessage on the usage analytics queue (used by
#   SqsUsageEventPublisher through the default AWS SDK credential chain) and
#   cloudwatch:PutMetricData restricted to the application metrics namespace
#   (Micrometer CloudWatch export, Phase 13).

data "aws_iam_policy_document" "ecs_tasks_assume_role" {
  statement {
    sid     = "EcsTasksAssumeRole"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}

# ---- Execution role ----

resource "aws_iam_role" "ecs_execution" {
  name               = "${local.name_prefix}-ecs-execution"
  description        = "ECS agent role: pull images, write logs, inject secrets"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume_role.json
}

resource "aws_iam_role_policy_attachment" "ecs_execution_managed" {
  role       = aws_iam_role.ecs_execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

data "aws_iam_policy_document" "ecs_execution_secrets" {
  statement {
    sid     = "ReadTaskSecrets"
    effect  = "Allow"
    actions = ["secretsmanager:GetSecretValue"]
    resources = [
      aws_secretsmanager_secret.openai_api_key.arn,
      aws_secretsmanager_secret.jwt_secret.arn,
      aws_db_instance.this.master_user_secret[0].secret_arn,
    ]
  }
}

resource "aws_iam_role_policy" "ecs_execution_secrets" {
  name   = "read-task-secrets"
  role   = aws_iam_role.ecs_execution.id
  policy = data.aws_iam_policy_document.ecs_execution_secrets.json
}

# ---- Task role ----

resource "aws_iam_role" "ecs_task" {
  name               = "${local.name_prefix}-ecs-task"
  description        = "Application role: publish usage events to SQS and app metrics to CloudWatch"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume_role.json
}

data "aws_iam_policy_document" "ecs_task_sqs" {
  statement {
    sid       = "PublishUsageEvents"
    effect    = "Allow"
    actions   = ["sqs:SendMessage"]
    resources = [aws_sqs_queue.usage.arn]
  }
}

resource "aws_iam_role_policy" "ecs_task_sqs" {
  name   = "publish-usage-events"
  role   = aws_iam_role.ecs_task.id
  policy = data.aws_iam_policy_document.ecs_task_sqs.json
}

# PutMetricData has no resource-level permissions, so the role can write to
# "*" but only inside the application namespace (condition key
# cloudwatch:namespace). Other namespaces and all other CloudWatch APIs stay
# denied.
data "aws_iam_policy_document" "ecs_task_cloudwatch" {
  statement {
    sid       = "PublishAppMetrics"
    effect    = "Allow"
    actions   = ["cloudwatch:PutMetricData"]
    resources = ["*"]

    condition {
      test     = "StringEquals"
      variable = "cloudwatch:namespace"
      values   = [local.metrics_namespace]
    }
  }
}

resource "aws_iam_role_policy" "ecs_task_cloudwatch" {
  name   = "publish-app-metrics"
  role   = aws_iam_role.ecs_task.id
  policy = data.aws_iam_policy_document.ecs_task_cloudwatch.json
}
