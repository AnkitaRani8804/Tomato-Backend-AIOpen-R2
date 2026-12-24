package com.tomato.live.auth;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.time.DbClock;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {

    private final AppProperties.Auth authProps;
    private final DbClock dbClock;

    public JwtService(AppProperties properties, DbClock dbClock) {
        this.authProps = properties.auth();
        this.dbClock = dbClock;
    }

    public String issueToken(UUID userId, String email, Role role) {
        return issueToken(userId, email, role, dbClock.now());
    }

    public String issueToken(UUID userId, String email, Role role, OffsetDateTime issuedAt) {
        SecretKey key = signingKey();
        OffsetDateTime expiresAt = issuedAt.plusSeconds(authProps.jwtTtlSeconds());
        return Jwts.builder()
                .issuer(authProps.jwtIssuer())
                .subject(userId.toString())
                .claim("email", email)
                .claim("role", role.name())
                .issuedAt(Date.from(issuedAt.toInstant()))
                .expiration(Date.from(expiresAt.toInstant()))
                .signWith(key)
                .compact();
    }

    public AuthenticatedUser parseAndVerify(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey())
                    .requireIssuer(authProps.jwtIssuer())
                    .clock(() -> Date.from(dbClock.now().toInstant()))
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            UUID userId = UUID.fromString(claims.getSubject());
            String email = claims.get("email", String.class);
            Role role = Role.valueOf(claims.get("role", String.class));
            return new AuthenticatedUser(userId, email, role);
        } catch (JwtException | IllegalArgumentException ex) {
            throw ApiException.unauthorized("INVALID_TOKEN", "Invalid or expired authentication token");
        }
    }

    private SecretKey signingKey() {
        String secret = authProps.jwtSecret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw ApiException.serviceUnavailable(
                    "AUTH_NOT_CONFIGURED",
                    "JWT_SECRET environment variable must be at least 32 bytes");
        }
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }
}
