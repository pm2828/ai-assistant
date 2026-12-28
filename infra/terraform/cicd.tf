# GitHub Actions OIDC integration (Phase 11).
#
# The CD workflow never stores long-lived AWS access keys. GitHub issues a
# short-lived OIDC token to the job (permissions: id-token: write) and the job
# exchanges it for temporary AWS credentials with sts:AssumeRoleWithWebIdentity.
#
# Two things make that safe:
#   1. The trust policy only allows the configured repository + branch
#      (default: pm2828/ai-assistant @ main) to assume the role.
#   2. The role policy is least privilege: push to this ECR repository, update
#      this ECS service, sync this frontend bucket and invalidate this
#      CloudFront distribution - nothing else.

data "aws_partition" "current" {}

locals {
  github_oidc_sub          = "repo:${var.github_repository}:ref:refs/heads/${var.github_branch}"
  ecs_service_arn_full     = "arn:${data.aws_partition.current.partition}:ecs:${var.aws_region}:${local.account_id}:service/${aws_ecs_cluster.this.name}/${aws_ecs_service.backend.name}"
  github_actions_role_name = "${local.name_prefix}-github-deploy"
}

resource "aws_iam_openid_connect_provider" "github" {
  count = var.enable_github_oidc ? 1 : 0

  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]
  # AWS trusts GitHub as an OIDC issuer and does not validate these thumbprints
  # for GitHub; the list is kept for compatibility (and can be overridden).
  thumbprint_list = var.github_oidc_thumbprints

  tags = { Name = "${local.name_prefix}-github-oidc" }
}

data "aws_iam_policy_document" "github_actions_assume" {
  count = var.enable_github_oidc ? 1 : 0

  statement {
    sid     = "GitHubActionsOidc"
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github[0].arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    # Only workflows running on the configured branch of this repository.
    condition {
      test     = "StringLike"
      variable = "token.actions.githubusercontent.com:sub"
      values   = [local.github_oidc_sub]
    }
  }
}

resource "aws_iam_role" "github_actions_deploy" {
  count = var.enable_github_oidc ? 1 : 0

  name                 = local.github_actions_role_name
  description          = "Least-privilege role assumed by the GitHub Actions CD workflow via OIDC"
  assume_role_policy   = data.aws_iam_policy_document.github_actions_assume[0].json
  max_session_duration = 3600
  tags                 = { Name = local.github_actions_role_name }
}

data "aws_iam_policy_document" "github_actions_deploy" {
  count = var.enable_github_oidc ? 1 : 0

  statement {
    sid       = "EcrLogin"
    effect    = "Allow"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid    = "EcrPushBackendImage"
    effect = "Allow"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:BatchGetImage",
      "ecr:CompleteLayerUpload",
      "ecr:DescribeImages",
      "ecr:DescribeRepositories",
      "ecr:GetDownloadUrlForLayer",
      "ecr:InitiateLayerUpload",
      "ecr:ListImages",
      "ecr:PutImage",
      "ecr:UploadLayerPart",
    ]
    resources = [aws_ecr_repository.backend.arn]
  }

  # Read-only ECS describes/lists do not support resource-level permissions.
  statement {
    sid    = "EcsReadForDeploy"
    effect = "Allow"
    actions = [
      "ecs:DescribeClusters",
      "ecs:DescribeServices",
      "ecs:DescribeTaskDefinition",
      "ecs:DescribeTasks",
      "ecs:ListTasks",
    ]
    resources = ["*"]
  }

  statement {
    sid       = "EcsUpdateBackendService"
    effect    = "Allow"
    actions   = ["ecs:UpdateService"]
    resources = [local.ecs_service_arn_full]
  }

  statement {
    sid       = "FrontendBucketList"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.frontend.arn]
  }

  statement {
    sid       = "FrontendBucketObjects"
    effect    = "Allow"
    actions   = ["s3:DeleteObject", "s3:GetObject", "s3:PutObject"]
    resources = ["${aws_s3_bucket.frontend.arn}/*"]
  }

  statement {
    sid       = "CloudFrontInvalidation"
    effect    = "Allow"
    actions   = ["cloudfront:CreateInvalidation", "cloudfront:GetInvalidation"]
    resources = [aws_cloudfront_distribution.this.arn]
  }
}

resource "aws_iam_role_policy" "github_actions_deploy" {
  count = var.enable_github_oidc ? 1 : 0

  name   = "${local.name_prefix}-github-deploy"
  role   = aws_iam_role.github_actions_deploy[0].id
  policy = data.aws_iam_policy_document.github_actions_deploy[0].json
}
