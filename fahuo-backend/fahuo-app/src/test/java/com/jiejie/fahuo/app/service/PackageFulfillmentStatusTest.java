package com.jiejie.fahuo.app.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PackageFulfillmentStatusTest {
    @Test
    void aggregatesWarehousePackageStates() {
        assertEquals("PACKED", PackageFulfillmentStatus.fulfillment(List.of("PACKED", "PACKED")));
        assertEquals("PARTIALLY_SHIPPED", PackageFulfillmentStatus.fulfillment(List.of("SHIPPED", "PACKED")));
        assertEquals("SHIPPED", PackageFulfillmentStatus.fulfillment(List.of("SHIPPED", "SIGNED")));
        assertEquals("PARTIALLY_SIGNED", PackageFulfillmentStatus.fulfillment(List.of("SIGNED", "SHIPPED", "PACKED")));
        assertEquals("SIGNED", PackageFulfillmentStatus.fulfillment(List.of("SIGNED", "SIGNED")));
        assertEquals("CANCELLED", PackageFulfillmentStatus.fulfillment(List.of("CANCELLED")));
    }

    @Test
    void aggregatesOrderAcrossWarehousesAndIgnoresCancelledDrafts() {
        assertEquals("UNFULFILLED", PackageFulfillmentStatus.order(List.of("PACKED", "CANCELLED")));
        assertEquals("PARTIALLY_SHIPPED", PackageFulfillmentStatus.order(List.of("SHIPPED", "PACKED")));
        assertEquals("SHIPPED", PackageFulfillmentStatus.order(List.of("SHIPPED", "SIGNED")));
        assertEquals("PARTIALLY_SIGNED", PackageFulfillmentStatus.order(List.of("SIGNED", "SHIPPED", "PACKED")));
        assertEquals("SIGNED", PackageFulfillmentStatus.order(List.of("SIGNED", "SIGNED")));
        assertEquals("UNFULFILLED", PackageFulfillmentStatus.order(List.of("CANCELLED")));
    }
}
