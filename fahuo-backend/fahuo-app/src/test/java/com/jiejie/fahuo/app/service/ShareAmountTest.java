package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ShareAmountTest {
    @Test
    void preservesExactCentsAndRejectsUnrepresentableAmounts() {
        assertEquals(1, ShareOrderService.validateAmount(new BigDecimal("0.01")).movePointRight(2).intValueExact());
        assertEquals(Integer.MAX_VALUE, ShareOrderService.validateAmount(new BigDecimal("21474836.47")).movePointRight(2).intValueExact());
        for (String value : new String[]{"0", "-1", "1.001", "21474836.48"})
            assertThrows(BusinessException.class, () -> ShareOrderService.validateAmount(new BigDecimal(value)));
    }
}
