package com.tomato.live.common.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.common.error.ApiErrorResponse;
import com.tomato.live.common.time.DbClock;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redis-backed fixed/sliding-window rate limiter using an atomic Lua script (INCR + EXPIRE on first hit).
 * Fails open if Redis is temporarily unavailable so a Redis restart never breaks the API.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final long WINDOW_SECONDS = 60L;
    private static final long LIMIT_GENERAL = 600L;
    private static final long LIMIT_SUPPORT = 30L;
    private static final long LIMIT_RIDER_LOCATION = 60L;

    private static final Pattern RIDER_LOCATION_PATTERN = Pattern.compile("^/api/riders/([^/]+)/location$");

    /**
     * Atomically increments the counter, sets TTL on the first hit, and returns {count, ttlSeconds}.
     */
    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            local ttl = redis.call('TTL', KEYS[1])
            if ttl < 0 then
                ttl = tonumber(ARGV[1])
            end
            return {current, ttl}
            """, List.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final DbClock dbClock;

    public RateLimitFilter(StringRedisTemplate redis, ObjectMapper objectMapper, DbClock dbClock) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.dbClock = dbClock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "/health".equals(path)
                || path.startsWith("/docs")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")
                || "/api/eval/actors".equals(path)
                || "/api/payments/webhook".equals(path);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        Rule rule = resolveRule(request, path);

        try {
            @SuppressWarnings("unchecked")
            List<Long> result = redis.execute(
                    RATE_LIMIT_SCRIPT,
                    List.of(rule.redisKey()),
                    String.valueOf(WINDOW_SECONDS)
            );
            if (result != null && result.size() >= 2) {
                long count = result.get(0);
                long ttlSeconds = Math.max(1L, result.get(1));
                if (count > rule.limit()) {
                    writeTooManyRequests(response, path, ttlSeconds, rule.limit());
                    return;
                }
            }
        } catch (Exception ex) {
            // Fail-open on Redis outage so API traffic keeps flowing during restarts.
            log.warn("Rate limiter failing open for {} due to Redis error: {}", path, ex.getMessage());
        }

        filterChain.doFilter(request, response);
    }

    private Rule resolveRule(HttpServletRequest request, String path) {
        Matcher riderMatcher = RIDER_LOCATION_PATTERN.matcher(path);
        if (riderMatcher.matches()) {
            String riderId = riderMatcher.group(1);
            return new Rule("ratelimit:rider_loc:" + riderId, LIMIT_RIDER_LOCATION);
        }
        String subject = resolveSubjectKey(request);
        if ("/api/support/ask".equals(path)) {
            return new Rule("ratelimit:support:" + subject, LIMIT_SUPPORT);
        }
        return new Rule("ratelimit:api:" + subject, LIMIT_GENERAL);
    }

    private String resolveSubjectKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthenticatedUser user) {
            return "user:" + user.userId();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        String ip = (forwarded != null && !forwarded.isBlank())
                ? forwarded.split(",")[0].trim()
                : request.getRemoteAddr();
        return "ip:" + (ip == null ? "unknown" : ip);
    }

    private void writeTooManyRequests(
            HttpServletResponse response,
            String path,
            long retryAfterSeconds,
            long limit
    ) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        ApiErrorResponse error = new ApiErrorResponse(
                "RATE_LIMIT_EXCEEDED",
                "Rate limit exceeded (" + limit + " requests per minute)",
                List.of("Retry after " + retryAfterSeconds + " seconds"),
                dbClock.nowIsoSafe(),
                path
        );
        objectMapper.writeValue(response.getOutputStream(), error);
    }

    private record Rule(String redisKey, long limit) {}
}
