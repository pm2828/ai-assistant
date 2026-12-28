/**
 * Client layer: outbound integrations with external systems.
 *
 * <p>{@code OpenAIClient} (Phase 5) is the only class that knows the OpenAI
 * HTTP contract. The rest of the application talks to the AI provider through
 * an interface, so additional providers can be added with the Strategy pattern.
 */
package com.example.aichatbot.client;
