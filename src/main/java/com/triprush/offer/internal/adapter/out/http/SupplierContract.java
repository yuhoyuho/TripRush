package com.triprush.offer.internal.adapter.out.http;

import com.triprush.offer.Money;
import com.triprush.offer.OfferItem;
import com.triprush.offer.Selection;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierQuery;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PROJECT_PLAN 5.4 response contract. Any violation (missing/null/wrong type, duplicate key/room/rate, condition
 * mismatch, limits) rejects the whole response; undefined fields are ignored. Validated on the bounded body only.
 */
final class SupplierContract {
    static final int MAX_BODY = 256 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    static final class Violation extends RuntimeException {
        Violation(String reason) {
            super(reason, null, false, false);
        }
    }

    private SupplierContract() {
    }

    static OffersReply offers(byte[] raw, SupplierQuery query) {
        JsonNode body = parse(raw);
        common(body, query);
        String status = text(body, "status");
        JsonNode rooms = body.get("rooms");
        if (rooms == null || !rooms.isArray() || rooms.size() > 32) {
            throw new Violation("rooms");
        }
        Set<String> roomIds = new HashSet<>();
        List<OfferItem> sellable = new ArrayList<>();
        int rates = 0;
        for (JsonNode room : rooms) {
            String roomId = id(room, "roomId");
            if (!roomIds.add(roomId)) {
                throw new Violation("duplicate_room");
            }
            JsonNode roomRates = room.get("rates");
            if (roomRates == null || !roomRates.isArray() || roomRates.isEmpty() || roomRates.size() > 16) {
                throw new Violation("rates");
            }
            Set<String> rateIds = new HashSet<>();
            for (JsonNode rate : roomRates) {
                String rateId = id(rate, "rateId");
                if (!rateIds.add(rateId) || ++rates > 512) {
                    throw new Violation("rate_id");
                }
                Money price = availablePrice(rate);
                if (price != null) {
                    sellable.add(new OfferItem(roomId, rateId, price));
                }
            }
        }
        return switch (status) {
            case "AVAILABLE" -> {
                if (sellable.isEmpty()) {
                    throw new Violation("available_without_sellable_rate");
                }
                yield new OffersReply.Rooms(sellable);
            }
            case "NO_INVENTORY" -> {
                if (!sellable.isEmpty()) {
                    throw new Violation("no_inventory_with_sellable_rate");
                }
                yield new OffersReply.NoInventory();
            }
            default -> throw new Violation("status");
        };
    }

    static RecheckReply recheck(byte[] raw, SupplierQuery query, Selection selection) {
        JsonNode body = parse(raw);
        common(body, query);
        selection(body, selection);
        Money price = availablePrice(body);
        return switch (text(body, "status")) {
            case "AVAILABLE" -> {
                if (price == null) {
                    throw new Violation("available_flag");
                }
                yield new RecheckReply.Available(price);
            }
            case "NO_INVENTORY" -> soldOut(price, new RecheckReply.NoInventory());
            case "RATE_REMOVED" -> soldOut(price, new RecheckReply.RateRemoved());
            default -> throw new Violation("status");
        };
    }

    /** 400 INVALID_SELECTION counts as an input rejection only when it echoes the exact request. */
    static RecheckReply.InvalidSelection invalidSelection(byte[] raw, SupplierQuery query, Selection selection) {
        JsonNode body = parse(raw);
        if (!"INVALID_SELECTION".equals(text(body, "code"))) {
            throw new Violation("code");
        }
        common(body, query);
        selection(body, selection);
        return new RecheckReply.InvalidSelection();
    }

    private static RecheckReply soldOut(Money price, RecheckReply reply) {
        if (price != null) {
            throw new Violation("price_on_unavailable");
        }
        return reply;
    }

    private static JsonNode parse(byte[] raw) {
        if (raw.length > MAX_BODY) {
            throw new Violation("body_too_large");
        }
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || !node.isObject()) {
                throw new Violation("not_object");
            }
            return node;
        } catch (JacksonException e) {
            throw new Violation("malformed_or_duplicate");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            throw new Violation("string_required");
        }
        return value.stringValue();
    }

    private static String id(JsonNode node, String field) {
        String id = text(node, field);
        if (!Selection.isValidId(id)) {
            throw new Violation("id_format");
        }
        return id;
    }

    private static void common(JsonNode body, SupplierQuery query) {
        JsonNode guests = body.get("guests");
        if (!query.supplierStayId().equals(text(body, "supplierStayId"))
                || !query.conditions().checkIn().toString().equals(text(body, "checkIn"))
                || !query.conditions().checkOut().toString().equals(text(body, "checkOut"))
                || guests == null || !guests.isInt() || guests.intValue() != query.conditions().guests()) {
            throw new Violation("condition_mismatch");
        }
    }

    private static void selection(JsonNode body, Selection selection) {
        if (!selection.roomId().equals(text(body, "roomId")) || !selection.rateId().equals(text(body, "rateId"))) {
            throw new Violation("selection_mismatch");
        }
    }

    /** Price of a sellable rate, or null for a sold-out rate; price presence must match the flag. */
    private static Money availablePrice(JsonNode node) {
        JsonNode flag = node.get("available");
        if (flag == null || !flag.isBoolean()) {
            throw new Violation("available_required");
        }
        JsonNode price = node.get("price");
        if (!flag.booleanValue()) {
            if (price != null) {
                throw new Violation("price_on_unavailable");
            }
            return null;
        }
        if (price == null || !price.isObject()) {
            throw new Violation("price_required");
        }
        String amount = text(price, "amount");
        String currency = text(price, "currency");
        String basis = text(price, "basis");
        if (!Money.problems(amount, currency, basis).isEmpty()) {
            throw new Violation("price_invalid");
        }
        return Money.parse(amount, currency, basis);
    }
}
