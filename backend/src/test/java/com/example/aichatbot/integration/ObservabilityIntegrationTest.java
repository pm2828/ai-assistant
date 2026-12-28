package com.example.aichatbot.integration;

import com.example.aichatbot.entity.Role;
import com.example.aichatbot.entity.User;
import com.example.aichatbot.observability.RequestLoggingFilter;
import com.example.aichatbot.repository.UserRepository;
import com.example.aichatbot.support.TestInfrastructure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end tests for Phase 13 observability against the real Spring context
 * (MySQL + Redis from Testcontainers, local OpenAI stub):
 *
 * <ul>
 *   <li>Actuator exposure: health/info public; metrics, prometheus and loggers
 *       restricted to ADMIN (401 anonymous, 403 USER, 200 ADMIN).</li>
 *   <li>Business metrics: a chat turn, an idempotent replay, a conflict and
 *       cache hit/miss are visible on {@code /actuator/prometheus}.</li>
 *   <li>Request correlation: {@code X-Request-Id} is echoed or generated and
 *       present even on 401 responses.</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "app.openai.api-key=test-key",
        "app.openai.model=gpt-4o-mini",
        "app.openai.max-retries=0",
        "app.openai.connect-timeout=2s",
        "app.openai.read-timeout=2s",
        "app.rate-limit.send-per-minute=3",
        "app.idempotency.cleanup-cron=-",
        "app.jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
// Spring Boot tests disable non-simple metric exports by default; this test
// needs the Prometheus registry and scrape endpoint to exist in the context.
@AutoConfigureObservability
@Tag("integration")
class ObservabilityIntegrationTest {

    private static final String STUB_SUCCESS_BODY = "{\"id\":\"resp_test\",\"status\":\"completed\","
            + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\","
            + "\"content\":[{\"type\":\"output_text\",\"text\":\"Stub reply\"}]}],"
            + "\"usage\":{\"input_tokens\":7,\"output_tokens\":11,\"total_tokens\":18}}";

