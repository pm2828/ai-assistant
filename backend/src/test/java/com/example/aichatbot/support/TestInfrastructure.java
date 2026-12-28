package com.example.aichatbot.support;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared Testcontainers infrastructure for repository and integration tests.
 *
 * <p>The containers are static singletons started once per test JVM and reused by
 * every test class; Ryuk removes them when the JVM exits. The MySQL container
 * boots with {@code schema.sql} so Hibernate runs in its production
 * {@code ddl-auto=validate} mode against the real schema, never a generated one.
 */
public final class TestInfrastructure {

    public static final String MYSQL_USERNAME = "chatbot";
    public static final String MYSQL_PASSWORD = "chatbot";
    private static final String MYSQL_DATABASE = "ai_chatbot";
    private static final int REDIS_PORT = 6379;

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
            .withDatabaseName(MYSQL_DATABASE)
            .withUsername(MYSQL_USERNAME)
            .withPassword(MYSQL_PASSWORD)
            .withInitScript("db/schema.sql");

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(REDIS_PORT);

    static {
        MYSQL.start();
        REDIS.start();
    }

    private TestInfrastructure() {
    }

    /** JDBC URL with the connection flags MySQLConnector/J needs over plain TCP. */
    public static String jdbcUrl() {
        String url = MYSQL.getJdbcUrl();
        String separator = url.contains("?") ? "&" : "?";
        return url + separator + "allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC";
    }

    public static String redisHost() {
        return REDIS.getHost();
    }

    public static int redisPort() {
        return REDIS.getMappedPort(REDIS_PORT);
    }
}
