package com.KimZo2.Back.domain.study;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class RoomLayouts {
    private static final Logger log = LoggerFactory.getLogger(RoomLayouts.class);
    private static final Set<String> DIRECTIONS = Set.of("up", "down", "left", "right");
    public static final String FRIEND_SOLO_PREFIX = "club-solo-v1-";

    private final Map<String, RoomLayout> layouts;

    @Autowired
    public RoomLayouts(ObjectMapper mapper,
                       ResourceLoader resources,
                       @Value("${app.friend-room.layout-manifest:classpath:layouts/club-solo-v1.json}") String manifestLocation) {
        Map<String, RoomLayout> loaded = new LinkedHashMap<>();
        loaded.put(SchoolDesks.LAYOUT_ID, SchoolDesks.layout());
        if (manifestLocation != null && !manifestLocation.isBlank()) {
            Resource resource = resources.getResource(manifestLocation);
            if (resource.exists()) {
                try (InputStream in = resource.getInputStream()) {
                    loaded.putAll(parseManifest(in, mapper));
                } catch (IOException e) {
                    throw new IllegalStateException("Failed to load friend room layout manifest", e);
                }
            } else {
                log.info("Friend room layout manifest not present at {}; friend room layouts remain unloaded", manifestLocation);
            }
        }
        this.layouts = Map.copyOf(loaded);
    }

    public RoomLayouts(Map<String, RoomLayout> layouts) {
        Map<String, RoomLayout> merged = new LinkedHashMap<>();
        merged.put(SchoolDesks.LAYOUT_ID, SchoolDesks.layout());
        merged.putAll(layouts);
        this.layouts = Map.copyOf(merged);
    }

    public static String friendSoloLayoutId(int maxParticipants) {
        return FRIEND_SOLO_PREFIX + maxParticipants;
    }

    public RoomLayout schoolPublic() {
        return SchoolDesks.layout();
    }

    public Optional<RoomLayout> find(String layoutId) {
        if (layoutId == null || layoutId.isBlank()) return Optional.empty();
        return Optional.ofNullable(layouts.get(layoutId));
    }

    public RoomLayout require(String layoutId) {
        return find(layoutId).orElseThrow(() ->
                new IllegalStateException("Unknown or unloaded room layout: " + layoutId));
    }

    public boolean hasFriendSoloLayout(int maxParticipants) {
        return layouts.containsKey(friendSoloLayoutId(maxParticipants));
    }

    public static Map<String, RoomLayout> parseManifest(InputStream in, ObjectMapper mapper) throws IOException {
        JsonNode root = mapper.readTree(in);
        Map<String, RoomLayout> parsed = new LinkedHashMap<>();
        JsonNode container = root.has("layouts") ? root.get("layouts") : root;
        if (container.isArray()) {
            for (JsonNode node : container) {
                RoomLayout layout = parseLayoutNode(node);
                parsed.put(layout.layoutId(), layout);
            }
        } else if (container.isObject()) {
            var fields = container.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                JsonNode node = entry.getValue();
                if (!node.isObject()) continue;
                RoomLayout layout = parseLayoutNode(node, entry.getKey());
                parsed.put(layout.layoutId(), layout);
            }
        } else {
            throw new IllegalArgumentException("Unsupported layout manifest structure");
        }
        return parsed;
    }

    private static RoomLayout parseLayoutNode(JsonNode node) {
        return parseLayoutNode(node, null);
    }

    private static RoomLayout parseLayoutNode(JsonNode node, String fallbackId) {
        String id = textOr(node, "layoutId", fallbackId);
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Missing layoutId in manifest");
        }
        int capacity = node.has("capacity") ? node.get("capacity").asInt() : node.path("maxParticipants").asInt();
        double width = node.path("width").asDouble();
        double height = node.path("height").asDouble();
        if (capacity < 2 || capacity > 12 || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid capacity or dimensions for " + id);
        }
        JsonNode spawn = node.path("spawn");
        double spawnX = spawn.path("x").asDouble();
        double spawnY = spawn.path("y").asDouble();
        String spawnDir = textOr(spawn, "direction", "down");
        if (!DIRECTIONS.contains(spawnDir)) {
            throw new IllegalArgumentException("Invalid spawn direction for " + id);
        }
        double accessRadius = node.has("sitRange") ? node.get("sitRange").asDouble()
                : node.has("accessRadius") ? node.get("accessRadius").asDouble() : SchoolDesks.ACCESS_RADIUS;
        if (accessRadius <= 0 || !Double.isFinite(accessRadius)) {
            throw new IllegalArgumentException("Invalid accessRadius for " + id);
        }
        JsonNode seatsNode = node.path("seats");
        if (!seatsNode.isArray() || seatsNode.size() != capacity) {
            throw new IllegalArgumentException("Expected " + capacity + " seats for " + id);
        }
        Map<Integer, RoomLayout.SeatPoint> seats = new LinkedHashMap<>();
        for (JsonNode seatNode : seatsNode) {
            int seatId = seatNode.has("seatId") ? seatNode.get("seatId").asInt() : seatNode.path("id").asInt();
            if (seatId < 1 || seatId > capacity || seats.containsKey(seatId)) {
                throw new IllegalArgumentException("Invalid or duplicate seatId " + seatId + " in " + id);
            }
            double x = seatNode.path("x").asDouble();
            double y = seatNode.path("y").asDouble();
            double accessX = seatNode.has("ax") ? seatNode.get("ax").asDouble()
                    : seatNode.has("accessX") ? seatNode.get("accessX").asDouble() : x;
            double accessY = seatNode.has("ay") ? seatNode.get("ay").asDouble()
                    : seatNode.has("accessY") ? seatNode.get("accessY").asDouble() : y;
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(accessX) || !Double.isFinite(accessY)) {
                throw new IllegalArgumentException("Non-finite seat coordinate in " + id);
            }
            seats.put(seatId, new RoomLayout.SeatPoint(seatId, x, y, accessX, accessY));
        }
        return new RoomLayout(id, capacity, width, height, spawnX, spawnY, spawnDir, accessRadius, false, seats);
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        return node.has(field) && !node.get(field).isNull() ? node.get(field).asText() : fallback;
    }
}
