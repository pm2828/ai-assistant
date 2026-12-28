package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * CORS settings bound from {@code app.cors.*}.
 *
 * @param allowedOrigins browser origins allowed to call the API, e.g. the Vite dev server
 *                       {@code http://localhost:5173}
 */
@ConfigurationProperties(prefix = "app.cors")
public record CorsProperties(List<String> allowedOrigins) {

    public CorsProperties {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            allowedOrigins = List.of("http://localhost:5173");
        }
    }
}
