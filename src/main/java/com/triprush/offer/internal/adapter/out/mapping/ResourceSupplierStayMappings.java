package com.triprush.offer.internal.adapter.out.mapping;

import com.triprush.offer.Selection;
import com.triprush.offer.internal.application.SupplierStayMappings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.io.Resource;

/**
 * Fixed stayId → supplierStayId mapping loaded once from a CSV resource ({@code stayId,supplierStayId}, '#' comments).
 * The two IDs are not convertible; an invalid or duplicate line fails startup instead of being skipped.
 */
public final class ResourceSupplierStayMappings implements SupplierStayMappings {
    private final Map<Long, String> mappings;

    private ResourceSupplierStayMappings(Map<Long, String> mappings) {
        this.mappings = Map.copyOf(mappings);
    }

    public static ResourceSupplierStayMappings load(Resource resource) throws IOException {
        Map<Long, String> mappings = new HashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            int number = 0;
            while ((line = in.readLine()) != null) {
                number++;
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split(",", -1);
                long stayId;
                try {
                    stayId = parts.length == 2 ? Long.parseLong(parts[0]) : -1;
                } catch (NumberFormatException e) {
                    stayId = -1;
                }
                if (stayId <= 0 || !Selection.isValidId(parts[1]) || mappings.putIfAbsent(stayId, parts[1]) != null) {
                    throw new IllegalStateException("invalid supplier mapping at line " + number);
                }
            }
        }
        return new ResourceSupplierStayMappings(mappings);
    }

    public int size() {
        return mappings.size();
    }

    @Override
    public Optional<String> supplierStayId(long stayId) {
        return Optional.ofNullable(mappings.get(stayId));
    }
}
