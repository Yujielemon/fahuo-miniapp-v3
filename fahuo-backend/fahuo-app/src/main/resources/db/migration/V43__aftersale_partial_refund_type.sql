-- V51 return P0: partially shipped orders refund only the unshipped part
-- through a dedicated aftersale case type. Whole-order refund of a
-- partially shipped order remains blocked in the service layer.
ALTER TABLE aftersale_case DROP CHECK ck_aftersale_type;
ALTER TABLE aftersale_case ADD CONSTRAINT ck_aftersale_type
    CHECK(case_type IN ('REFUND_ONLY','RETURN_REFUND','PARTIAL_REFUND'));
