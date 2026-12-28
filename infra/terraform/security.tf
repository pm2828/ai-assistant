# Security groups: one per tier, least-privilege ingress/egress rules.
#
#   internet -> CloudFront -> ALB:80/443 -> backend:8080 -> RDS:3306
#                                                     -> Redis:6379 (optional)
#                                                     -> anywhere:443 (NAT, OpenAI & AWS APIs)
#   db-init (one-off task) -> RDS:3306 + anywhere:443 (image pull, logs, secrets)
#
# The ALB security group only trusts the AWS-managed CloudFront origin-facing
# prefix list, so nobody can bypass CloudFront and talk to the ALB directly.

data "aws_ec2_managed_prefix_list" "cloudfront" {
  name = "com.amazonaws.global.cloudfront.origin-facing"
}

# ---- ALB ----

resource "aws_security_group" "alb" {
  name        = "${local.name_prefix}-alb"
  description = "Public ALB - accepts traffic only from CloudFront"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${local.name_prefix}-alb" }
}

resource "aws_vpc_security_group_ingress_rule" "alb_from_cloudfront_http" {
  security_group_id = aws_security_group.alb.id
  description       = "CloudFront origin-facing prefix list to ALB :80"
  prefix_list_id    = data.aws_ec2_managed_prefix_list.cloudfront.id
  from_port         = 80
  to_port           = 80
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_ingress_rule" "alb_from_cloudfront_https" {
  security_group_id = aws_security_group.alb.id
  description       = "CloudFront origin-facing prefix list to ALB :443"
  prefix_list_id    = data.aws_ec2_managed_prefix_list.cloudfront.id
  from_port         = 443
  to_port           = 443
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_backend" {
  security_group_id            = aws_security_group.alb.id
  description                  = "Forward /api/* requests to backend tasks"
  referenced_security_group_id = aws_security_group.backend.id
  from_port                    = 8080
  to_port                      = 8080
  ip_protocol                  = "tcp"
}

# ---- Backend (ECS Fargate) ----

resource "aws_security_group" "backend" {
  name        = "${local.name_prefix}-backend"
  description = "ECS backend tasks - traffic only from the ALB"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${local.name_prefix}-backend" }
}

resource "aws_vpc_security_group_ingress_rule" "backend_from_alb" {
  security_group_id            = aws_security_group.backend.id
  description                  = "ALB to backend :8080"
  referenced_security_group_id = aws_security_group.alb.id
  from_port                    = 8080
  to_port                      = 8080
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "backend_to_rds" {
  security_group_id            = aws_security_group.backend.id
  description                  = "Backend to RDS MySQL :3306"
  referenced_security_group_id = aws_security_group.rds.id
  from_port                    = 3306
  to_port                      = 3306
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "backend_to_redis" {
  count                        = var.enable_elasticache ? 1 : 0
  security_group_id            = aws_security_group.backend.id
  description                  = "Backend to ElastiCache Redis :6379"
  referenced_security_group_id = aws_security_group.redis[0].id
  from_port                    = 6379
  to_port                      = 6379
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "backend_https" {
  security_group_id = aws_security_group.backend.id
  description       = "OpenAI API, ECR, CloudWatch Logs, Secrets Manager, SQS via NAT"
  cidr_ipv4         = "0.0.0.0/0"
  from_port         = 443
  to_port           = 443
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "backend_dns_udp" {
  security_group_id = aws_security_group.backend.id
  description       = "DNS to the VPC resolver"
  cidr_ipv4         = var.vpc_cidr
  from_port         = 53
  to_port           = 53
  ip_protocol       = "udp"
}

resource "aws_vpc_security_group_egress_rule" "backend_dns_tcp" {
  security_group_id = aws_security_group.backend.id
  description       = "DNS over TCP to the VPC resolver"
  cidr_ipv4         = var.vpc_cidr
  from_port         = 53
  to_port           = 53
  ip_protocol       = "tcp"
}

# ---- RDS MySQL ----

resource "aws_security_group" "rds" {
  name        = "${local.name_prefix}-rds"
  description = "RDS MySQL - traffic only from backend tasks and the db-init task"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${local.name_prefix}-rds" }
}

resource "aws_vpc_security_group_ingress_rule" "rds_from_backend" {
  security_group_id            = aws_security_group.rds.id
  description                  = "Backend to RDS MySQL :3306"
  referenced_security_group_id = aws_security_group.backend.id
  from_port                    = 3306
  to_port                      = 3306
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_ingress_rule" "rds_from_db_init" {
  security_group_id            = aws_security_group.rds.id
  description                  = "One-off db-init task to RDS MySQL :3306"
  referenced_security_group_id = aws_security_group.db_init.id
  from_port                    = 3306
  to_port                      = 3306
  ip_protocol                  = "tcp"
}

# ---- ElastiCache Redis (optional) ----

resource "aws_security_group" "redis" {
  count       = var.enable_elasticache ? 1 : 0
  name        = "${local.name_prefix}-redis"
  description = "ElastiCache Redis - traffic only from backend tasks"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${local.name_prefix}-redis" }
}

resource "aws_vpc_security_group_ingress_rule" "redis_from_backend" {
  count                        = var.enable_elasticache ? 1 : 0
  security_group_id            = aws_security_group.redis[0].id
  description                  = "Backend to Redis :6379"
  referenced_security_group_id = aws_security_group.backend.id
  from_port                    = 6379
  to_port                      = 6379
  ip_protocol                  = "tcp"
}

# ---- db-init (one-off schema bootstrap task) ----

resource "aws_security_group" "db_init" {
  name        = "${local.name_prefix}-db-init"
  description = "One-off db-init ECS task - outbound only"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${local.name_prefix}-db-init" }
}

resource "aws_vpc_security_group_egress_rule" "db_init_to_rds" {
  security_group_id            = aws_security_group.db_init.id
  description                  = "db-init to RDS MySQL :3306"
  referenced_security_group_id = aws_security_group.rds.id
  from_port                    = 3306
  to_port                      = 3306
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "db_init_https" {
  security_group_id = aws_security_group.db_init.id
  description       = "Image pull, CloudWatch Logs and Secrets Manager via NAT"
  cidr_ipv4         = "0.0.0.0/0"
  from_port         = 443
  to_port           = 443
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "db_init_dns_udp" {
  security_group_id = aws_security_group.db_init.id
  description       = "DNS to the VPC resolver"
  cidr_ipv4         = var.vpc_cidr
  from_port         = 53
  to_port           = 53
  ip_protocol       = "udp"
}

resource "aws_vpc_security_group_egress_rule" "db_init_dns_tcp" {
  security_group_id = aws_security_group.db_init.id
  description       = "DNS over TCP to the VPC resolver"
  cidr_ipv4         = var.vpc_cidr
  from_port         = 53
  to_port           = 53
  ip_protocol       = "tcp"
}
