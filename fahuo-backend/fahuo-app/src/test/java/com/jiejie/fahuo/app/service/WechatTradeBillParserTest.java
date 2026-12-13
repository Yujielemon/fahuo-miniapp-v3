package com.jiejie.fahuo.app.service;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import com.jiejie.fahuo.app.wechat.WechatBillGateway.VerifiedBill;
import static org.junit.jupiter.api.Assertions.*;
import static com.jiejie.fahuo.app.service.TradeBillFixtures.*;
class WechatTradeBillParserTest {
    @Test void verifiesDigestAndSummaryAndDate(){
        LocalDate d=LocalDate.of(2026,12,1);
        String raw=header()+"\n"+row(d,"trade","txn",null,null,"SUCCESS","100.00")+"\n"+summary(1,"100.00","0.00");
        VerifiedBill b=verified(raw);
        assertEquals(1,WechatTradeBillParser.parse(b,d).size());
        assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(new VerifiedBill(b.bytes(),"0".repeat(40)),d));
        assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(verified(raw.replace("`1,`100.00","`2,`100.00")),d));
        assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(b,d.plusDays(1)));
        assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(verified(header()+"\n"),d));
    }
    @Test void parsesRefundAsRequestNotPayment(){
        LocalDate d=LocalDate.of(2026,12,1);
        var b=verified(header()+"\n"+row(d,"trade","txn","refund","wxrefund","PROCESSING","40.00")+"\n"+summary(1,"0.00","40.00"));
        var e=WechatTradeBillParser.parse(b,d).getFirst();
        assertEquals("REFUND",e.rowType());
        assertEquals("PROCESSING",e.status());
        assertEquals(new java.math.BigDecimal("40.00"),e.amount());
    }
}
