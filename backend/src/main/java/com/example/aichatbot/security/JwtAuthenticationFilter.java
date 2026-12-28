package com.example.aichatbot.security;

import com.example.aichatbot.exception.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Reads the {@code Authorization: Bearer <token>} header and, when the token is valid,
 * populates the {@link SecurityContextHolder} for the current request.
 *
 * <p>Invalid or missing tokens never abort the chain here: the request simply stays
 * anonymous and the authorization rules decide between permitting it or answering 401/403.
 *
 * <p>If the token cannot be verified because MySQL is unreachable, the filter answers
 * itself with a 503 {@link ErrorResponse} and stops the chain. The token might be
 * perfectly valid; telling the client "401 re-authenticate" would be wrong.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String BACKING_SERVICE_MESSAGE =
            "A backing service is temporarily unavailable. Please retry shortly.";

    private final JwtService jwtService;
    private final AppUserDetailsService userDetailsService;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtService jwtService,
                                   AppUserDetailsService userDetailsService,
                                   ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith(BEARER_PREFIX)) {
            if (!authenticate(header.substring(BEARER_PREFIX.length()).trim(), request, response)) {
                return; // 503 response already written; do not continue the filter chain
            }
        }
        filterChain.doFilter(request, response);
    }

    /**
     * @return {@code true} to continue the filter chain, {@code false} when a 503
     *         response was written because the user store is unavailable
     */
    private boolean authenticate(String token, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        try {
            Claims claims = jwtService.parseToken(token);
            if (SecurityContextHolder.getContext().getAuthentication() != null) {
                return true;
            }
            // Load from the database so deleted users are rejected and role changes apply immediately.
            UserDetails userDetails = userDetailsService.loadUserByUsername(claims.getSubject());
            if (jwtService.isTokenValid(claims, userDetails)) {
                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
            return true;
        } catch (JwtException | IllegalArgumentException | UsernameNotFoundException ex) {
            log.debug("Rejected JWT for {} {}: {}", request.getMethod(), request.getRequestURI(), ex.getMessage());
            SecurityContextHolder.clearContext();
            return true;
        } catch (DataAccessException | TransactionException ex) {
            log.warn("Could not verify token for {} {} because a backing service is unavailable: {}",
                    request.getMethod(), request.getRequestURI(), ex.getMessage());
            SecurityContextHolder.clearContext();
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getOutputStream(),
                    ErrorResponse.of(HttpStatus.SERVICE_UNAVAILABLE, BACKING_SERVICE_MESSAGE, request.getRequestURI()));
            return false;
        }
    }
}
