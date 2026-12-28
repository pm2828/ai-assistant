package com.example.aichatbot.integration;

import com.example.aichatbot.service.IdempotencyCleanupJob;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end tests against the real Spring context: MySQL 8.4 + Redis 7 from
 * Testcontainers and a local JDK {@link HttpServer} that stands in for the
 * OpenAI Responses API. Covers the whole chat lifecycle (JWT auth, chat
 * CRUD, Redis cache invalidation, idempotent sends, provider failures,
 * per-user rate limiting, cleanup job and ownership isolation).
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
@Tag("integration")
class ChatFlowIntegrationTest {

    private static final String STUB_SUCCESS_BODY = "{\"id\":\"resp_test\",\"status\":\"completed\","
            + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\","
            + "\"content\":[{\"type\":\"output_text\",\"text\":\"Stub reply\"}]}],"
            + "\"usage\":{\"input_tokens\":7,\"output_tokens\":11,\"total_tokens\":18}}";

    private static final AtomicInteger STUB_CALLS = new AtomicInteger();
    private static final AtomicInteger FAIL_REMAINING = new AtomicInteger();
    private static final List<String> STUB_REQUEST_BODIES = Collections.synchronizedList(new ArrayList<>());
    private static final ExecutorService STUB_EXECUTOR = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "openai-stub");
        thread.setDaemon(true);
        return thread;
    });
    private static final HttpServer OPENAI_STUB = startStub();

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/responses", exchange -> {
                String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                STUB_CALLS.incrementAndGet();
                STUB_REQUEST_BODIES.add(requestBody);
                boolean fail = FAIL_REMAINING.getAndUpdate(remaining -> remaining > 0 ? remaining - 1 : 0) > 0;
                int status = fail ? 500 : 200;
                byte[] response = (fail ? "{\"error\":{\"message\":\"upstream exploded\"}}" : STUB_SUCCESS_BODY)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);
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
    private StringRedisTemplate redis;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private IdempotencyCleanupJob cleanupJob;

    @BeforeEach
    void resetState() {
        STUB_CALLS.set(0);
        FAIL_REMAINING.set(0);
        STUB_REQUEST_BODIES.clear();
        clearDatabaseAndRedis();
    }

    /** Leaves the shared MySQL/Redis containers clean for any test class that runs next. */
    @AfterEach
    void tearDownState() {
        clearDatabaseAndRedis();
    }

    private void clearDatabaseAndRedis() {
        jdbcTemplate.update("delete from idempotency_keys");
        jdbcTemplate.update("delete from messages");
        jdbcTemplate.update("delete from chats");
        jdbcTemplate.update("delete from users");
        deleteRedisKeys("chat:list:*");
        deleteRedisKeys("ratelimit:*");
    }

    // ---- full lifecycle ----

    @Test
    void fullChatLifecycle_cachesEvictsReplaysAndCascades() throws Exception {
        // Register (response never exposes the password) and log in.
        MvcResult register = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"email\":\"alice@example.com\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value("alice"))
                .andExpect(jsonPath("$.email").value("alice@example.com"))
                .andExpect(jsonPath("$.role").value("USER"))
                .andReturn();
        String registerBody = register.getResponse().getContentAsString();
        assertThat(registerBody).doesNotContain("password").doesNotContain("passwordHash");
        long aliceId = objectMapper.readTree(registerBody).get("id").asLong();

        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernameOrEmail\":\"alice\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.user.id").value(aliceId))
                .andExpect(jsonPath("$.user.username").value("alice"))
                .andReturn();
        AuthSession alice = new AuthSession(
                objectMapper.readTree(login.getResponse().getContentAsString()).get("accessToken").asText(),
                aliceId);
        String cacheKey = "chat:list:" + aliceId;

        // Empty chat list is served from MySQL and cached in Redis.
        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
        assertThat(redis.hasKey(cacheKey)).isTrue();

        // Creating a chat evicts the cached list after commit.
        long chatId = createChat(alice, "Trip planning");
        assertThat(redis.hasKey(cacheKey)).isFalse();

        // First message with an Idempotency-Key calls the provider once and stores token usage.
        MvcResult firstSend = send(alice, chatId, "Hello", "idem-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.chatId").value(chatId))
                .andExpect(jsonPath("$.userMessage.role").value("USER"))
                .andExpect(jsonPath("$.userMessage.content").value("Hello"))
                .andExpect(jsonPath("$.userMessage.totalTokens").doesNotExist())
                .andExpect(jsonPath("$.assistantMessage.role").value("ASSISTANT"))
                .andExpect(jsonPath("$.assistantMessage.content").value("Stub reply"))
                .andExpect(jsonPath("$.assistantMessage.promptTokens").value(7))
                .andExpect(jsonPath("$.assistantMessage.completionTokens").value(11))
                .andExpect(jsonPath("$.assistantMessage.totalTokens").value(18))
                .andReturn();
        JsonNode firstResponse = objectMapper.readTree(firstSend.getResponse().getContentAsString());
        long userMessageId = firstResponse.get("userMessage").get("id").asLong();
        long assistantMessageId = firstResponse.get("assistantMessage").get("id").asLong();
        assertThat(STUB_CALLS.get()).isEqualTo(1);
        assertThat(redis.hasKey(cacheKey)).isFalse();

        // The provider received the configured model, system prompt and the single user message.
        JsonNode firstRequest = objectMapper.readTree(STUB_REQUEST_BODIES.get(0));
        assertThat(firstRequest.get("model").asText()).isEqualTo("gpt-4o-mini");
        assertThat(firstRequest.get("instructions").asText()).isEqualTo("You are a helpful assistant.");
        assertThat(firstRequest.get("store").asBoolean()).isFalse();
        assertThat(firstRequest.get("input").size()).isEqualTo(1);
        assertThat(firstRequest.get("input").get(0).get("role").asText()).isEqualTo("user");
        assertThat(firstRequest.get("input").get(0).get("content").asText()).isEqualTo("Hello");

        // The idempotency row stores the SHA-256 of chatId + '\n' + content.
        String storedHash = jdbcTemplate.queryForObject(
                "select request_hash from idempotency_keys where idempotency_key = ?", String.class, "idem-1");
        assertThat(storedHash).isEqualTo(sha256(chatId + "\nHello"));

        // Replaying the same key and body returns the stored response without calling the provider.
        send(alice, chatId, "Hello", "idem-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userMessage.id").value(userMessageId))
                .andExpect(jsonPath("$.assistantMessage.id").value(assistantMessageId));
        assertThat(STUB_CALLS.get()).isEqualTo(1);

        // Reusing the key with a different body is rejected with 409.
        send(alice, chatId, "Different", "idem-1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.message")
                        .value("Idempotency-Key 'idem-1' was already used with a different request"));
        assertThat(STUB_CALLS.get()).isEqualTo(1);

        // A new key sends the previous turn as history to the provider.
        send(alice, chatId, "How are you?", "idem-2")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assistantMessage.content").value("Stub reply"));
        assertThat(STUB_CALLS.get()).isEqualTo(2);
        JsonNode secondRequest = objectMapper.readTree(STUB_REQUEST_BODIES.get(1));
        assertThat(secondRequest.get("input").size()).isEqualTo(3);
        assertThat(secondRequest.get("input").get(0).get("role").asText()).isEqualTo("user");
        assertThat(secondRequest.get("input").get(0).get("content").asText()).isEqualTo("Hello");
        assertThat(secondRequest.get("input").get(1).get("role").asText()).isEqualTo("assistant");
        assertThat(secondRequest.get("input").get(1).get("content").asText()).isEqualTo("Stub reply");
        assertThat(secondRequest.get("input").get(2).get("role").asText()).isEqualTo("user");
        assertThat(secondRequest.get("input").get(2).get("content").asText()).isEqualTo("How are you?");

        // The chat detail returns four messages in chronological order with token usage.
        mockMvc.perform(get("/api/chats/" + chatId).header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(chatId))
                .andExpect(jsonPath("$.title").value("Trip planning"))
                .andExpect(jsonPath("$.messages.length()").value(4))
                .andExpect(jsonPath("$.messages[0].role").value("USER"))
                .andExpect(jsonPath("$.messages[0].content").value("Hello"))
                .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.messages[1].content").value("Stub reply"))
                .andExpect(jsonPath("$.messages[1].totalTokens").value(18))
                .andExpect(jsonPath("$.messages[2].role").value("USER"))
                .andExpect(jsonPath("$.messages[2].content").value("How are you?"))
                .andExpect(jsonPath("$.messages[3].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.messages[3].totalTokens").value(18));

        // Listing repopulates the Redis cache.
        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(chatId))
                .andExpect(jsonPath("$.content[0].title").value("Trip planning"));
        assertThat(redis.hasKey(cacheKey)).isTrue();

        // Deleting the chat cascades to its messages, evicts the cache and makes it 404.
        mockMvc.perform(delete("/api/chats/" + chatId).header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        assertThat(redis.hasKey(cacheKey)).isFalse();
        mockMvc.perform(get("/api/chats/" + chatId).header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Chat not found"));
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from messages where chat_id = ?", Long.class, chatId)).isZero();
        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    // ---- provider failure ----

    @Test
    void providerFailure_persistsNothingAndRetryWithSameKeySucceeds() throws Exception {
        AuthSession bob = registerAndLogin("bob");
        long chatId = createChat(bob, "Flaky chat");

        // First provider call fails with HTTP 500: nothing is persisted, no idempotency row exists.
        FAIL_REMAINING.set(1);
        send(bob, chatId, "Hello after outage", "retry-1")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.error").value("Bad Gateway"))
                .andExpect(jsonPath("$.message").value("AI provider is temporarily unavailable (HTTP 500)"));
        assertThat(STUB_CALLS.get()).isEqualTo(1);
        mockMvc.perform(get("/api/chats/" + chatId).header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(0));
        assertThat(jdbcTemplate.queryForObject("select count(*) from idempotency_keys", Long.class)).isZero();

        // Retrying the exact same request and Idempotency-Key once the provider is healthy succeeds.
        send(bob, chatId, "Hello after outage", "retry-1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assistantMessage.content").value("Stub reply"))
                .andExpect(jsonPath("$.assistantMessage.totalTokens").value(18));
        assertThat(STUB_CALLS.get()).isEqualTo(2);
        mockMvc.perform(get("/api/chats/" + chatId).header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(2));
        assertThat(jdbcTemplate.queryForObject("select count(*) from idempotency_keys", Long.class)).isEqualTo(1);
    }

    // ---- rate limiting ----

    @Test
    void perUserSendRateLimit_returns429WithRetryAfterOnceExceeded() throws Exception {
        AuthSession carol = registerAndLogin("carol");
        long chatId = createChat(carol, "Rate limited chat");

        int successes = 0;
        MvcResult limited = null;
        for (int i = 0; i < 12 && limited == null; i++) {
            MvcResult result = send(carol, chatId, "Message " + i, "rl-" + i).andReturn();
            int status = result.getResponse().getStatus();
            if (status == 201) {
                successes++;
            } else if (status == 429) {
                limited = result;
            } else {
                fail("Unexpected status " + status + ": " + result.getResponse().getContentAsString());
            }
        }

        // Limit is 3 per minute; crossing one minute boundary may let up to 6 succeed.
        assertThat(successes).isBetween(3, 6);
        assertThat(limited).isNotNull();
        assertThat(STUB_CALLS.get()).isEqualTo(successes);

        String retryAfter = limited.getResponse().getHeader("Retry-After");
        assertThat(retryAfter).isNotNull();
        assertThat(Integer.parseInt(retryAfter)).isBetween(1, 60);
        JsonNode error = objectMapper.readTree(limited.getResponse().getContentAsString());
        assertThat(error.get("status").asInt()).isEqualTo(429);
        assertThat(error.get("error").asText()).isEqualTo("Too Many Requests");
        assertThat(error.get("message").asText())
                .matches("Too many messages sent\\. Please wait \\d+ seconds and try again\\.");
        assertThat(error.get("path").asText()).isEqualTo("/api/chats/" + chatId + "/messages");

        // Rejected sends never reached the provider and persisted no messages.
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from messages where chat_id = ?", Long.class, chatId))
                .isEqualTo(2L * successes);
    }

    // ---- cleanup job ----

    @Test
    void cleanupJob_purgesOnlyExpiredIdempotencyRows() throws Exception {
        AuthSession dave = registerAndLogin("dave");
        long chatId = createChat(dave, "Cleanup chat");
        MvcResult freshSend = send(dave, chatId, "Hello", "fresh-key")
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode freshBody = objectMapper.readTree(freshSend.getResponse().getContentAsString());

        jdbcTemplate.update(
                "insert into idempotency_keys (user_id, idempotency_key, chat_id, request_hash, response_body, created_at) "
                        + "values (?, ?, ?, ?, ?, ?)",
                dave.userId(), "old-key", chatId, sha256(chatId + "\nOld"),
                "{\"chatId\":" + chatId + "}", Timestamp.valueOf(LocalDateTime.now().minusDays(2)));
        assertThat(jdbcTemplate.queryForObject("select count(*) from idempotency_keys", Long.class)).isEqualTo(2);

        cleanupJob.purgeExpiredKeys();

        assertThat(jdbcTemplate.queryForList("select idempotency_key from idempotency_keys", String.class))
                .containsExactly("fresh-key");
        // The fresh key still replays its stored response without calling the provider again.
        send(dave, chatId, "Hello", "fresh-key")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userMessage.id").value(freshBody.get("userMessage").get("id").asLong()))
                .andExpect(jsonPath("$.assistantMessage.id").value(freshBody.get("assistantMessage").get("id").asLong()));
        assertThat(STUB_CALLS.get()).isEqualTo(1);
    }

    // ---- security and ownership ----

    @Test
    void unauthenticatedAndForeignRequests_areRejected() throws Exception {
        mockMvc.perform(get("/api/chats"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.message").value("Authentication is required to access this resource"))
                .andExpect(jsonPath("$.path").value("/api/chats"));

        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer not-a-real-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Authentication is required to access this resource"));

        AuthSession alice = registerAndLogin("alice");
        AuthSession bob = registerAndLogin("bob");
        long aliceChat = createChat(alice, "Alice private chat");

        mockMvc.perform(get("/api/chats/" + aliceChat).header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Chat not found"));
        send(bob, aliceChat, "Intruder message", "intruder-1")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Chat not found"));
        assertThat(STUB_CALLS.get()).isZero();
        mockMvc.perform(delete("/api/chats/" + aliceChat).header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Chat not found"));
        mockMvc.perform(get("/api/chats").header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));

        // The owner's chat is untouched.
        mockMvc.perform(get("/api/chats/" + aliceChat).header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(aliceChat))
                .andExpect(jsonPath("$.messages.length()").value(0));
    }

    // ---- auth edge cases and health ----

    @Test
    void registrationAndLoginEdgeCases_returnProperErrors() throws Exception {
        register("alice", "alice@example.com", "password123");

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"email\":\"other@example.com\",\"password\":\"password123\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Username is already taken"));

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice2\",\"email\":\"alice@example.com\",\"password\":\"password123\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Email is already registered"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernameOrEmail\":\"alice\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid username/email or password"));
    }

    @Test
    void healthEndpoints_arePublicAndUp() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("ai-chatbot"));

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    // ---- helpers ----

    private long register(String username, String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"email\":\"" + email
                                + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private String login(String usernameOrEmail, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernameOrEmail\":\"" + usernameOrEmail + "\",\"password\":\""
                                + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("tokenType").asText()).isEqualTo("Bearer");
        return body.get("accessToken").asText();
    }

    private AuthSession registerAndLogin(String username) throws Exception {
        long userId = register(username, username + "@example.com", "password123");
        return new AuthSession(login(username, "password123"), userId);
    }

    private long createChat(AuthSession session, String title) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/chats")
                        .header("Authorization", "Bearer " + session.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private ResultActions send(AuthSession session, long chatId, String content, String idempotencyKey)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/api/chats/" + chatId + "/messages")
                .header("Authorization", "Bearer " + session.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"" + content + "\"}");
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return mockMvc.perform(request);
    }

    private void deleteRedisKeys(String pattern) {
        Set<String> keys = redis.keys(pattern);
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    private static String sha256(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private record AuthSession(String token, long userId) {
    }
}
