package com.tomato.live.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class DispatchDtos {

    private DispatchDtos() {}

    public record OfferSummary(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId
    ) {}

    public record RiderOffersResponse(
            List<OfferSummary> offers
    ) {}

    public record AcceptOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            @JsonProperty("order_status") String orderStatus,
            @JsonProperty("accepted_at") OffsetDateTime acceptedAt
    ) {}
}
