package com.tomato.live.payments;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.time.DbClock;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;

/**
 * Verifies Stripe-style HMAC-SHA256 signatures:
 * {@code X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<rawBody>")>}
 * using constant-time comparison and a 5-minute (300s) replay tolerance against PostgreSQL NOW().
 */
@Component
public class WebhookSignatureVerifier {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final long MAX_TOLERANCE_SECONDS = 300L;

    private final AppProperties.Payments paymentsProps;
    private final DbClock dbClock;

    public WebhookSignatureVerifier(AppProperties properties, DbClock dbClock) {
        this.paymentsProps = properties.payments();
        this.dbClock = dbClock;
    }

    public void verify(String rawBody, String signatureHeader) {
        String secret = paymentsProps.webhookSecret();
        if (secret == null || secret.isBlank()) {
            throw ApiException.serviceUnavailable(
                    "WEBHOOK_SECRET_NOT_CONFIGURED",
                    "PAYMENT_WEBHOOK_SECRET environment variable is not configured"
            );
        }
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Missing X-Signature header");
        }

        ParsedSignature parsed = parseHeader(signatureHeader);
        OffsetDateTime dbNow = dbClock.now();
        long nowEpoch = dbNow.toEpochSecond();
        if (Math.abs(nowEpoch - parsed.timestamp()) > MAX_TOLERANCE_SECONDS) {
            throw ApiException.unauthorized("SIGNATURE_EXPIRED", "Webhook timestamp is outside the 5-minute tolerance window");
        }

        String signedPayload = parsed.timestamp() + "." + rawBody;
        String expected = computeHmacHex(signedPayload, secret);
        boolean matches = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                parsed.v1().toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        if (!matches) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Payment webhook signature verification failed");
        }
    }

    private ParsedSignature parseHeader(String header) {
        Long timestamp = null;
        String v1 = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            String key = kv[0].trim();
            String value = kv[1].trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException ex) {
                    throw ApiException.unauthorized("INVALID_SIGNATURE", "Invalid timestamp in X-Signature header");
                }
            } else if ("v1".equals(key)) {
                v1 = value;
            }
        }
        if (timestamp == null || v1 == null || v1.isBlank()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "X-Signature header must contain t=<unix>,v1=<hex>");
        }
        return new ParsedSignature(timestamp, v1);
    }

    private String computeHmacHex(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw ApiException.serviceUnavailable("SIGNATURE_ERROR", "Unable to verify webhook signature");
        }
    }

    private record ParsedSignature(long timestamp, String v1) {}
}
