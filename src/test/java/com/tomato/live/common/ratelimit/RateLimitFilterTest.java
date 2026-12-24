package com.tomato.live.common.ratelimit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.time.DbClock;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    private StringRedisTemplate redis;
    private ObjectMapper objectMapper;
    private DbClock dbClock;
    private RateLimitFilter filter;
    private FilterChain chain;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        objectMapper = new ObjectMapper();
        dbClock = mock(DbClock.class);
        when(dbClock.nowIsoSafe()).thenReturn("2026-12-23T12:00:00Z");
        filter = new RateLimitFilter(redis, objectMapper, dbClock);
        chain = mock(FilterChain.class);
    }

    @Test
    void returns429WithRetryAfterAndStandardErrorEnvelopeWhenLimitExceeded() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(601L, 42L));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/orders/123");
        req.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        assertEquals(HttpStatus.TOO_MANY_REQUESTS.value(), res.getStatus());
        assertEquals("42", res.getHeader("Retry-After"));
        verify(chain, never()).doFilter(any(), any());

        JsonNode body = objectMapper.readTree(res.getContentAsString());
        assertEquals("RATE_LIMIT_EXCEEDED", body.get("code").asText());
        assertNotNull(body.get("message").asText());
        assertTrue(body.get("details").isArray());
        assertEquals("2026-12-23T12:00:00Z", body.get("timestamp").asText());
        assertEquals("/api/orders/123", body.get("path").asText());
    }

    @Test
    void failsOpenWhenRedisThrows() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RuntimeException("Redis down"));

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/support/ask");
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void exemptsHealthDocsWebhookAndEvalEndpoints() throws Exception {
        List<String> exempt = List.of(
                "/health",
                "/docs",
                "/docs/index.html",
                "/v3/api-docs",
                "/api/eval/actors",
                "/api/payments/webhook"
        );
        for (String path : exempt) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, chain);
        }
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }
}
