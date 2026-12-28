package com.example.aichatbot.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One access-log line per HTTP request with a correlation id (Phase 13).
 *
 * <ul>
 *   <li>Reads {@code X-Request-Id} from the caller when it is a short, safe
 *       token, otherwise generates a UUID. The id is echoed on the response and
 *       put into SLF4J MDC under {@code requestId}, so every application log
 *       line for the request carries it ({@code logging.pattern.level} includes
 *       {@code %X{requestId}}).</li>
 *   <li>Logs {@code METHOD PATH -> status in N ms} after the response is
 *       written. Health probes are logged at DEBUG to keep INFO noise-free.</li>
 *   <li>Never logs headers, query strings or bodies, so tokens, prompts and
 *       user content stay out of CloudWatch Logs.</li>
 * </ul>
 *
 * <p>Runs first in the servlet filter chain ({@link Ordered#HIGHEST_PRECEDENCE})
 * so even requests rejected by Spring Security (401/403) get an id and a log
 * line.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String MDC_KEY = "requestId";

    private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{8,64}");
    private static final int MAX_LOGGED_PATH = 200;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String requestId = resolveRequestId(request.getHeader(REQUEST_ID_HEADER));
        long startedAt = System.nanoTime();
        MDC.put(MDC_KEY, requestId);
        response.setHeader(REQUEST_ID_HEADER, requestId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
            logCompletion(request, response, elapsedMs);
            MDC.remove(MDC_KEY);
        }
    }

    /**
     * Accepts a caller-supplied id only when it is alphanumeric with
     * {@code . _ -}, 8-64 chars (so it cannot inject log content or header
     * breaks); anything else is replaced by a fresh UUID.
     */
    static String resolveRequestId(String headerValue) {
        if (headerValue != null && SAFE_REQUEST_ID.matcher(headerValue).matches()) {
            return headerValue;
        }
        return UUID.randomUUID().toString();
    }

    private static void logCompletion(HttpServletRequest request, HttpServletResponse response, long elapsedMs) {
        String method = request.getMethod();
        String path = request.getRequestURI();
        if (path == null) {
            path = "";
        } else if (path.length() > MAX_LOGGED_PATH) {
            path = path.substring(0, MAX_LOGGED_PATH) + "...";
        }
        if (isHealthProbe(path)) {
            log.debug("{} {} -> {} in {} ms", method, path, response.getStatus(), elapsedMs);
        } else {
            log.info("{} {} -> {} in {} ms", method, path, response.getStatus(), elapsedMs);
        }
    }

    private static boolean isHealthProbe(String path) {
        return "/api/health".equals(path) || "/actuator/health".equals(path);
    }
}
