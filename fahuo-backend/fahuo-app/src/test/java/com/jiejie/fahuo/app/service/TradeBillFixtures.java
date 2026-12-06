package com.jiejie.fahuo.app.service;
import com.jiejie.fahuo.app.wechat.WechatBillGateway.VerifiedBill;
import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
public final class TradeBillFixtures {
    private TradeBillFixtures(){}
    public static String header(){
        return "交易时间,公众账号ID,商户号,微信订单号,商户订单号,交易类型,交易状态,货币种类,微信退款单号,商户退款单号,退款状态,订单金额,申请退款金额,应结订单金额,退款金额,充值券退款金额,手续费";
    }
    public static String row(LocalDate d,String trade,String txn,String refund,String refundId,String state,String amount){
        boolean pay=refund==null;
        return "`"+d+" 10:00:00,`wx-payment-test,`1900000001,`"+txn+",`"+trade+",`JSAPI,`"+(pay?"SUCCESS":"REFUND")+",`CNY,`"+(pay?"0":refundId)+",`"+(pay?"0":refund)+",`"+(pay?"":state)+",`"+(pay?amount:"0.00")+",`"+(pay?"0.00":amount)+",`"+(pay?amount:"0.00")+",`"+(pay?"0.00":amount)+",`0.00,`0.00";
    }
    public static String summary(int count,String payment,String refund){
        return "总交易单数,应结订单总金额,退款总金额,充值券退款总金额,手续费总金额,订单总金额,申请退款总金额\n"
                +"`"+count+",`"+payment+",`"+refund+",`0.00,`0.00,`"+payment+",`"+refund;
    }
    public static VerifiedBill verified(String text){
        try{byte[] bytes=text.getBytes(StandardCharsets.UTF_8);return new VerifiedBill(bytes,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
}
