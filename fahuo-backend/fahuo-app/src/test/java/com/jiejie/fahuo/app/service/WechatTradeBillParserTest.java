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

    @Test void badRowIsLocatedByLineAndFieldWithoutLeakingValues(){
        LocalDate d=LocalDate.of(2026,12,1);
        String raw=header()+"\n"+row(d,"trade-ok","txn-ok",null,null,"SUCCESS","10.00")
            +"\n"+row(d,"secret-trade-no","secret-txn",null,null,"SUCCESS","10.001")
            +"\n"+summary(2,"20.00","0.00");
        var ex=assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(verified(raw),d));
        String msg=String.valueOf(ex.getMessage())+" "+String.valueOf(ex.getCause()==null?null:ex.getCause().getMessage());
        assertTrue(msg.contains("line=3"),msg);
        assertTrue(msg.contains("订单金额"),msg);
        assertFalse(msg.contains("secret-trade-no"),msg);
        assertFalse(msg.contains("secret-txn"),msg);
    }
    @Test void summaryTailDifferenceNamesTheField(){
        LocalDate d=LocalDate.of(2026,12,1);
        String raw=header()+"\n"+row(d,"trade","txn",null,null,"SUCCESS","100.00")+"\n"+summary(1,"100.01","0.00");
        var ex=assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(verified(raw),d));
        String msg=String.valueOf(ex.getMessage())+" "+String.valueOf(ex.getCause()==null?null:ex.getCause().getMessage());
        assertTrue(msg.contains("订单总金额")||msg.contains("应结订单总金额"),msg);
    }
    @Test void crossDayAndMoneyBoundaries(){
        LocalDate d=LocalDate.of(2026,12,1);
        // 23:59:59 belongs to the bill date; next-day 00:00:00 does not.
        String ok=header()+"\n"+row(d,"t1","x1",null,null,"SUCCESS","0.01").replace(d+" 10:00:00",d+" 23:59:59")
            +"\n"+summary(1,"0.01","0.00");
        assertEquals(1,WechatTradeBillParser.parse(verified(ok),d).size());
        String next=header()+"\n"+row(d,"t1","x1",null,null,"SUCCESS","0.01").replace(d+" 10:00:00",d.plusDays(1)+" 00:00:00")
            +"\n"+summary(1,"0.01","0.00");
        assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(verified(next),d));
        // Zero and three-decimal amounts: 3dp rejected outright.
        String three=header()+"\n"+row(d,"t1","x1",null,null,"SUCCESS","1.234")+"\n"+summary(1,"1.23","0.00");
        assertThrows(IllegalArgumentException.class,()->WechatTradeBillParser.parse(verified(three),d));
    }

    @Test void refundRequestedAndSettledFieldsAreCarriedSeparately(){
        LocalDate d=LocalDate.of(2026,12,1);
        // 申请退款 100, 退款金额（到账）90, 充值券退款 10: neither side dropped.
        String refundRow="`"+d+" 11:00:00,`wx-payment-test,`1900000001,`txn,`trade,`JSAPI,`REFUND,`CNY,`wxrefund,`refund,`SUCCESS,`0.00,`100.00,`0.00,`90.00,`10.00,`0.00";
        String summary="总交易单数,应结订单总金额,退款总金额,充值券退款总金额,手续费总金额,订单总金额,申请退款总金额\n`1,`0.00,`90.00,`10.00,`0.00,`0.00,`100.00";
        var parsed=WechatTradeBillParser.parseBill(verified(header()+"\n"+refundRow+"\n"+summary),d);
        var e=parsed.entries().getFirst();
        assertEquals(new java.math.BigDecimal("100.00"),e.amount());
        assertEquals(new java.math.BigDecimal("90.00"),e.refundSettledAmount());
        assertEquals(new java.math.BigDecimal("10.00"),e.couponRefundAmount());
        assertEquals(new java.math.BigDecimal("100.00"),parsed.summary().refundRequestedAmount());
        assertEquals(new java.math.BigDecimal("90.00"),parsed.summary().refundSettledAmount());
        assertEquals(2,e.lineNumber());
    }
}
