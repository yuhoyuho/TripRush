package com.triprush.offer;

import java.util.regex.Pattern;

/** Room and rate chosen by the customer. IDs are opaque, case-sensitive strings (PROJECT_PLAN 5.4). */
public record Selection(String roomId, String rateId) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    public Selection {
        if (!isValidId(roomId) || !isValidId(rateId)) {
            throw new IllegalArgumentException("selection");
        }
    }

    public static boolean isValidId(String id) {
        return id != null && ID.matcher(id).matches();
    }
}