    private static final ExecutorService STUB_EXECUTOR = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "openai-observability-stub");
        thread.setDaemon(true);
        return thread;
    });
    private static final HttpServer OPENAI_STUB = startStub();

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/responses", exchange -> {
                exchange.getRequestBody().readAllBytes();
                byte[] response = STUB_SUCCESS_BODY.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(response);
                }
            });
            server.setExecutor(STUB_EXECUTOR);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @DynamicPropertySource
    static void infrastructureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", TestInfrastructure::jdbcUrl);
        registry.add("spring.datasource.username", () -> TestInfrastructure.MYSQL_USERNAME);
        registry.add("spring.datasource.password", () -> TestInfrastructure.MYSQL_PASSWORD);
        registry.add("spring.data.redis.host", TestInfrastructure::redisHost);
        registry.add("spring.data.redis.port", TestInfrastructure::redisPort);
        registry.add("app.openai.base-url",
                () -> "http://127.0.0.1:" + OPENAI_STUB.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void stopStub() {
        OPENAI_STUB.stop(0);
        STUB_EXECUTOR.shutdownNow();
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void resetState() {
        clearDatabaseAndRedis();
    }

    @AfterEach
    void tearDownState() {
        clearDatabaseAndRedis();
    }

    private void clearDatabaseAndRedis() {
        jdbcTemplate.update("delete from idempotency_keys");
        jdbcTemplate.update("delete from messages");
        jdbcTemplate.update("delete from chats");
        jdbcTemplate.update("delete from users");
        Set<String> keys = redis.keys("*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    // ---- actuator exposure and security ----

    @Test
    void actuatorEndpoints_arePublicForHealthAndAdminOnlyForMetrics() throws Exception {
        // Anonymous: health/info public, operational endpoints require authentication.
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/actuator/info"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.app.name").value("ai-chatbot"));
        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/loggers"))
                .andExpect(status().isUnauthorized());

        // Regular user: authenticated but not authorized.
        String userToken = registerAndLogin("alice");
        mockMvc.perform(get("/actuator/metrics").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/metrics/chatbot.messages.sent")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/loggers").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        // Admin: full access to metrics, scrape endpoint and log level inspection.
        String adminToken = loginAsAdmin();
        mockMvc.perform(get("/actuator/metrics").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("chatbot.messages.sent")));
        mockMvc.perform(get("/actuator/metrics/chatbot.messages.sent")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("chatbot.messages.sent"));
        mockMvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("chatbot_ai_calls_total")));
        mockMvc.perform(get("/actuator/loggers/com.example.aichatbot")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configuredLevel").exists());
    }

    // ---- business metrics ----

    @Test
    void chatActivity_isRecordedAsBusinessMetricsAndExposedOnPrometheus() throws Exception {
        String token = registerAndLogin("bob");

        // First list misses the Redis cache, the second hits it.
        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        long chatId = createChat(token, "Metrics chat");
        String sendBody = "{\"content\":\"Hello metrics\"}";
        mockMvc.perform(post("/api/chats/" + chatId + "/messages")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "metrics-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sendBody))
                .andExpect(status().isCreated());
        // Replay: same key + same body returns the stored response.
        mockMvc.perform(post("/api/chats/" + chatId + "/messages")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "metrics-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sendBody))
                .andExpect(status().isCreated());
        // Conflict: same key + different body.
        mockMvc.perform(post("/api/chats/" + chatId + "/messages")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "metrics-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Changed\"}"))
                .andExpect(status().isConflict());

        String adminToken = loginAsAdmin();
        MvcResult scrape = mockMvc.perform(get("/actuator/prometheus")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        String body = scrape.getResponse().getContentAsString();

        assertThat(prometheusValue(body, "chatbot_messages_sent_total")).isGreaterThanOrEqualTo(1.0);
        assertThat(prometheusValue(body, "chatbot_tokens_prompt_total")).isGreaterThanOrEqualTo(7.0);
        assertThat(prometheusValue(body, "chatbot_tokens_completion_total")).isGreaterThanOrEqualTo(11.0);
        assertThat(prometheusValue(body, "chatbot_messages_replayed_total")).isGreaterThanOrEqualTo(1.0);
        assertThat(prometheusValue(body, "chatbot_idempotency_conflicts_total")).isGreaterThanOrEqualTo(1.0);
        assertThat(prometheusValue(body, "chatbot_ai_calls_total{outcome=\"success\"")).isGreaterThanOrEqualTo(1.0);
        assertThat(prometheusValue(body, "chatbot_ai_latency_seconds_count")).isGreaterThanOrEqualTo(1.0);
        assertThat(prometheusValue(body, "chatbot_cache_misses_total")).isGreaterThanOrEqualTo(1.0);
        assertThat(prometheusValue(body, "chatbot_cache_hits_total")).isGreaterThanOrEqualTo(1.0);
        // Outcome series are pre-registered so dashboards see them before the first failure.
        assertThat(body).contains("outcome=\"circuit_open\"");
        assertThat(body).contains("outcome=\"bulkhead_full\"");
        assertThat(body).contains("outcome=\"rate_limited\"");
    }

    // ---- request correlation ----

    @Test
    void requestId_isEchoedOrGeneratedAndPresentOnSecurityErrors() throws Exception {
        String callerId = "itest-request-0001";
        mockMvc.perform(get("/api/health").header(RequestLoggingFilter.REQUEST_ID_HEADER, callerId))
                .andExpect(status().isOk())
                .andExpect(header().string(RequestLoggingFilter.REQUEST_ID_HEADER, callerId));

        MvcResult generated = mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andReturn();
        String generatedId = generated.getResponse().getHeader(RequestLoggingFilter.REQUEST_ID_HEADER);
        assertThat(generatedId).isNotNull();
        assertThat(UUID.fromString(generatedId)).isNotNull();

        // Unsafe client value is replaced, never reflected.
        MvcResult sanitised = mockMvc.perform(get("/api/health")
                        .header(RequestLoggingFilter.REQUEST_ID_HEADER, "bad value!"))
                .andExpect(status().isOk())
                .andReturn();
        String sanitisedId = sanitised.getResponse().getHeader(RequestLoggingFilter.REQUEST_ID_HEADER);
        assertThat(sanitisedId).isNotNull().isNotEqualTo("bad value!");
        assertThat(UUID.fromString(sanitisedId)).isNotNull();

        // The filter runs before Spring Security, so 401 responses also carry an id.
        MvcResult unauthorized = mockMvc.perform(get("/api/chats"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        String errorId = unauthorized.getResponse().getHeader(RequestLoggingFilter.REQUEST_ID_HEADER);
        assertThat(errorId).isNotBlank();
        assertThat(unauthorized.getResponse().getContentAsString()).contains("\"path\":\"/api/chats\"");
    }

    // ---- helpers ----

    private String registerAndLogin(String username) throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"email\":\"" + username
                                + "@example.com\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated());
        return login(username, "password123");
    }

    private String loginAsAdmin() throws Exception {
        userRepository.save(new User("admin", "admin@example.com",
                passwordEncoder.encode("adminpass123"), Role.ADMIN));
        return login("admin", "adminpass123");
    }

    private String login(String usernameOrEmail, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernameOrEmail\":\"" + usernameOrEmail + "\",\"password\":\""
                                + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.get("accessToken").asText();
    }

    private long createChat(String token, String title) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/chats")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    /**
     * Sums every non-comment Prometheus sample line whose name (including the
     * opening tag prefix for labelled series) starts with {@code samplePrefix}.
     */
    private static double prometheusValue(String body, String samplePrefix) {
        return body.lines()
                .filter(line -> !line.startsWith("#") && line.startsWith(samplePrefix))
                .map(line -> line.substring(line.lastIndexOf(' ') + 1))
                .mapToDouble(Double::parseDouble)
                .sum();
    }
}
