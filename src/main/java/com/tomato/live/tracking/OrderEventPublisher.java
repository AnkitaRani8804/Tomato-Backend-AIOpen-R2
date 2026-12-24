package com.tomato.live.tracking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Publishes real-time order and rider location events over Redis Pub/Sub.
 * Throttles {@code rider.location} broadcasts per order to at most once every 5s via Redis SET NX PX.
 */
@Component
public class OrderEventPublisher {

    public static final String CHANNEL_PREFIX = "orders:track:";
    private static final String LOC_THROTTLE_PREFIX = "orders:loc_throttle:";
    private static final Duration LOC_THROTTLE_WINDOW = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(OrderEventPublisher.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public OrderEventPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public static String channelFor(UUID orderId) {
        return CHANNEL_PREFIX + orderId;
    }

    public boolean publish(UUID orderId, String eventType, Map<String, Object> payload) {
        try {
            if ("rider.location".equals(eventType)) {
                Boolean allowed = redisTemplate.opsForValue()
                        .setIfAbsent(LOC_THROTTLE_PREFIX + orderId, "1", LOC_THROTTLE_WINDOW);
                if (!Boolean.TRUE.equals(allowed)) {
                    return false;
                }
            }
            String json = objectMapper.writeValueAsString(Map.of(
                    "event", eventType,
                    "orderId", orderId.toString(),
                    "data", payload
            ));
            redisTemplate.convertAndSend(channelFor(orderId), json);
            return true;
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize SSE event {} for order {}: {}", eventType, orderId, ex.getMessage());
            return false;
        } catch (Exception ex) {
            log.warn("Failed to publish SSE event {} for order {} to Redis: {}", eventType, orderId, ex.getMessage());
            return false;
        }
    }
}
