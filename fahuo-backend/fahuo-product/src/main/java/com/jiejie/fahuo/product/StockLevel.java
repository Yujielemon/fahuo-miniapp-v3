package com.jiejie.fahuo.product;

/**
 * Consumer-facing stock tier (V7-028). Consumers only ever see the tier
 * (有货 / 库存紧张 / 已售罄), never the exact sellable quantity.
 *
 * The low-stock threshold defaults to {@link #DEFAULT_THRESHOLD}. A manual
 * threshold comes from the existing per-warehouse/SKU
 * {@code inventory.warning_qty} setting: when several enabled warehouses
 * hold the SKU, the smallest manually set value wins; when none is set
 * (never set, or cleared back to NULL in the admin warehouse page) the
 * default applies again. A manual value of 0 is a valid setting (the
 * admin page accepts non-negative integers), so any positive sellable
 * quantity is then IN_STOCK. The threshold is display-only: it never
 * changes inventory, reservation, purchase-limit or ordering rules.
 */
public enum StockLevel {
    IN_STOCK,
    LOW_STOCK,
    SOLD_OUT;

    public static final long DEFAULT_THRESHOLD = 20;

    public static StockLevel of(long availableQuantity, Long manualThreshold) {
        if (availableQuantity <= 0) return SOLD_OUT;
        long threshold = manualThreshold != null && manualThreshold >= 0
                ? manualThreshold : DEFAULT_THRESHOLD;
        return availableQuantity <= threshold ? LOW_STOCK : IN_STOCK;
    }
}
