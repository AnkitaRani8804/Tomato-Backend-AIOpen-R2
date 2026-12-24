package com.tomato.live.orders;

import com.tomato.live.auth.AuthenticatedUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order creation, retrieval, and lifecycle status transitions")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order (idempotent via Idempotency-Key; 422 on payload mismatch)")
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest request) {
        OrderDtos.CreateOrderResult result = orderService.createOrder(actor, idempotencyKey, request);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Fetch order details by ID")
    public ResponseEntity<OrderDtos.OrderResponse> getOrder(@PathVariable UUID id) {
        return ResponseEntity.ok(orderService.getOrder(id));
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status atomically")
    public ResponseEntity<OrderDtos.OrderResponse> updateStatus(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody OrderDtos.UpdateOrderStatusRequest request) {
        return ResponseEntity.ok(orderService.updateStatus(id, request, actor));
    }
}
