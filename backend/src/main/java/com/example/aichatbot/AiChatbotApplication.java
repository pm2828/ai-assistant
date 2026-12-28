package com.example.aichatbot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Entry point of the AI Chatbot backend.
 *
 * <p>{@code @SpringBootApplication} enables component scanning (starting from this package),
 * auto-configuration (web, JPA, security, actuator) and configuration-property support.
 * {@code @ConfigurationPropertiesScan} discovers every {@code @ConfigurationProperties} class
 * in this package tree, e.g. {@code OpenAIConfig} in the {@code config} package.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AiChatbotApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiChatbotApplication.class, args);
    }
}
