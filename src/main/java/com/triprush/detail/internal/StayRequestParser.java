package com.triprush.detail.internal;

import com.triprush.offer.Money;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Format and range checks done before any lookup (DOMAIN_RULES 숙박 조건, 금액). Past check-in needs the stay's time
 * zone and is judged later. Violations are reported in field order.
 */
final class StayRequestParser {
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern INTEGER = Pattern.compile("-?[0-9]{1,18}");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final int MAX_NIGHTS = 30;
    private static final int MAX_GUESTS = 8;

    record PriceCheckRequest(StayConditions conditions, Selection selection, Money displayedPrice) {
    }

    private StayRequestParser() {
    }

    static long stayId(String raw) {
        List<Violation> violations = new ArrayList<>();
        long id = stayId(raw, violations);
        throwIfAny(violations);
        return id;
    }

    static StayConditions conditions(String checkIn, String checkOut, String guests) {
        List<Violation> violations = new ArrayList<>();
        StayConditions conditions = conditions(checkIn, checkOut, guestsFromText(guests, violations), violations);
        throwIfAny(violations);
        return conditions;
    }

    static PriceCheckRequest priceCheck(byte[] body) {
        JsonNode root;
        try {
            root = body == null || body.length == 0 ? null : JSON.readTree(body);
        } catch (JacksonException e) {
            throw new InvalidRequestException(List.of(new Violation("body", "INVALID_FORMAT")));
        }
        if (root == null || !root.isObject()) {
            throw new InvalidRequestException(List.of(new Violation("body", "INVALID_FORMAT")));
        }
        List<Violation> violations = new ArrayList<>();
        String roomId = id(root, "roomId", violations);
        String rateId = id(root, "rateId", violations);
        String checkIn = text(root, "checkIn", violations);
        String checkOut = text(root, "checkOut", violations);
        Integer guests = null;
        JsonNode guestsNode = root.get("guests");
        if (guestsNode == null || guestsNode.isNull()) {
            violations.add(new Violation("guests", "REQUIRED"));
        } else if (!guestsNode.isIntegralNumber() || !guestsNode.canConvertToLong()) {
            violations.add(new Violation("guests", "INVALID_FORMAT"));
        } else {
            guests = guestsInRange(guestsNode.longValue(), violations);
        }
        StayConditions conditions = checkIn != null && checkOut != null
                ? conditions(checkIn, checkOut, guests, violations) : null;
        Money displayed = displayedPrice(root.get("displayedPrice"), violations);
        sortByField(violations);
        throwIfAny(violations);
        return new PriceCheckRequest(conditions, new Selection(roomId, rateId), displayed);
    }

    private static final List<String> FIELD_ORDER = List.of("stayId", "roomId", "rateId", "checkIn", "checkOut", "guests",
            "displayedPrice", "displayedPrice.amount", "displayedPrice.currency", "displayedPrice.basis");

    private static void sortByField(List<Violation> violations) {
        violations.sort(java.util.Comparator.comparingInt(v -> FIELD_ORDER.indexOf(v.field())));
    }

    private static long stayId(String raw, List<Violation> violations) {
        if (raw == null || !INTEGER.matcher(raw).matches()) {
            if (raw != null && raw.matches("-?[0-9]+")) {
                violations.add(new Violation("stayId", "OUT_OF_RANGE"));
            } else {
                violations.add(new Violation("stayId", "INVALID_FORMAT"));
            }
            return 0;
        }
        long id = Long.parseLong(raw);
        if (id < 1) {
            violations.add(new Violation("stayId", "OUT_OF_RANGE"));
        }
        return id;
    }

    private static Integer guestsFromText(String raw, List<Violation> violations) {
        if (raw == null || raw.isEmpty()) {
            violations.add(new Violation("guests", "REQUIRED"));
            return null;
        }
        if (!INTEGER.matcher(raw).matches()) {
            violations.add(new Violation("guests", "INVALID_FORMAT"));
            return null;
        }
        return guestsInRange(Long.parseLong(raw), violations);
    }

