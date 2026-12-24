package com.tomato.live.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.time.DbClock;
import com.tomato.live.riders.RiderLocationStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval", description = "Evaluation harness actor provisioning (gated by ENABLE_EVAL_HOOKS)")
public class EvalActorController {

    public record NearLocation(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record EvalActorsRequest(
            @Min(0) @Max(500) int riders,
            @Min(0) @Max(500) int restaurants,
            @Min(0) @Max(500) int customers,
            @Valid NearLocation near,
            @JsonProperty("rider_capacity") @Min(1) @Max(20) Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}

    public record SimpleActor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<SimpleActor> restaurants,
            List<SimpleActor> customers
    ) {}

    private final JdbcTemplate jdbc;
    private final JwtService jwtService;
    private final RiderLocationStore locationStore;
    private final DbClock dbClock;
    private final AppProperties.Eval evalProps;
    private final String dummyEvalPasswordHash;

    public EvalActorController(
            JdbcTemplate jdbc,
            JwtService jwtService,
            PasswordEncoder passwordEncoder,
            RiderLocationStore locationStore,
            DbClock dbClock,
            AppProperties properties
    ) {
        this.jdbc = jdbc;
        this.jwtService = jwtService;
        this.locationStore = locationStore;
        this.dbClock = dbClock;
        this.evalProps = properties.eval();
        // Computed ONCE at startup so spawning 160+ eval actors never burns CPU on BCrypt.
        this.dummyEvalPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    @PostMapping("/actors")
    @SecurityRequirements
    @Transactional
    @Operation(summary = "Provision eval actors and seed riders into Redis GEO (returns 404 when ENABLE_EVAL_HOOKS is false)")
    public ResponseEntity<EvalActorsResponse> createActors(
            @Valid @RequestBody EvalActorsRequest request
    ) {
        if (!evalProps.enabled()) {
            throw ApiException.notFound("NOT_FOUND", "Eval hooks are disabled");
        }

        int capacity = request.riderCapacity() == null ? 2 : request.riderCapacity();
        double baseLat = request.near() != null ? request.near().lat() : 12.9716;
        double baseLng = request.near() != null ? request.near().lng() : 77.5946;

        // Fetch PostgreSQL NOW() ONCE for the entire batch.
        OffsetDateTime dbNow = dbClock.now();
        long epochSeconds = dbNow.toEpochSecond();

        int totalUsers = request.riders() + request.restaurants() + request.customers();
        List<Object[]> userRows = new ArrayList<>(totalUsers);
        List<Object[]> riderRows = new ArrayList<>(request.riders());
        List<RiderLocationStore.SeedLocation> geoSeeds = new ArrayList<>(request.riders());

        List<RiderActor> riderActors = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            UUID id = UUID.randomUUID();
            String email = "eval-rider-" + id + "@tomato.local";
            String name = "Eval Rider " + (i + 1);
            userRows.add(new Object[]{id, email, name, Role.RIDER.name(), dummyEvalPasswordHash});
            riderRows.add(new Object[]{id, id, name, capacity});

            double offset = (i % 5) * 0.0005;
            geoSeeds.add(new RiderLocationStore.SeedLocation(id, baseLat + offset, baseLng + offset));

            String token = jwtService.issueToken(id, email, Role.RIDER, dbNow);
            riderActors.add(new RiderActor(id, token, capacity));
        }

        List<SimpleActor> restaurantActors = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            UUID id = UUID.randomUUID();
            String email = "eval-restaurant-" + id + "@tomato.local";
            userRows.add(new Object[]{id, email, "Eval Restaurant " + (i + 1), Role.RESTAURANT.name(), dummyEvalPasswordHash});
            restaurantActors.add(new SimpleActor(id, jwtService.issueToken(id, email, Role.RESTAURANT, dbNow)));
        }

        List<SimpleActor> customerActors = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            UUID id = UUID.randomUUID();
            String email = "eval-customer-" + id + "@tomato.local";
            userRows.add(new Object[]{id, email, "Eval Customer " + (i + 1), Role.CUSTOMER.name(), dummyEvalPasswordHash});
            customerActors.add(new SimpleActor(id, jwtService.issueToken(id, email, Role.CUSTOMER, dbNow)));
        }

        if (!userRows.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO users (id, email, full_name, role, password_hash, created_at)
                    VALUES (?, ?, ?, ?, ?, NOW())
                    """, userRows);
        }
        if (!riderRows.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO riders (id, user_id, display_name, status, capacity, active_load, created_at, updated_at)
                    VALUES (?, ?, ?, 'ONLINE', ?, 0, NOW(), NOW())
                    """, riderRows);
        }

        locationStore.seedLocationsBatch(geoSeeds, epochSeconds);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new EvalActorsResponse(riderActors, restaurantActors, customerActors));
    }
}
