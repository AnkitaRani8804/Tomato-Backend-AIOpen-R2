package com.tomato.live.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
                Auth auth,
                Payments payments,
                Support support,
                Eval eval,
                Dispatch dispatch,
                Cors cors) {
        public record Auth(String jwtSecret, String jwtIssuer, long jwtTtlSeconds) {
        }

        public record Payments(String webhookSecret) {
        }

        public record Support(String llmBaseUrl, String llmApiKey, String llmModel) {
        }

        public record Eval(boolean enabled) {
        }

        public record Dispatch(
                        int offerTtlSeconds,
                        long sweepIntervalMs,
                        double maxRadiusKm,
                        long riderGeoTtlSeconds,
                        long offlineAfterSeconds,
                        long sseTimeoutMs) {
        }

        public record Cors(String allowedOrigins) {
        }
}
