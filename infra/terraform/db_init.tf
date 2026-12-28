# One-off ECS task that applies backend/src/main/resources/db/schema.sql to the
# private RDS instance. It is the AWS equivalent of the schema.sql init script
# the local mysql container runs at first boot; ddl-auto=validate stays on and
# the SQL file remains the single source of truth.
#
# - Image: public.ecr.aws/docker/library/mysql:8.4 (has the mysql client + sh)
# - Network: private app subnets + the db-init security group (outbound 3306 to
#   RDS, 443 via NAT for image pull/logs/secrets, DNS to the VPC resolver)
# - Credentials: DB_PASSWORD from the RDS-managed Secrets Manager secret
# - Idempotent: schema.sql uses CREATE TABLE IF NOT EXISTS, safe to re-run
#
# Run it once after `terraform apply` with the command printed by
# `terraform output -raw db_bootstrap_command` (see docs/aws/README.md).

resource "aws_ecs_task_definition" "db_init" {
  family                   = "${local.name_prefix}-db-init"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.ecs_execution.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  container_definitions = jsonencode([
    {
      name      = "db-init"
      image     = "public.ecr.aws/docker/library/mysql:8.4"
      essential = true

      # Overrides the mysql image CMD; the image entrypoint execs it unchanged.
      command = ["sh", "-c", local.db_init_script]

      environment = [
        { name = "DB_HOST", value = aws_db_instance.this.address },
        { name = "DB_NAME", value = "ai_chatbot" },
        { name = "DB_USERNAME", value = var.db_username },
      ]

      secrets = [
        {
          name      = "DB_PASSWORD"
          valueFrom = "${aws_db_instance.this.master_user_secret[0].secret_arn}:password::"
        },
      ]

      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.db_init.name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "db-init"
        }
      }
    }
  ])

  tags = { Name = "${local.name_prefix}-db-init" }
}
