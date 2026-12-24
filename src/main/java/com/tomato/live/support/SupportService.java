package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.time.DbClock;
import com.tomato.live.orders.DelayReason;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.riders.RiderLocationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final int MAX_TOOL_ITERATIONS = 3;

    public record SupportAnswer(
            String answer,
            @JsonProperty("order_status") String orderStatus,
            @JsonProperty("delay_reason") String delayReason,
            @JsonProperty("tools_used") List<String> toolsUsed
    ) {}

    private final OrderRepository orderRepository;
    private final RiderLocationStore locationStore;
    private final DelayClassifier delayClassifier;
    private final DbClock dbClock;
    private final JdbcTemplate jdbc;
    private final AppProperties.Support supportProps;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public SupportService(
            OrderRepository orderRepository,
            RiderLocationStore locationStore,
            DelayClassifier delayClassifier,
            DbClock dbClock,
            JdbcTemplate jdbc,
            AppProperties properties,
            ObjectMapper objectMapper
    ) {
        this.orderRepository = orderRepository;
        this.locationStore = locationStore;
        this.delayClassifier = delayClassifier;
        this.dbClock = dbClock;
        this.jdbc = jdbc;
        this.supportProps = properties.support();
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public SupportAnswer ask(UUID orderId, String question) {
        List<String> toolsUsed = new ArrayList<>();

        OrderDtos.OrderResponse order = orderId == null ? null : orderRepository.findById(orderId).orElse(null);
        List<OrderDtos.OrderTimelineEntry> timeline = order == null ? List.of() : orderRepository.findTimeline(order.id());
        DelayReason delayReason = delayClassifier.classify(order, timeline, dbClock.now());

        if (isLlmConfigured() && orderId != null) {
            try {
                String llmAnswer = runToolCallingLoop(orderId, question, toolsUsed);
                return new SupportAnswer(
                        llmAnswer,
                        order == null ? null : order.status().name(),
                        delayReason.name(),
                        List.copyOf(toolsUsed)
                );
            } catch (Exception ex) {
                log.warn("LLM tool-calling support failed, using grounded DB fallback: {}", ex.getMessage());
            }
        }

        // Grounded deterministic fallback using all relevant read-only DB/Redis tools.
        Map<String, Object> statusData = null;
        Map<String, Object> riderData = null;
        if (orderId != null) {
            statusData = executeTool("get_order_status", orderId, toolsUsed);
            executeTool("get_order_timeline", orderId, toolsUsed);
            riderData = executeTool("get_rider_info", orderId, toolsUsed);
        }

        String answer = buildDeterministicAnswer(order, delayReason, statusData, riderData);
        return new SupportAnswer(
                answer,
                order == null ? null : order.status().name(),
                delayReason.name(),
                List.copyOf(toolsUsed)
        );
    }

    private String runToolCallingLoop(UUID defaultOrderId, String question, List<String> toolsUsed) throws Exception {
        String baseUrl = supportProps.llmBaseUrl().replaceAll("/+$", "");
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of(
                "role", "system",
                "content", "You are Tomato Live support. Use the provided read-only tools to inspect the order, timeline, and rider before answering concisely."
        ));
        messages.add(Map.of(
                "role", "user",
                "content", "Order ID: " + defaultOrderId + "\nQuestion: " + question
        ));

        List<Map<String, Object>> tools = toolDefinitions();

        for (int iter = 0; iter < MAX_TOOL_ITERATIONS; iter++) {
            Map<String, Object> bodyMap = new LinkedHashMap<>();
            bodyMap.put("model", supportProps.llmModel());
            bodyMap.put("messages", messages);
            bodyMap.put("tools", tools);
            bodyMap.put("tool_choice", "auto");
            bodyMap.put("temperature", 0.2);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + supportProps.llmApiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(bodyMap)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("LLM returned HTTP " + response.statusCode());
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode messageNode = root.path("choices").path(0).path("message");
            JsonNode toolCalls = messageNode.get("tool_calls");

            if (toolCalls == null || !toolCalls.isArray() || toolCalls.isEmpty()) {
                return messageNode.path("content").asText("No response from assistant.");
            }

            // Record assistant tool_calls message
            messages.add(objectMapper.convertValue(messageNode, Map.class));

            for (JsonNode toolCall : toolCalls) {
                String toolCallId = toolCall.path("id").asText();
                String toolName = toolCall.path("function").path("name").asText();
                String argsJson = toolCall.path("function").path("arguments").asText("{}");

                UUID targetOrderId = parseOrderId(argsJson, defaultOrderId);
                Map<String, Object> toolResult = executeTool(toolName, targetOrderId, toolsUsed);

                messages.add(Map.of(
                        "role", "tool",
                        "tool_call_id", toolCallId,
                        "content", objectMapper.writeValueAsString(toolResult)
                ));
            }
        }

        throw new IllegalStateException("Exceeded maximum tool-calling iterations");
    }

    private UUID parseOrderId(String argsJson, UUID fallback) {
        try {
            JsonNode args = objectMapper.readTree(argsJson);
            String raw = args.path("orderId").asText(args.path("order_id").asText(""));
            if (!raw.isBlank()) {
                return UUID.fromString(raw);
            }
        } catch (Exception ignored) {
            // fallback to provided orderId
        }
        return fallback;
    }

    private Map<String, Object> executeTool(String toolName, UUID orderId, List<String> toolsUsed) {
        toolsUsed.add(toolName);
        return switch (toolName) {
            case "get_order_status" -> getOrderStatusTool(orderId);
            case "get_order_timeline" -> getOrderTimelineTool(orderId);
            case "get_rider_info" -> getRiderInfoTool(orderId);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    private Map<String, Object> getOrderStatusTool(UUID orderId) {
        Optional<OrderDtos.OrderResponse> orderOpt = orderRepository.findById(orderId);
        if (orderOpt.isEmpty()) {
            return Map.of("found", false, "orderId", orderId.toString());
        }
        OrderDtos.OrderResponse order = orderOpt.get();
        List<OrderDtos.OrderTimelineEntry> timeline = orderRepository.findTimeline(orderId);
        DelayReason delay = delayClassifier.classify(order, timeline, dbClock.now());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("orderId", order.id().toString());
        out.put("status", order.status().name());
        out.put("payment_status", order.paymentStatus().name());
        out.put("delay_reason", delay.name());
        out.put("total", order.total().toPlainString());
        out.put("riderId", order.riderId() == null ? null : order.riderId().toString());
        return out;
    }

    private Map<String, Object> getOrderTimelineTool(UUID orderId) {
        List<OrderDtos.OrderTimelineEntry> entries = orderRepository.findTimeline(orderId);
        List<Map<String, Object>> events = entries.stream()
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("from", e.fromStatus());
                    m.put("to", e.toStatus());
                    m.put("note", e.note());
                    m.put("at", e.createdAt() == null ? null : e.createdAt().toString());
                    return m;
                })
                .toList();
        return Map.of("orderId", orderId.toString(), "events", events);
    }

    private Map<String, Object> getRiderInfoTool(UUID orderId) {
        Optional<OrderDtos.OrderResponse> orderOpt = orderRepository.findById(orderId);
        if (orderOpt.isEmpty() || orderOpt.get().riderId() == null) {
            return Map.of("assigned", false);
        }
        UUID riderId = orderOpt.get().riderId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assigned", true);
        out.put("riderId", riderId.toString());

        jdbc.query("SELECT display_name, status, active_load, capacity FROM riders WHERE id = ?", rs -> {
            out.put("name", rs.getString("display_name"));
            out.put("status", rs.getString("status"));
            out.put("active_load", rs.getInt("active_load"));
            out.put("capacity", rs.getInt("capacity"));
        }, riderId);

        locationStore.getLocation(riderId).ifPresent(loc -> {
            out.put("lat", loc.lat());
            out.put("lng", loc.lng());
        });
        return out;
    }

    private List<Map<String, Object>> toolDefinitions() {
        return List.of(
                functionTool("get_order_status", "Fetch current order status, payment status, total, and delay reason"),
                functionTool("get_order_timeline", "Fetch chronological status transition history for an order"),
                functionTool("get_rider_info", "Fetch assigned rider details and latest Redis GPS location for an order")
        );
    }

    private Map<String, Object> functionTool(String name, String description) {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", name,
                        "description", description,
                        "parameters", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "orderId", Map.of("type", "string", "description", "UUID of the order")
                                ),
                                "required", List.of("orderId")
                        )
                )
        );
    }

    private boolean isLlmConfigured() {
        return supportProps.llmBaseUrl() != null && !supportProps.llmBaseUrl().isBlank()
                && supportProps.llmApiKey() != null && !supportProps.llmApiKey().isBlank()
                && supportProps.llmModel() != null && !supportProps.llmModel().isBlank();
    }

    private String buildDeterministicAnswer(
            OrderDtos.OrderResponse order,
            DelayReason delayReason,
            Map<String, Object> statusData,
            Map<String, Object> riderData
    ) {
        if (order == null) {
            return "Order not found. Please provide a valid orderId so I can check live status, timeline, and rider details.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(order.id())
                .append(" is currently ").append(order.status())
                .append(" (payment: ").append(order.paymentStatus())
                .append(", delay: ").append(delayReason).append(").");

        if (riderData != null && Boolean.TRUE.equals(riderData.get("assigned"))) {
            sb.append(" Assigned rider: ").append(riderData.getOrDefault("name", riderData.get("riderId"))).append(".");
            if (riderData.containsKey("lat") && riderData.containsKey("lng")) {
                sb.append(" Last GPS: (").append(riderData.get("lat")).append(", ").append(riderData.get("lng")).append(").");
            }
        } else if (delayReason == DelayReason.NO_RIDER_AVAILABLE) {
            sb.append(" No rider is currently available nearby; dispatch is retrying with a widening radius.");
        }
        return sb.toString();
    }
}
