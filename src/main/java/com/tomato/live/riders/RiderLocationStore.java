package com.tomato.live.riders;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.time.DbClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Redis-only live GPS & presence store for riders.
 * 5-second rider GPS pings MUST NEVER be written to PostgreSQL.
 */
@Repository
public class RiderLocationStore {

    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "riders:lastseen";
    private static final String LOC_KEY_PREFIX = "rider:loc:";
    private static final String ACTIVE_ORDER_KEY_PREFIX = "rider:active_order:";
    private static final Duration ACTIVE_ORDER_TTL = Duration.ofHours(2);

    private static final Logger log = LoggerFactory.getLogger(RiderLocationStore.class);

    private final StringRedisTemplate redis;
    private final DbClock dbClock;
    private final Duration geoTtl;

    public RiderLocationStore(StringRedisTemplate redis, DbClock dbClock, AppProperties properties) {
        this.redis = redis;
        this.dbClock = dbClock;
        this.geoTtl = Duration.ofSeconds(Math.max(30, properties.dispatch().riderGeoTtlSeconds()));
    }

    public record NearbyRider(UUID riderId, double distanceKm) {}

    public record RiderLocation(double lat, double lng, Double heading, Double speedMps) {}

    public record SeedLocation(UUID riderId, double lat, double lng) {}

    /**
     * Pipelined batch write for seeding many riders into {@code riders:geo}, {@code riders:lastseen},
     * and {@code rider:loc:{id}} in a single Redis round trip.
     */
    public void seedLocationsBatch(List<SeedLocation> locations, long epochSeconds) {
        if (locations == null || locations.isEmpty()) {
            return;
        }
        String epochStr = Long.toString(epochSeconds);
        double epochScore = (double) epochSeconds;
        byte[] geoKeyBytes = GEO_KEY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] lastSeenKeyBytes = LAST_SEEN_KEY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        long ttlSeconds = geoTtl.toSeconds();

        redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            for (SeedLocation loc : locations) {
                String member = loc.riderId().toString();
                byte[] memberBytes = member.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] locKeyBytes = (LOC_KEY_PREFIX + member).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                connection.geoCommands().geoAdd(geoKeyBytes, new Point(loc.lng(), loc.lat()), memberBytes);
                connection.zSetCommands().zAdd(lastSeenKeyBytes, epochScore, memberBytes);
                connection.hashCommands().hMSet(locKeyBytes, Map.of(
                        "lat".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        Double.toString(loc.lat()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "lng".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        Double.toString(loc.lng()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "heading".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "0.0".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "speedMps".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "0.0".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        "lastSeenEpoch".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        epochStr.getBytes(java.nio.charset.StandardCharsets.UTF_8)
                ));
                connection.keyCommands().expire(locKeyBytes, ttlSeconds);
            }
            return null;
        });
    }

    /**
     * Updates Redis GEO ({@code riders:geo}), presence ({@code riders:lastseen}), and latest metadata hash.
     */
    public void updateLocation(UUID riderId, double lat, double lng, Double heading, Double speedMps) {
        long epochSeconds = dbClock.now().toEpochSecond();
        String member = riderId.toString();

        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
        redis.opsForZSet().add(LAST_SEEN_KEY, member, (double) epochSeconds);

        String locKey = LOC_KEY_PREFIX + riderId;
        redis.opsForHash().putAll(locKey, Map.of(
                "lat", Double.toString(lat),
                "lng", Double.toString(lng),
                "heading", heading == null ? "" : heading.toString(),
                "speedMps", speedMps == null ? "" : speedMps.toString(),
                "lastSeenEpoch", Long.toString(epochSeconds)
        ));
        redis.expire(locKey, geoTtl);
    }

    public Optional<RiderLocation> getLocation(UUID riderId) {
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(LOC_KEY_PREFIX + riderId);
            if (entries.isEmpty() || !entries.containsKey("lat") || !entries.containsKey("lng")) {
                return Optional.empty();
            }
            double lat = Double.parseDouble(entries.get("lat").toString());
            double lng = Double.parseDouble(entries.get("lng").toString());
            Double heading = parseOptionalDouble(entries.get("heading"));
            Double speedMps = parseOptionalDouble(entries.get("speedMps"));
            return Optional.of(new RiderLocation(lat, lng, heading, speedMps));
        } catch (Exception ex) {
            log.debug("Could not fetch rider location for {}: {}", riderId, ex.getMessage());
            return Optional.empty();
        }
    }

    public List<NearbyRider> findNearbyRiders(double lat, double lng, double radiusKm, int limit) {
        try {
            Circle area = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
            RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                    .includeDistance()
                    .sortAscending()
                    .limit(limit);
            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redis.opsForGeo().radius(GEO_KEY, area, args);
            if (results == null) {
                return List.of();
            }
            return results.getContent().stream()
                    .map(r -> new NearbyRider(
                            UUID.fromString(r.getContent().getName()),
                            r.getDistance() == null ? 0.0 : r.getDistance().getValue()
                    ))
                    .toList();
        } catch (Exception ex) {
            log.warn("Redis GEO lookup failed: {}", ex.getMessage());
            return List.of();
        }
    }

    /**
     * Removes riders whose {@code riders:lastseen} score is <= cutoffEpochSeconds from both
     * {@code riders:geo} and {@code riders:lastseen}, returning the evicted rider IDs.
     */
    public List<UUID> evictStaleRiders(long cutoffEpochSeconds) {
        try {
            Set<String> stale = redis.opsForZSet().rangeByScore(LAST_SEEN_KEY, Double.NEGATIVE_INFINITY, cutoffEpochSeconds);
            if (stale == null || stale.isEmpty()) {
                return List.of();
            }
            List<UUID> evicted = new ArrayList<>(stale.size());
            String[] members = stale.toArray(String[]::new);
            redis.opsForGeo().remove(GEO_KEY, members);
            redis.opsForZSet().remove(LAST_SEEN_KEY, (Object[]) members);
            for (String id : stale) {
                try {
                    evicted.add(UUID.fromString(id));
                } catch (IllegalArgumentException ignored) {
                    // skip non-UUID member
                }
            }
            return evicted;
        } catch (Exception ex) {
            log.warn("Failed to evict stale riders from Redis: {}", ex.getMessage());
            return List.of();
        }
    }

    public void setActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForValue().set(ACTIVE_ORDER_KEY_PREFIX + riderId, orderId.toString(), ACTIVE_ORDER_TTL);
    }

    public Optional<UUID> getActiveOrder(UUID riderId) {
        try {
            String value = redis.opsForValue().get(ACTIVE_ORDER_KEY_PREFIX + riderId);
            return (value == null || value.isBlank()) ? Optional.empty() : Optional.of(UUID.fromString(value));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    public void clearActiveOrder(UUID riderId) {
        redis.delete(ACTIVE_ORDER_KEY_PREFIX + riderId);
    }

    private Double parseOptionalDouble(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString().trim();
        return s.isEmpty() ? null : Double.parseDouble(s);
    }
}
