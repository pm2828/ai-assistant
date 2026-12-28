package com.example.aichatbot.security;

import com.example.aichatbot.config.JwtProperties;
import com.example.aichatbot.entity.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.io.DecodingException;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;

/**
 * Creates and verifies HS256-signed JWT access tokens.
 *
 * <p>Token layout: {@code sub = username}, {@code uid = user id}, {@code role = USER|ADMIN},
 * {@code iss = ai-chatbot}, plus standard {@code iat} and {@code exp} claims.
 * The token is stateless - nothing about it is stored in the database.
 */
@Service
public class JwtService {

    /** Fixed issuer checked on every parsed token. */
    public static final String ISSUER = "ai-chatbot";

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);
    private static final int MIN_KEY_BYTES = 32; // 256 bits required by HS256

    private final JwtProperties properties;
    private final SecretKey signingKey;

    public JwtService(JwtProperties properties) {
        this.properties = properties;
        this.signingKey = resolveSigningKey(properties.secret());
    }

    public String generateToken(User user) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(properties.expiration());
        return Jwts.builder()
                .issuer(ISSUER)
                .subject(user.getUsername())
                .claim("uid", user.getId())
                .claim("role", user.getRole().name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * Verifies signature, issuer and expiry, then returns the claims.
     *
     * @throws io.jsonwebtoken.JwtException if the token is malformed, expired or forged
     */
    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(signingKey)
                .requireIssuer(ISSUER)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /** True when the token belongs to the given user and has not expired. */
    public boolean isTokenValid(Claims claims, UserDetails userDetails) {
        return userDetails.getUsername().equals(claims.getSubject())
                && claims.getExpiration().toInstant().isAfter(Instant.now());
    }

    /** Lifetime of issued tokens in seconds, returned to clients as {@code expiresIn}. */
    public long expirationSeconds() {
        return properties.expiration().toSeconds();
    }

    private static SecretKey resolveSigningKey(String secret) {
        if (secret == null || secret.isBlank()) {
            log.warn("JWT_SECRET (app.jwt.secret) is not set - using an ephemeral development key. "
                    + "Tokens will stop working after a restart; set a Base64-encoded 32+ byte secret outside dev.");
            return Jwts.SIG.HS256.key().build();
        }
        byte[] keyBytes;
        try {
            keyBytes = Decoders.BASE64.decode(secret);
        } catch (DecodingException ex) {
            keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        }
        if (keyBytes.length < MIN_KEY_BYTES) {
            throw new IllegalStateException(
                    "JWT_SECRET must provide at least 32 bytes (256 bits) for HS256; got " + keyBytes.length);
        }
        return Keys.hmacShaKeyFor(keyBytes);
    }
}
