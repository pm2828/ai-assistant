package com.example.aichatbot.client;

import com.example.aichatbot.config.OpenAIConfig;
import com.example.aichatbot.exception.AiProviderException;
import com.example.aichatbot.exception.RetryableAiProviderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the OpenAI Responses API wire boundary. A real JDK
 * {@link HttpServer} on an ephemeral port acts as the provider, so the tests
 * exercise the actual HTTP client, timeouts and status/error mapping without
 * touching the real OpenAI API.
 */
class OpenAIClientTest {

    private static final String SUCCESS_BODY = """
            {
              "id": "resp_1",
              "status": "completed",
              "output": [
                {"type": "reasoning", "summary": []},
                {"type": "message", "role": "assistant", "content": [
                  {"type": "output_text", "text": "Hello "},
                  {"type": "output_text", "text": "world"}
                ]}
              ],
              "usage": {"input_tokens": 7, "output_tokens": 11, "total_tokens": 18}
            }
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<StubResponse> nextResponse = new AtomicReference<>();
    private final AtomicReference<CapturedRequest> lastRequest = new AtomicReference<>();
    private final AtomicInteger requestCount = new AtomicInteger();

    private HttpServer server;
    private ExecutorService serverExecutor;
    private int port;

    @BeforeEach
    void startStubServer() throws IOException {
        nextResponse.set(StubResponse.json(200, SUCCESS_BODY));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/v1/responses", exchange -> {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastRequest.set(new CapturedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    body));
            StubResponse stub = nextResponse.get();
            if (stub.delayMillis() > 0) {
                try {
                    Thread.sleep(stub.delayMillis());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    exchange.close();
                    return;
                }
            }
            stub.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = stub.body().getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(stub.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            } catch (IOException ignored) {
                // The client disconnected (for example after its read timeout).
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stopStubServer() {
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsResponsesRequestWithBearerTokenAndParsesReply() throws Exception {
        OpenAIClient client = client();

        AiCompletion completion = client.createReply(List.of(
                new AiMessage("user", "Hi"),
                new AiMessage("assistant", "Previous")));

        assertThat(completion).isEqualTo(new AiCompletion("Hello world", 7, 11, 18));

        CapturedRequest request = lastRequest.get();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/responses");
        assertThat(request.query()).isNull();
        assertThat(request.authorization()).isEqualTo("Bearer test-key");
        assertThat(request.contentType()).startsWith("application/json");

        JsonNode payload = objectMapper.readTree(request.body());
        assertThat(payload.at("/model").asText()).isEqualTo("gpt-4o-mini");
        assertThat(payload.at("/instructions").asText()).isEqualTo("Be nice.");
        assertThat(payload.at("/store").asBoolean()).isFalse();
        assertThat(payload.at("/input")).hasSize(2);
        assertThat(payload.at("/input/0/role").asText()).isEqualTo("user");
        assertThat(payload.at("/input/0/content").asText()).isEqualTo("Hi");
        assertThat(payload.at("/input/1/role").asText()).isEqualTo("assistant");
        assertThat(payload.at("/input/1/content").asText()).isEqualTo("Previous");
    }

    @Test
    void parsesReplyWithoutUsageAsNullTokens() {
        nextResponse.set(StubResponse.json(200, """
                {"id":"resp_2","output":[{"type":"message","role":"assistant","content":[
                  {"type":"output_text","text":"Hi"}
                ]}]}
                """));

        AiCompletion completion = client().createReply(List.of(new AiMessage("user", "Hi")));

        assertThat(completion).isEqualTo(new AiCompletion("Hi", null, null, null));
    }

    @Test
    void maps429ToRetryableServiceUnavailableWithRetryAfterHint() {
        nextResponse.set(StubResponse.json(429, "{}", Map.of("Retry-After", "2")));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(ex.getMessage()).isEqualTo("AI provider is temporarily unavailable (HTTP 429)");
                    assertThat(ex.getRetryAfterMillis()).isEqualTo(2000L);
                });
        assertThat(requestCount.get()).isEqualTo(1);
    }

    @Test
    void capsRetryAfterHeaderAtFiveSeconds() {
        nextResponse.set(StubResponse.json(429, "{}", Map.of("Retry-After", "120")));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex ->
                        assertThat(ex.getRetryAfterMillis()).isEqualTo(5000L));
    }

    @Test
    void ignoresUnparseableRetryAfterHeader() {
        nextResponse.set(StubResponse.json(503, "{}", Map.of("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT")));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getRetryAfterMillis()).isEqualTo(-1L);
                });
    }

    @Test
    void maps500ToRetryableBadGateway() {
        nextResponse.set(StubResponse.json(500, "{}"));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider is temporarily unavailable (HTTP 500)");
                });
    }

    @Test
    void maps504ToRetryableGatewayTimeout() {
        nextResponse.set(StubResponse.json(504, "{}"));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                    assertThat(ex.getMessage()).isEqualTo("AI provider is temporarily unavailable (HTTP 504)");
                });
    }

    @Test
    void mapsOther4xxToNonRetryableBadGateway() {
        nextResponse.set(StubResponse.json(401, "{}"));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex).isNotInstanceOf(RetryableAiProviderException.class);
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider rejected the request (HTTP 401)");
                });
    }

    @Test
    void mapsMalformedJsonToNonRetryableBadGateway() {
        nextResponse.set(StubResponse.json(200, "not-json"));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex).isNotInstanceOf(RetryableAiProviderException.class);
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider returned an unexpected response");
                });
    }

    @Test
    void mapsResponseWithoutOutputToBadGateway() {
        nextResponse.set(StubResponse.json(200, "{\"id\":\"resp_3\",\"status\":\"completed\"}"));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider returned an empty response");
                });
    }

    @Test
    void mapsResponseWithoutAssistantTextToBadGateway() {
        nextResponse.set(StubResponse.json(200, """
                {"id":"resp_4","output":[{"type":"message","role":"assistant","content":[
                  {"type":"refusal","text":"no"}
                ]}]}
                """));

        assertThatThrownBy(() -> client().createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider returned no assistant message");
                });
    }

    @Test
    void blankApiKeyFailsFastWithoutNetworkCall() {
        OpenAIClient unconfigured = client(config("  ", Duration.ofSeconds(1), baseUrl()));

        assertThatThrownBy(() -> unconfigured.createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(ex.getMessage()).isEqualTo("AI provider is not configured. Set OPENAI_API_KEY.");
                });
        assertThat(requestCount.get()).isZero();
    }

    @Test
    void mapsReadTimeoutToRetryableGatewayTimeout() {
        nextResponse.set(StubResponse.delayed(800, SUCCESS_BODY));
        OpenAIClient client = client(config("test-key", Duration.ofMillis(200), baseUrl()));

        assertThatThrownBy(() -> client.createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                    assertThat(ex.getMessage()).isEqualTo("AI provider timed out");
                    assertThat(ex.getRetryAfterMillis()).isEqualTo(-1L);
                });
    }

    @Test
    void mapsUnreachableProviderToRetryableBadGateway() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        OpenAIClient client = client(config("test-key", Duration.ofMillis(500),
                "http://127.0.0.1:" + closedPort + "/v1"));

        assertThatThrownBy(() -> client.createReply(List.of(new AiMessage("user", "Hi"))))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("Could not reach AI provider");
                    assertThat(ex.getRetryAfterMillis()).isEqualTo(-1L);
                });
        assertThat(requestCount.get()).isZero();
    }

    // ---- helpers ----

    private OpenAIClient client() {
        return client(config("test-key", Duration.ofSeconds(2), baseUrl()));
    }

    private OpenAIClient client(OpenAIConfig config) {
        return new OpenAIClient(config, RestClient.builder());
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port + "/v1";
    }

    private static OpenAIConfig config(String apiKey, Duration readTimeout, String baseUrl) {
        return new OpenAIConfig(apiKey, "gpt-4o-mini", baseUrl,
                Duration.ofMillis(500), readTimeout, 0, "Be nice.", 20);
    }

    private record StubResponse(int status, String body, Map<String, String> headers, long delayMillis) {

        static StubResponse json(int status, String body) {
            return new StubResponse(status, body, Map.of(), 0);
        }

        static StubResponse json(int status, String body, Map<String, String> headers) {
            return new StubResponse(status, body, headers, 0);
        }

        static StubResponse delayed(long delayMillis, String body) {
            return new StubResponse(200, body, Map.of(), delayMillis);
        }
    }

    private record CapturedRequest(String method,
                                   String path,
                                   String query,
                                   String authorization,
                                   String contentType,
                                   String body) {
    }
}
