# Optional single-node ElastiCache Redis (cache.t4g.micro) in the isolated
# database subnets. It backs the chat-list cache and the per-user send rate
# limit (Phase 6). Disable with enable_elasticache=false to save ~$12/month:
# the backend degrades gracefully (fail-open) and the Redis health indicator is
# turned off so the ALB readiness check still passes. See locals.tf.

resource "aws_elasticache_subnet_group" "redis" {
  count      = var.enable_elasticache ? 1 : 0
  name       = "${local.name_prefix}-redis"
  subnet_ids = local.private_db_subnet_ids
}

resource "aws_elasticache_replication_group" "redis" {
  count = var.enable_elasticache ? 1 : 0

  replication_group_id = "${local.name_prefix}-redis"
  description          = "Chat-list cache and per-user send rate limit"

  engine         = "redis"
  engine_version = "7.1"
  node_type      = var.redis_node_type
  port           = 6379

  num_cache_clusters         = 1
  automatic_failover_enabled = false
  multi_az_enabled           = false

  at_rest_encryption_enabled = true
  # In-transit TLS would require a truststore bundle in the backend
  # (SPRING_DATA_REDIS_SSL_ENABLED + ElastiCache CA); left off for the demo.
  # The group only accepts traffic from the backend security group.
  transit_encryption_enabled = false

  subnet_group_name  = aws_elasticache_subnet_group.redis[0].name
  security_group_ids = [aws_security_group.redis[0].id]

  snapshot_retention_limit = 1
  snapshot_window          = "02:00-03:00"
  maintenance_window       = "sun:05:00-sun:06:00"

  tags = { Name = "${local.name_prefix}-redis" }
}
