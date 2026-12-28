# CloudFront in front of everything (single origin for the browser):
#
#   https://<cloudfront-domain>/          -> S3 (OAC, static React bundle)
#   https://<cloudfront-domain>/assets/*  -> S3 (hashed files, cached 1 year)
#   https://<cloudfront-domain>/api/*     -> ALB -> ECS backend (no caching)
#
# - A viewer-request CloudFront Function rewrites extensionless SPA routes
#   (/chats/42, /login, /) to /index.html, so S3 stays private and the API
#   keeps returning its real 403/404/500 responses (custom_error_response
#   would rewrite every 403 from every origin, including /api/*).
# - /api/* uses Managed-CachingDisabled + Managed-AllViewerExceptHostHeader:
#   Authorization, Origin, Idempotency-Key and JSON bodies reach the backend,
#   while Host is set to the origin (ALB DNS name or api_domain).
# - The ALB origin receives the X-Origin-Verify header; the ALB listener
#   rejects anything else with 403.

resource "aws_cloudfront_origin_access_control" "frontend" {
  name                              = "${local.name_prefix}-frontend-oac"
  description                       = "OAC for the private frontend S3 bucket"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

resource "aws_cloudfront_function" "spa_rewrite" {
  name    = "${local.name_prefix}-spa-rewrite"
  runtime = "cloudfront-js-2.0"
  comment = "Rewrite extensionless SPA routes to /index.html"
  publish = true
  code    = <<-EOT
    function handler(event) {
      var request = event.request;
      var uri = request.uri;
      if (uri.endsWith('/')) {
        request.uri = uri + 'index.html';
      } else if (!uri.includes('.')) {
        request.uri = '/index.html';
      }
      return request;
    }
  EOT
}

resource "aws_cloudfront_distribution" "this" {
  enabled             = true
  is_ipv6_enabled     = true
  default_root_object = "index.html"
  comment             = "${local.name_prefix} frontend + API"
  price_class         = var.cloudfront_price_class
  aliases             = local.ui_custom_domain ? [var.app_domain] : []

  # ---- Origins ----
  origin {
    domain_name              = aws_s3_bucket.frontend.bucket_regional_domain_name
    origin_id                = "s3-frontend"
    origin_access_control_id = aws_cloudfront_origin_access_control.frontend.id
  }

  origin {
    domain_name = local.api_origin_domain
    origin_id   = "alb-api"
    custom_origin_config {
      http_port                = 80
      https_port               = 443
      origin_protocol_policy   = local.api_origin_protocol
      origin_ssl_protocols     = ["TLSv1.2"]
      origin_read_timeout      = 60 # matches the SPA's 60 s axios timeout
      origin_keepalive_timeout = 5
    }
    custom_header {
      name  = "X-Origin-Verify"
      value = random_password.origin_verify.result
    }
  }

  # ---- Default behavior: static SPA ----
  default_cache_behavior {
    target_origin_id           = "s3-frontend"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD", "OPTIONS"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = "658327ea-f89d-4fab-a63d-7e88639e58f6" # Managed-CachingOptimized
    response_headers_policy_id = "67f7725c-6f97-4210-82d7-5512b31e9d03" # Managed-SecurityHeadersPolicy

    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.spa_rewrite.arn
    }
  }

  # ---- /api/* behavior: forward to the ALB, never cache ----
  ordered_cache_behavior {
    path_pattern             = "/api/*"
    target_origin_id         = "alb-api"
    viewer_protocol_policy   = "redirect-to-https"
    allowed_methods          = ["DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT"]
    cached_methods           = ["GET", "HEAD"]
    compress                 = true
    cache_policy_id          = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" # Managed-CachingDisabled
    origin_request_policy_id = "b689b0a8-53d0-40ab-baf2-68738e2966ac" # Managed-AllViewerExceptHostHeader
  }

  viewer_certificate {
    cloudfront_default_certificate = local.ui_custom_domain ? null : true
    acm_certificate_arn            = local.ui_custom_domain ? var.acm_certificate_arn : null
    ssl_support_method             = local.ui_custom_domain ? "sni-only" : null
    minimum_protocol_version       = local.ui_custom_domain ? "TLSv1.2_2021" : "TLSv1"
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  tags = { Name = "${local.name_prefix}-cloudfront" }
}

# ---- Optional Route 53 alias records (only when app_domain/api_domain are set) ----

resource "aws_route53_record" "app" {
  count   = var.route53_zone_id != "" && local.ui_custom_domain ? 1 : 0
  zone_id = var.route53_zone_id
  name    = var.app_domain
  type    = "A"
  alias {
    name                   = aws_cloudfront_distribution.this.domain_name
    zone_id                = aws_cloudfront_distribution.this.hosted_zone_id
    evaluate_target_health = false
  }
}

resource "aws_route53_record" "api" {
  count   = var.route53_zone_id != "" && local.api_uses_https ? 1 : 0
  zone_id = var.route53_zone_id
  name    = var.api_domain
  type    = "A"
  alias {
    name                   = aws_lb.this.dns_name
    zone_id                = aws_lb.this.zone_id
    evaluate_target_health = true
  }
}
