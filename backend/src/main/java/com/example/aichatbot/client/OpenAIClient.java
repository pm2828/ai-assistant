package com.example.aichatbot.client;

import com.example.aichatbot.config.OpenAIConfig;
import com.example.aichatbot.exception.AiProviderException;
import com.example.aichatbot.exception.RetryableAiProviderException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * HTTP client for the OpenAI Responses API ({@code POST {baseUrl}/responses}).
 *
 * <p>This is the only class that knows the provider's wire format. It maps the
 * provider response into {@link AiCompletion}, enforces connect/read timeouts and
 * performs exactly ONE attempt per call. Transient failures (HTTP 429, 5xx,
 * timeouts, connection errors) are raised as {@link RetryableAiProviderException}
 * so the Resilience4j gateway in {@code ResilientAiClient} can retry them with
 * backoff and count them against the circuit breaker. Non-retryable errors fail
 * immediately as {@link AiProviderException}; the API key is only ever sent in
 * the {@code Authorization} header and is never logged.
 */
@Component
public class OpenAIClient implements AiClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAIClient.class);

    private static final String RESPONSES_PATH = "/responses";
    private static final long MAX_RETRY_AFTER_MS = 5_000L;

    private final OpenAIConfig config;
    private final RestClient restClient;

    public OpenAIClient(OpenAIConfig config, RestClient.Builder restClientBuilder) {
        this.config = config;
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(config.readTimeout());
        this.restClient = restClientBuilder.clone()
                .baseUrl(config.baseUrl())
                .requestFactory(requestFactory)
                .build();
        if (!config.isConfigured()) {
            log.warn("OPENAI_API_KEY is not set - AI replies will fail with 503 until it is configured");
        }
    }

    @Override
    public AiCompletion createReply(List<AiMessage> conversation) {
        if (!config.isConfigured()) {
            throw new AiProviderException(HttpStatus.SERVICE_UNAVAILABLE,
                    "AI provider is not configured. Set OPENAI_API_KEY.");
        }
        ResponsesRequest payload = new ResponsesRequest(
                config.model(),
                config.systemPrompt(),
                conversation.stream().map(m -> new InputMessage(m.role(), m.content())).toList(),
                false);

        try {
            ResponsesResponse response = restClient.post()
                    .uri(RESPONSES_PATH)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + config.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(ResponsesResponse.class);
            return toCompletion(response);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            log.warn("OpenAI Responses API returned HTTP {}", status);
            if (status == 429 || status >= 500) {
                throw new RetryableAiProviderException(mapExhaustedStatus(status),
                        "AI provider is temporarily unavailable (HTTP " + status + ")",
                        retryAfterMillis(ex));
            }
            throw new AiProviderException(HttpStatus.BAD_GATEWAY,
                    "AI provider rejected the request (HTTP " + status + ")");
        } catch (ResourceAccessException ex) {
            boolean timedOut = isTimeout(ex);
            log.warn("OpenAI Responses API I/O error: {}", ex.getMessage());
            throw new RetryableAiProviderException(
                    timedOut ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY,
                    timedOut ? "AI provider timed out" : "Could not reach AI provider",
                    -1);
        } catch (RestClientException ex) {
            log.warn("OpenAI Responses API returned an unusable response: {}", ex.getMessage());
            throw new AiProviderException(HttpStatus.BAD_GATEWAY, "AI provider returned an unexpected response");
        }
    }

    private static AiCompletion toCompletion(ResponsesResponse response) {
        if (response == null || response.output() == null) {
            throw new AiProviderException(HttpStatus.BAD_GATEWAY, "AI provider returned an empty response");
        }
        StringBuilder text = new StringBuilder();
        for (OutputItem item : response.output()) {
            if (!"message".equals(item.type()) || item.content() == null) {
                continue;
            }
            for (ContentPart part : item.content()) {
                if ("output_text".equals(part.type()) && part.text() != null) {
                    text.append(part.text());
                }
            }
        }
        if (text.toString().isBlank()) {
            throw new AiProviderException(HttpStatus.BAD_GATEWAY, "AI provider returned no assistant message");
        }
        Usage usage = response.usage();
        return new AiCompletion(
                text.toString(),
                usage != null ? usage.inputTokens() : null,
                usage != null ? usage.completionTokens() : null,
                usage != null ? usage.totalTokens() : null);
    }

    /** {@code Retry-After} delta-seconds header, capped so a client never waits too long. */
    private static long retryAfterMillis(RestClientResponseException ex) {
        if (ex == null || ex.getResponseHeaders() == null) {
            return -1;
        }
        String value = ex.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null || value.isBlank()) {
            return -1;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            if (seconds < 0) {
                return -1;
            }
            return Math.min(MAX_RETRY_AFTER_MS, TimeUnit.SECONDS.toMillis(seconds));
        } catch (NumberFormatException ignored) {
            return -1; // HTTP-date form: fall back to exponential backoff
        }
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                return true;
            }
            String message = cause.getMessage();
            if (message != null && message.toLowerCase().contains("timed out")) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    private static HttpStatus mapExhaustedStatus(int upstreamStatus) {
        return switch (upstreamStatus) {
            case 429 -> HttpStatus.SERVICE_UNAVAILABLE;
            case 504 -> HttpStatus.GATEWAY_TIMEOUT;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    // ---- OpenAI Responses API wire format (internal to this client) ----

    record ResponsesRequest(String model, String instructions, List<InputMessage> input, boolean store) {
    }

    record InputMessage(String role, String content) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResponsesResponse(String id, String status, List<OutputItem> output, Usage usage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OutputItem(String type, String role, List<ContentPart> content) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ContentPart(String type, String text) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Usage(
            @JsonProperty("input_tokens") Integer inputTokens,
            @JsonProperty("output_tokens") Integer completionTokens,
            @JsonProperty("total_tokens") Integer totalTokens
    ) {
    }
}
