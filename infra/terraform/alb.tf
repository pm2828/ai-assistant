# Public Application Load Balancer in the two public subnets.
#
# - Security group accepts traffic only from the CloudFront origin-facing
#   prefix list (security.tf).
# - The default listener action is a fixed 403; only requests carrying the
#   CloudFront-injected X-Origin-Verify header are forwarded to the backend
#   target group, so the ALB cannot be called directly even by CloudFront IPs.
# - Header-based listener on HTTP:80 (demo) or HTTPS:443 + HTTP->HTTPS
#   redirect when api_domain + acm_certificate_arn are provided. One ACM cert in
#   us-east-1 covers both the CloudFront alias and the API origin.
# - Target group health check is GET /actuator/health (readiness: MySQL +
#   Redis when enabled). /api/health stays the container liveness probe.
# - idle_timeout 65s > CloudFront origin_read_timeout 60s > SPA axios timeout 60s.

resource "aws_lb" "this" {
  name                       = substr("${local.name_prefix}-alb", 0, 32)
  internal                   = false
  load_balancer_type         = "application"
  security_groups            = [aws_security_group.alb.id]
  subnets                    = local.public_subnet_ids
  idle_timeout               = 65
  drop_invalid_header_fields = true
  enable_http2               = true
  enable_deletion_protection = var.enable_deletion_protection

  access_logs {
    bucket  = aws_s3_bucket.logs.id
    prefix  = "alb"
    enabled = true
  }

  tags = { Name = "${local.name_prefix}-alb" }
}

resource "aws_lb_target_group" "backend" {
  name                 = substr("${local.name_prefix}-backend-tg", 0, 32)
  port                 = 8080
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = aws_vpc.this.id
  deregistration_delay = 30

  health_check {
    enabled             = true
    path                = "/actuator/health"
    port                = "traffic-port"
    protocol            = "HTTP"
    matcher             = "200"
    interval            = 15
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = { Name = "${local.name_prefix}-backend-tg" }
}

# HTTPS listener when a custom API domain + certificate are configured.
resource "aws_lb_listener" "https" {
  count             = local.api_uses_https ? 1 : 0
  load_balancer_arn = aws_lb.this.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"

  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      message_body = "Forbidden"
      status_code  = "403"
    }
  }
}

# HTTP listener used in demo mode (CloudFront -> ALB over HTTP inside AWS).
resource "aws_lb_listener" "http" {
  count             = local.api_uses_https ? 0 : 1
  load_balancer_arn = aws_lb.this.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      message_body = "Forbidden"
      status_code  = "403"
    }
  }
}

# With HTTPS enabled, plain HTTP is redirected to HTTPS.
resource "aws_lb_listener" "http_redirect" {
  count             = local.api_uses_https ? 1 : 0
  load_balancer_arn = aws_lb.this.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type = "redirect"
    redirect {
      port        = "443"
      protocol    = "HTTPS"
      status_code = "HTTP_301"
    }
  }
}

resource "aws_lb_listener_rule" "api" {
  listener_arn = local.api_listener_arn
  priority     = 10

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.backend.arn
  }

  condition {
    http_header {
      http_header_name = "X-Origin-Verify"
      values           = [random_password.origin_verify.result]
    }
  }
}
