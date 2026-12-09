package com.jiejie.fahuo.app.service;

import java.util.Collection;
import java.util.List;

/** Pure status aggregation for package-level and order-level fulfillment. */
public final class PackageFulfillmentStatus {
    private PackageFulfillmentStatus() {}

    public static String fulfillment(Collection<String> statuses) {
        List<String> active = active(statuses);
        if (active.isEmpty()) return "CANCELLED";
        long signed = active.stream().filter("SIGNED"::equals).count();
        long shipped = active.stream().filter(s -> "SHIPPED".equals(s) || "SIGNED".equals(s)).count();
        if (signed == active.size()) return "SIGNED";
        if (shipped == active.size()) return "SHIPPED";
        if (signed > 0) return "PARTIALLY_SIGNED";
        if (shipped > 0) return "PARTIALLY_SHIPPED";
        if (active.stream().allMatch("PACKED"::equals)) return "PACKED";
        if (active.stream().anyMatch("PICKING"::equals)) return "PICKING";
        return "WAITING";
    }

    public static String order(Collection<String> statuses) {
        List<String> active = active(statuses);
        if (active.isEmpty()) return "UNFULFILLED";
        long signed = active.stream().filter("SIGNED"::equals).count();
        long shipped = active.stream().filter(s -> "SHIPPED".equals(s) || "SIGNED".equals(s)).count();
        if (signed == active.size()) return "SIGNED";
        if (shipped == active.size()) return "SHIPPED";
        if (signed > 0) return "PARTIALLY_SIGNED";
        if (shipped > 0) return "PARTIALLY_SHIPPED";
        return "UNFULFILLED";
    }

    private static List<String> active(Collection<String> statuses) {
        if (statuses == null) return List.of();
        return statuses.stream().filter(s -> s != null && !"CANCELLED".equals(s)).toList();
    }
}
