package com.jiejie.fahuo.app.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.jiejie.fahuo.app.service.WarehouseAllocationPlanner.*;
import static org.junit.jupiter.api.Assertions.*;

class WarehouseAllocationPlannerTest {
    @Test
    void prefersOneWarehouseEvenWhenFirstWarehouseCouldPartiallyFulfill() {
        Plan plan = plan(Map.of(10L, 2L, 20L, 1L), List.of(
                new Stock(1, 10, 1), new Stock(2, 10, 3), new Stock(2, 20, 1)));
        assertTrue(plan.fulfillable());
        assertTrue(plan.singleWarehouse());
        assertEquals(List.of(new Allocation(2, 10, 2), new Allocation(2, 20, 1)), plan.allocations());
    }

    @Test
    void splitsSkuAndDifferentItemsAcrossWarehousesInConfiguredOrder() {
        Plan plan = plan(Map.of(10L, 3L, 20L, 1L), List.of(
                new Stock(9, 10, 2), new Stock(3, 10, 5), new Stock(3, 20, 1),
                new Stock(7, 20, 1)));
        // Warehouse 3 alone could fill the order, so force an actual split.
        assertTrue(plan.singleWarehouse());
        Plan split = plan(Map.of(10L, 8L, 20L, 1L), List.of(
                new Stock(9, 10, 2), new Stock(3, 10, 5), new Stock(7, 10, 1),
                new Stock(7, 20, 1)));
        assertTrue(split.fulfillable());
        assertFalse(split.singleWarehouse());
        assertEquals(List.of(new Allocation(9, 10, 2), new Allocation(3, 10, 5),
                new Allocation(7, 10, 1), new Allocation(7, 20, 1)), split.allocations());
    }

    @Test
    void shortageProducesNoPartialAllocation() {
        Plan plan = plan(Map.of(10L, 4L, 20L, 1L), List.of(new Stock(1, 10, 2),
                new Stock(2, 10, 1), new Stock(2, 20, 1)));
        assertFalse(plan.fulfillable());
        assertFalse(plan.singleWarehouse());
        assertEquals(Map.of(10L, 1L), plan.shortages());
        assertTrue(plan.allocations().isEmpty());
    }

    @Test
    void rejectsDuplicateStockAndInvalidQuantity() {
        assertThrows(IllegalArgumentException.class, () -> plan(Map.of(10L, 2L),
                List.of(new Stock(1, 10, 1), new Stock(1, 10, 1))));
        assertThrows(IllegalArgumentException.class, () -> plan(Map.of(10L, 0L), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Stock(1, 10, -1));
    }

    @Test
    void emptyCartAndEmptyStockCannotBeFulfilled() {
        assertFalse(plan(Map.of(), List.of()).fulfillable());
        assertEquals(Map.of(10L, 1L), plan(Map.of(10L, 1L), List.of()).shortages());
    }
}