    private static Integer guestsInRange(long guests, List<Violation> violations) {
        if (guests < 1 || guests > MAX_GUESTS) {
            violations.add(new Violation("guests", "OUT_OF_RANGE"));
            return null;
        }
        return (int) guests;
    }

    /** Date violations are inserted before the guests violation to keep field order. */
    private static StayConditions conditions(String checkIn, String checkOut, Integer guests, List<Violation> violations) {
        List<Violation> dates = new ArrayList<>();
        LocalDate in = date("checkIn", checkIn, dates);
        LocalDate out = date("checkOut", checkOut, dates);
        if (in != null && out != null) {
            if (!out.isAfter(in)) {
                dates.add(new Violation("checkOut", "MUST_BE_AFTER_CHECK_IN"));
            } else if (ChronoUnit.DAYS.between(in, out) > MAX_NIGHTS) {
                dates.add(new Violation("checkOut", "STAY_TOO_LONG"));
            }
        }
        violations.addAll(0, dates);
        if (!dates.isEmpty() || guests == null) {
            return null;
        }
        return new StayConditions(in, out, guests);
    }

    private static LocalDate date(String field, String raw, List<Violation> violations) {
        if (raw == null || raw.isEmpty()) {
            violations.add(new Violation(field, "REQUIRED"));
            return null;
        }
        if (!DATE.matcher(raw).matches()) {
            violations.add(new Violation(field, "INVALID_FORMAT"));
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(raw, ISO);
            if (date.getYear() < 1) {
                violations.add(new Violation(field, "INVALID_FORMAT"));
                return null;
            }
            return date;
        } catch (DateTimeParseException e) {
            violations.add(new Violation(field, "INVALID_FORMAT"));
            return null;
        }
    }

    private static String text(JsonNode root, String field, List<Violation> violations) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            violations.add(new Violation(field, "REQUIRED"));
            return null;
        }
        if (!node.isString()) {
            violations.add(new Violation(field, "INVALID_FORMAT"));
            return null;
        }
        return node.stringValue();
    }

    private static String id(JsonNode root, String field, List<Violation> violations) {
        int before = violations.size();
        String value = text(root, field, violations);
        if (value != null && !Selection.isValidId(value)) {
            violations.add(new Violation(field, "INVALID_FORMAT"));
            return null;
        }
        return violations.size() == before ? value : null;
    }

    private static Money displayedPrice(JsonNode node, List<Violation> violations) {
        if (node == null || node.isNull()) {
            violations.add(new Violation("displayedPrice", "REQUIRED"));
            return null;
        }
        if (!node.isObject()) {
            violations.add(new Violation("displayedPrice", "INVALID_FORMAT"));
            return null;
        }
        String amount = stringOrNull(node.get("amount"));
        String currency = stringOrNull(node.get("currency"));
        String basis = stringOrNull(node.get("basis"));
        var problems = Money.problems(amount, currency, basis);
        if (problems.contains(Money.Problem.INVALID_AMOUNT)) {
            violations.add(new Violation("displayedPrice.amount", "INVALID_AMOUNT"));
        }
        if (problems.contains(Money.Problem.UNSUPPORTED_CURRENCY)) {
            violations.add(new Violation("displayedPrice.currency", "UNSUPPORTED_CURRENCY"));
        }
        if (problems.contains(Money.Problem.UNSUPPORTED_BASIS)) {
            violations.add(new Violation("displayedPrice.basis", "UNSUPPORTED_BASIS"));
        }
        return problems.isEmpty() ? Money.parse(amount, currency, basis) : null;
    }

    /** JSON numbers are not accepted as amounts (PROJECT_PLAN 5.4: amount is a string). */
    private static String stringOrNull(JsonNode node) {
        return node != null && node.isString() ? node.stringValue() : null;
    }

    private static void throwIfAny(List<Violation> violations) {
        if (!violations.isEmpty()) {
            throw new InvalidRequestException(violations);
        }
    }
}
