package com.triprush.spike.offer.internal.adapter.out.http;

import com.triprush.spike.offer.internal.domain.TotalPrice;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Spike validator for PROJECT_PLAN 5.4 response bodies. Any violation rejects the whole response. */
final class SupplierContract {
    static final int MAX_BODY = 256 * 1024;
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    enum Result { AVAILABLE, SOLD_OUT, RATE_REMOVED }

    record Request(String supplierStayId, String checkIn, String checkOut, int guests, String roomId, String rateId) {}

    static final class Violation extends RuntimeException {
        Violation(String reason) {
            super(reason);
        }
    }

    private SupplierContract() {
    }

    private static JsonNode parse(byte[] body) {
        if (body.length > MAX_BODY) {
            throw new Violation("body_too_large");
        }
        try {
            JsonNode node = JSON.readTree(new String(body, StandardCharsets.UTF_8));
            if (node == null || !node.isObject()) {
                throw new Violation("not_object");
            }
            return node;
        } catch (tools.jackson.core.JacksonException e) {
            throw new Violation("malformed_or_duplicate:" + e.getClass().getSimpleName());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            throw new Violation("string_required:" + field);
        }
        return value.stringValue();
    }

    private static void common(JsonNode body, Request request) {
        JsonNode guests = body.get("guests");
        if (!request.supplierStayId().equals(text(body, "supplierStayId"))
                || !request.checkIn().equals(text(body, "checkIn")) || !request.checkOut().equals(text(body, "checkOut"))
                || guests == null || !guests.isIntegralNumber() || guests.intValue() != request.guests()) {
            throw new Violation("condition_mismatch");
        }
    }

    private static boolean available(JsonNode node) {
        JsonNode value = node.get("available");
        if (value == null || !value.isBoolean()) {
            throw new Violation("available_required");
        }
        boolean available = value.booleanValue();
        JsonNode price = node.get("price");
        if (available) {
            if (price == null || !price.isObject()) {
                throw new Violation("price_required");
            }
            try {
                TotalPrice.parse(text(price, "amount"), text(price, "currency"), text(price, "basis"));
            } catch (IllegalArgumentException e) {
                throw new Violation("price_invalid:" + e.getMessage());
            }
        } else if (price != null) {
            throw new Violation("price_on_unavailable");
        }
        return available;
    }

    static Result offers(byte[] raw, Request request) {
        JsonNode body = parse(raw);
        common(body, request);
        String status = text(body, "status");
        JsonNode rooms = body.get("rooms");
        if (rooms == null || !rooms.isArray() || rooms.size() > 32) {
            throw new Violation("rooms");
        }
        Set<String> roomIds = new HashSet<>();
        int rates = 0;
        int sellable = 0;
        for (JsonNode room : rooms) {
            String roomId = text(room, "roomId");
            if (!ID.matcher(roomId).matches() || !roomIds.add(roomId)) {
                throw new Violation("room_id");
            }
            JsonNode roomRates = room.get("rates");
            if (roomRates == null || !roomRates.isArray() || roomRates.isEmpty() || roomRates.size() > 16) {
                throw new Violation("rates");
            }
            Set<String> rateIds = new HashSet<>();
            for (JsonNode rate : roomRates) {
                String rateId = text(rate, "rateId");
                if (!ID.matcher(rateId).matches() || !rateIds.add(rateId) || ++rates > 512) {
                    throw new Violation("rate_id");
                }
                sellable += available(rate) ? 1 : 0;
            }
        }
        return switch (status) {
            case "AVAILABLE" -> {
                if (sellable == 0) {
                    throw new Violation("available_without_sellable_rate");
                }
                yield Result.AVAILABLE;
            }
            case "NO_INVENTORY" -> {
                if (sellable > 0) {
                    throw new Violation("no_inventory_with_sellable_rate");
                }
                yield Result.SOLD_OUT;
            }
            default -> throw new Violation("status");
        };
    }

    static Result recheck(byte[] raw, Request request) {
        JsonNode body = parse(raw);
        common(body, request);
        if (!request.roomId().equals(text(body, "roomId")) || !request.rateId().equals(text(body, "rateId"))) {
            throw new Violation("selection_mismatch");
        }
        boolean available = available(body);
        return switch (text(body, "status")) {
            case "AVAILABLE" -> {
                if (!available) {
                    throw new Violation("available_flag");
                }
                yield Result.AVAILABLE;
            }
            case "NO_INVENTORY", "RATE_REMOVED" -> {
                if (available) {
                    throw new Violation("available_flag");
                }
                yield "RATE_REMOVED".equals(text(body, "status")) ? Result.RATE_REMOVED : Result.SOLD_OUT;
            }
            default -> throw new Violation("status");
        };
    }
}
