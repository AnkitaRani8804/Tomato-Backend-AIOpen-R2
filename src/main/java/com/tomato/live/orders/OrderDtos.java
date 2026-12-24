package com.tomato.live.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record OrderItem(
            @NotBlank @Size(max = 64) String sku,
            @NotBlank @Size(max = 200) String name,
            @Min(1) int quantity,
            @NotNull @DecimalMin("0.00") BigDecimal unitPrice
    ) {}

    public record GeoPoint(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record CreateOrderRequest(
            @NotNull UUID restaurantId,
            @NotEmpty @Valid List<OrderItem> items,
            @NotNull @Valid GeoPoint pickup,
            @NotNull @Valid GeoPoint dropoff,
            @Size(min = 3, max = 3) String currency
    ) {}

    public record UpdateOrderStatusRequest(
            @NotNull OrderStatus status,
            @Size(max = 500) String note
    ) {}

    public record OrderResponse(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            String idempotencyKey,
            OrderStatus status,
            @JsonProperty("payment_status") PaymentStatus paymentStatus,
            @JsonProperty("delay_reason") DelayReason delayReason,
            BigDecimal total,
            String currency,
            GeoPoint pickup,
            GeoPoint dropoff,
            List<OrderItem> items,
            long version,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {}

    public record OrderTimelineEntry(
            String fromStatus,
            String toStatus,
            UUID changedBy,
            String note,
            OffsetDateTime createdAt
    ) {}

    public record CreateOrderResult(OrderResponse order, boolean replayed) {}
}
