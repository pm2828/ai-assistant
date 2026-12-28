# Secrets Manager: OpenAI API key and JWT signing secret are created by
# Terraform as empty containers + initial values, then injected into the task
# by ECS (`secrets` in ecs.tf). They never appear in the task definition env
# or in the Docker image.
#
# JWT_SECRET is generated (64 random characters). OPENAI_API_KEY is created
# with the placeholder REPLACE_ME and MUST be replaced before sending messages:
#
#   aws secretsmanager put-secret-value \
#     --secret-id "$(terraform output -raw openai_secret_arn)" \
#     --secret-string "<your-real-openai-key>"
#
# The RDS master password lives in a separate RDS-managed secret (database.tf),
# so no DB password is handled here at all.

resource "random_password" "jwt_secret" {
  length  = 64
  special = false
}

resource "aws_secretsmanager_secret" "openai_api_key" {
  name                    = "${local.name_prefix}/openai-api-key"
  description             = "OpenAI API key for the AI Chatbot backend"
  recovery_window_in_days = var.secret_recovery_window_days
}

resource "aws_secretsmanager_secret_version" "openai_api_key" {
  secret_id     = aws_secretsmanager_secret.openai_api_key.id
  secret_string = "REPLACE_ME"

  # Operators rotate the key with `aws secretsmanager put-secret-value`;
  # terraform apply must not overwrite that value with the placeholder again.
  lifecycle {
    ignore_changes = [secret_string]
  }
}

resource "aws_secretsmanager_secret" "jwt_secret" {
  name                    = "${local.name_prefix}/jwt-secret"
  description             = "HS256 JWT signing secret (Base64/UTF-8, >= 32 bytes)"
  recovery_window_in_days = var.secret_recovery_window_days
}

resource "aws_secretsmanager_secret_version" "jwt_secret" {
  secret_id     = aws_secretsmanager_secret.jwt_secret.id
  secret_string = random_password.jwt_secret.result
}

# Protects the ALB origin: CloudFront sends this header on every origin
# request, and the ALB listener only forwards requests that carry it. Without
# the header the listener answers 403, so hitting the ALB DNS name directly
# never reaches the backend even from inside the VPC.
resource "random_password" "origin_verify" {
  length  = 32
  special = false
}
