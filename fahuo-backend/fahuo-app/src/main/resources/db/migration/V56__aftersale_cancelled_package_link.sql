-- B batch #2: structured, unique link from an aftersale case to the actual
-- unshipped packages cancelled for it. Previously the partial-refund restock
-- aggregated cancelled packages by joining order_fulfillment_event on
-- fulfillment_id plus a note LIKE '%售后单 #<id> %', so K cancelled packages
-- under one task each matched all K events (Cartesian product, quantities
-- multiplied by K) and historical manually-cancelled draft packages under
-- the same task were swept in. Approval now writes one link row per
-- cancelled package in the same transaction; a package can be claimed by
-- exactly one case (unique key), and restock aggregates through this table
-- only.
CREATE TABLE aftersale_cancelled_package (
    merchant_id BIGINT UNSIGNED NOT NULL,
    case_id BIGINT UNSIGNED NOT NULL,
    package_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(merchant_id,package_id),
    KEY idx_aftersale_cancelled_package_case(merchant_id,case_id,package_id),
    CONSTRAINT fk_aftersale_cancelled_package_case
        FOREIGN KEY(case_id) REFERENCES aftersale_case(id),
    CONSTRAINT fk_aftersale_cancelled_package_package
        FOREIGN KEY(merchant_id,fulfillment_id,package_id)
        REFERENCES logistics_package(merchant_id,fulfillment_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='售后案件实际取消的未发货包裹唯一关联（部分退款回库依据）';

-- Historical backfill, only where the package is uniquely provable: the
-- PACKAGE_CANCEL event note written by partial-refund approval is exactly
-- '[<order_no>/<package_no>] 部分发货退未发部分，售后单 #<case_id> ...'.
-- Require an exact prefix match (no LIKE wildcards), a PARTIAL_REFUND case
-- of the same merchant/order, a currently CANCELLED package, and exactly
-- one distinct case claiming the package. Anything ambiguous stays
-- unlinked; restock then refuses and routes to manual verification instead
-- of guessing.
INSERT INTO aftersale_cancelled_package
    (merchant_id,case_id,package_id,fulfillment_id,order_id,warehouse_id)
SELECT p.merchant_id,MIN(c.id),p.id,p.fulfillment_id,p.order_id,p.warehouse_id
FROM logistics_package p
JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
JOIN order_fulfillment_event e
  ON e.merchant_id=p.merchant_id
 AND e.fulfillment_id=p.fulfillment_id
 AND e.order_id=p.order_id
 AND e.action='PACKAGE_CANCEL'
 AND LEFT(e.note,CHAR_LENGTH(CONCAT('[',o.order_no,'/',p.package_no,'] ')))
     =CONCAT('[',o.order_no,'/',p.package_no,'] ')
JOIN aftersale_case c
  ON c.merchant_id=p.merchant_id
 AND c.order_id=p.order_id
 AND c.case_type='PARTIAL_REFUND'
 AND c.id=CASE WHEN LOCATE('售后单 #',e.note)>0
     THEN CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(e.note,'售后单 #',-1),' ',1) AS UNSIGNED)
     ELSE 0 END
WHERE p.status='CANCELLED'
GROUP BY p.merchant_id,p.id,p.fulfillment_id,p.order_id,p.warehouse_id
HAVING COUNT(DISTINCT c.id)=1;
