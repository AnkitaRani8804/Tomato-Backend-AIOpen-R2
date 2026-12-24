package com.tomato.live.riders;

import com.tomato.live.dispatch.DispatchDtos;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.tracking.OrderEventPublisher;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Redis-backed live GPS pings and dispatch offer actions")
public class RiderController {

    public record LocationUpdateRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @DecimalMin("0.0") @DecimalMax("360.0") Double heading,
            @DecimalMin("0.0") Double speedMps,
            UUID activeOrderId
    ) {}

    public record LocationAck(UUID riderId, boolean storedInRedis, boolean published) {}

    private final RiderLocationStore locationStore;
    private final DispatchService dispatchService;
    private final OrderEventPublisher eventPublisher;

    public RiderController(
            RiderLocationStore locationStore,
            DispatchService dispatchService,
            OrderEventPublisher eventPublisher
    ) {
        this.locationStore = locationStore;
        this.dispatchService = dispatchService;
        this.eventPublisher = eventPublisher;
    }

    /**
     * High-frequency (5s) GPS ping endpoint.
     * STRICT RULE: Stores exclusively in Redis (riders:geo + riders:lastseen) and publishes via Redis Pub/Sub.
     * NEVER writes to PostgreSQL.
     */
    @PostMapping("/{id}/location")
    @Operation(summary = "Update rider GPS location (Redis-only; never written to PostgreSQL)")
    public ResponseEntity<LocationAck> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationUpdateRequest request
    ) {
        locationStore.updateLocation(id, request.lat(), request.lng(), request.heading(), request.speedMps());

        UUID targetOrderId = request.activeOrderId() != null
                ? request.activeOrderId()
                : locationStore.getActiveOrder(id).orElse(null);

        boolean published = false;
        if (targetOrderId != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("riderId", id.toString());
            payload.put("lat", request.lat());
            payload.put("lng", request.lng());
            payload.put("heading", request.heading());
            payload.put("speedMps", request.speedMps());
            published = eventPublisher.publish(targetOrderId, "rider.location", payload);
        }
        return ResponseEntity.ok(new LocationAck(id, true, published));
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active unexpired dispatch offers for a rider (status=OFFERED, expires_at > NOW())")
    public ResponseEntity<DispatchDtos.RiderOffersResponse> getActiveOffers(@PathVariable UUID id) {
        return ResponseEntity.ok(dispatchService.getActiveOffersForRider(id));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Atomically accept a dispatch offer (offer + order + rider capacity)")
    public ResponseEntity<DispatchDtos.AcceptOfferResponse> acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId
    ) {
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }
}
