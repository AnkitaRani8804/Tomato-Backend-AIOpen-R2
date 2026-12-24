package com.tomato.live.common.health;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Lightweight liveness probe: MUST NOT touch PostgreSQL or Redis.
 */
@RestController
@Tag(name = "Health", description = "Liveness check endpoint")
public class HealthController {

    private static final Map<String, String> OK_BODY = Map.of("status", "ok");

    @GetMapping("/health")
    @Operation(summary = "Liveness health check (no DB or Redis calls)")
    public ResponseEntity<Map<String, String>> health() {
        return ResponseEntity.ok(OK_BODY);
    }
}
