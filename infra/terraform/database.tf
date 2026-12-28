# RDS MySQL 8.4 in the isolated private database subnets.
#
# - Not publicly accessible; only the backend and db-init security groups may
#   reach port 3306.
# - Storage encrypted at rest (AWS-managed aws/rds key), gp3 with autoscaling.
# - Automated backups (var.db_backup_retention_days) + copy tags to snapshots.
# - Multi-AZ is a variable (false for the demo: a standby doubles the cost).
# - The master password is generated and rotated by RDS into a Secrets Manager
#   secret (manage_master_user_password); no password exists in Terraform code
#   or state.

resource "aws_db_subnet_group" "this" {
  name       = "${local.name_prefix}-db"
  subnet_ids = local.private_db_subnet_ids
  tags       = { Name = "${local.name_prefix}-db-subnet-group" }
}

resource "aws_db_instance" "this" {
  identifier = "${local.name_prefix}-mysql"

  engine         = "mysql"
  engine_version = var.db_engine_version
  instance_class = var.db_instance_class

  # "ai_chatbot" database is created by RDS on first boot; the schema tables
  # are applied afterwards by the db-init ECS task (see db_init.tf).
  db_name  = "ai_chatbot"
  username = var.db_username
  port     = 3306

  # Password is generated, stored and rotated by RDS in Secrets Manager.
  manage_master_user_password = true

  allocated_storage     = var.db_allocated_storage
  max_allocated_storage = var.db_max_allocated_storage
  storage_type          = "gp3"
  storage_encrypted     = true

  vpc_security_group_ids = [aws_security_group.rds.id]
  db_subnet_group_name   = aws_db_subnet_group.this.name
  publicly_accessible    = false
  multi_az               = var.db_multi_az

  backup_retention_period    = var.db_backup_retention_days
  backup_window              = "03:00-04:00"
  maintenance_window         = "sun:04:30-sun:05:30"
  copy_tags_to_snapshot      = true
  auto_minor_version_upgrade = true

  # Ship error + slow query logs to CloudWatch Logs.
  enabled_cloudwatch_logs_exports = ["error", "slowquery"]

  deletion_protection       = var.db_deletion_protection
  skip_final_snapshot       = var.db_skip_final_snapshot
  final_snapshot_identifier = var.db_skip_final_snapshot ? null : "${local.name_prefix}-mysql-final"

  tags = { Name = "${local.name_prefix}-mysql" }
}
