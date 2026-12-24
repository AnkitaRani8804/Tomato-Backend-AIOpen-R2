package com.tomato.live.support;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "AI support assistant with read-only tool-calling and delay classification")
public class SupportController {

    public record SupportAskRequest(
            UUID orderId,
            @NotBlank @Size(max = 1000) String question) {
    }

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask a support question; returns {answer, order_status, delay_reason, tools_used}")
    public ResponseEntity<SupportService.SupportAnswer> ask(@Valid @RequestBody SupportAskRequest request) {
        return ResponseEntity.ok(supportService.ask(request.orderId(), request.question()));
    }
}
