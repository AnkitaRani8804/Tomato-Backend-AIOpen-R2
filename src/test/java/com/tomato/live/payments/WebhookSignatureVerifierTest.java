package com.tomato.live.payments;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.time.DbClock;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebhookSignatureVerifierTest {

    private static final String TEST_SECRET = "unit-test-only-secret-value";
    private static final OffsetDateTime FIXED_NOW = OffsetDateTime.of(2026, 12, 23, 12, 0, 0, 0, ZoneOffset.UTC);

    private WebhookSignatureVerifier verifier(String secret) {
        AppProperties props = new AppProperties(
                new AppProperties.Auth("", "tomato-live", 3600),
                new AppProperties.Payments(secret),
                new AppProperties.Support("", "", ""),
                new AppProperties.Eval(false),
                new AppProperties.Dispatch(30, 5000, 5.0, 120, 60, 180000),
                new AppProperties.Cors("")
        );
        DbClock clock = mock(DbClock.class);
        when(clock.now()).thenReturn(FIXED_NOW);
        return new WebhookSignatureVerifier(props, clock);
    }

    @Test
    void acceptsValidTimestampedSignature() throws Exception {
        long t = FIXED_NOW.toEpochSecond();
        String body = "{\"id\":\"evt_1\",\"data\":{\"order_id\":\"00000000-0000-0000-0000-000000000001\",\"amount\":50.00}}";
        String sig = "t=" + t + ",v1=" + hmacHex(t + "." + body, TEST_SECRET);
        assertDoesNotThrow(() -> verifier(TEST_SECRET).verify(body, sig));
    }

    @Test
    void rejectsExpiredTimestampOutsideFiveMinutes() throws Exception {
        long t = FIXED_NOW.toEpochSecond() - 301L;
        String body = "{}";
        String sig = "t=" + t + ",v1=" + hmacHex(t + "." + body, TEST_SECRET);
        ApiException ex = assertThrows(ApiException.class, () -> verifier(TEST_SECRET).verify(body, sig));
        assertEquals("SIGNATURE_EXPIRED", ex.getCode());
    }

    @Test
    void rejectsInvalidSignature() {
        long t = FIXED_NOW.toEpochSecond();
        ApiException ex = assertThrows(ApiException.class, () -> verifier(TEST_SECRET).verify("{}", "t=" + t + ",v1=deadbeef"));
        assertEquals("INVALID_SIGNATURE", ex.getCode());
    }

    @Test
    void failsClosedWhenSecretMissing() {
        long t = FIXED_NOW.toEpochSecond();
        ApiException ex = assertThrows(ApiException.class, () -> verifier("").verify("{}", "t=" + t + ",v1=abc"));
        assertEquals("WEBHOOK_SECRET_NOT_CONFIGURED", ex.getCode());
    }

    private String hmacHex(String payload, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
