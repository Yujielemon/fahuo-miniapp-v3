package com.jiejie.fahuo.app.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Pure inventory allocation for one order. The caller supplies available stock
 * (on-hand minus reserved) from active warehouses belonging to one merchant.
 * Warehouses must be supplied in configured priority order.
 *
 * Prefer the first warehouse that can fulfill the entire order. Otherwise allocate
 * across warehouses in priority order, including splitting a single SKU if necessary.
 * Never return a partial allocation when the entire demand cannot be satisfied.
 * This class does not reserve inventory or authorize checkout.
 */
public final class WarehouseAllocationPlanner {
    private WarehouseAllocationPlanner() {}

    public record Stock(long warehouseId, long skuId, long available) {
        public Stock {
            if (warehouseId <= 0 || skuId <= 0 || available < 0) {
                throw new IllegalArgumentException("Invalid warehouse stock");
            }
        }
    }

    public record Allocation(long warehouseId, long skuId, long quantity) {}

    public record Plan(boolean fulfillable, List<Allocation> allocations, Map<Long, Long> shortages) {
        public Plan {
            allocations = List.copyOf(allocations);
            shortages = Collections.unmodifiableMap(new LinkedHashMap<>(shortages));
        }
        public boolean singleWarehouse() {
            return fulfillable && !allocations.isEmpty()
                    && allocations.stream().map(Allocation::warehouseId).distinct().count() == 1;
        }
    }

    public static Plan plan(Map<Long, Long> demand, List<Stock> stock) {
        Objects.requireNonNull(demand, "demand");
        Objects.requireNonNull(stock, "stock");
        Map<Long, Long> required = new TreeMap<>();
        demand.forEach((sku, quantity) -> {
            if (sku == null || sku <= 0 || quantity == null || quantity <= 0) {
                throw new IllegalArgumentException("Invalid SKU demand");
            }
            required.put(sku, quantity);
        });
        if (required.isEmpty()) return new Plan(false, List.of(), Map.of());

        Map<Long, Map<Long, Long>> byWarehouse = new LinkedHashMap<>();
        for (Stock row : stock) {
            Objects.requireNonNull(row, "stock row");
            Map<Long, Long> quantities = byWarehouse.computeIfAbsent(
                    row.warehouseId(), ignored -> new LinkedHashMap<>());
            if (quantities.putIfAbsent(row.skuId(), row.available()) != null) {
                throw new IllegalArgumentException("Duplicate warehouse/SKU stock row");
            }
        }

        for (var warehouse : byWarehouse.entrySet()) {
            boolean enough = required.entrySet().stream().allMatch(item ->
                    warehouse.getValue().getOrDefault(item.getKey(), 0L) >= item.getValue());
            if (enough) {
                List<Allocation> allocations = new ArrayList<>();
                required.forEach((sku, quantity) ->
                        allocations.add(new Allocation(warehouse.getKey(), sku, quantity)));
                return new Plan(true, allocations, Map.of());
            }
        }

        Map<Long, Long> remaining = new TreeMap<>(required);
        List<Allocation> allocations = new ArrayList<>();
        for (var warehouse : byWarehouse.entrySet()) {
            for (var item : remaining.entrySet()) {
                long allocated = Math.min(item.getValue(),
                        warehouse.getValue().getOrDefault(item.getKey(), 0L));
                if (allocated > 0) {
                    allocations.add(new Allocation(warehouse.getKey(), item.getKey(), allocated));
                    item.setValue(item.getValue() - allocated);
                }
            }
        }
        remaining.values().removeIf(quantity -> quantity == 0);
        return remaining.isEmpty() ? new Plan(true, allocations, Map.of())
                : new Plan(false, List.of(), remaining);
    }
}
