/**
 * Usage analytics: fire-and-forget publishing of per-reply token usage.
 *
 * <p>Events are written to the application log by default or published to an
 * SQS queue when {@code USAGE_ANALYTICS_SQS_ENABLED=true}. Publishing always
 * happens on the {@code analyticsExecutor} pool so a slow broker never affects
 * the chat request that produced the event.
 */
package com.example.aichatbot.analytics;
