/**
 * Cross-cutting observability: application metrics (Micrometer) and request
 * logging with a per-request correlation id.
 *
 * <p>Metrics are recorded through {@link com.example.aichatbot.observability.ChatbotMetrics}
 * (business counters/timers) and exported to Prometheus
 * ({@code /actuator/prometheus}) and, when enabled, CloudWatch
 * ({@code app.monitoring.cloudwatch.enabled}). Request logging lives in
 * {@link com.example.aichatbot.observability.RequestLoggingFilter}.
 */
package com.example.aichatbot.observability;
