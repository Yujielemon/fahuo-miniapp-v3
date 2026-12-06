package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatBillGateway.VerifiedBill;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;

public final class WechatTradeBillParser {
    private WechatTradeBillParser(){}
    public record Entry(String appId,String merchantId,String type,String rowType,String tradeNo,String transactionId,
                        String refundNo,String refundId,String status,String currency,BigDecimal amount){}
    public static List<Entry> parse(VerifiedBill bill,LocalDate date){
        try {
            if(bill==null || bill.bytes()==null || bill.bytes().length>20*1024*1024
                    || bill.sha1()==null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bill.bytes())).equalsIgnoreCase(bill.sha1()))
                throw new IllegalArgumentException("账单摘要校验失败");
            String raw=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bill.bytes())).toString();
            if(raw.startsWith("\uFEFF"))raw=raw.substring(1);
            List<String> lines=raw.lines().toList();
            if(lines.size()<3 || lines.size()>100003)throw new IllegalArgumentException("账单行数无效");
            Map<String,Integer> h=header(lines.get(0));
            for(String key:List.of("交易时间","公众账号ID","商户号","微信订单号","商户订单号","交易类型","交易状态","货币种类","微信退款单号","商户退款单号","退款状态","订单金额","申请退款金额","应结订单金额","退款金额","充值券退款金额","手续费"))
                if(!h.containsKey(key))throw new IllegalArgumentException("不支持的账单表头");
            List<Entry> result=new ArrayList<>();
            BigDecimal payments=BigDecimal.ZERO,refunds=BigDecimal.ZERO,settle=BigDecimal.ZERO,refundSettle=BigDecimal.ZERO,coupons=BigDecimal.ZERO,fees=BigDecimal.ZERO;
            int summary=-1;
            for(int i=1;i<lines.size();i++){
                String line=lines.get(i);
                if(line.startsWith("总交易单数,")){summary=i;break;}
                String[] v=values(line);
                if(v.length!=h.size())throw new IllegalArgumentException("账单字段数不符");
                String time=get(h,v,"交易时间");
                if(time.length()<10 || !date.equals(LocalDate.parse(time.substring(0,10))))throw new IllegalArgumentException("账单日期不符");
                String state=get(h,v,"交易状态");
                if(!Set.of("SUCCESS","REFUND","REVOKED").contains(state))throw new IllegalArgumentException("未知交易类型");
                boolean pay=state.equals("SUCCESS");
                if(get(h,v,"商户订单号").isBlank() || get(h,v,"微信订单号").isBlank() || (!pay && (get(h,v,"商户退款单号").isBlank() || "0".equals(get(h,v,"商户退款单号")))))throw new IllegalArgumentException("账单单号缺失");
                BigDecimal p=money(get(h,v,"订单金额")),r=money(get(h,v,"申请退款金额"));
                if(p.signum()<0||r.signum()<0||(pay&&r.signum()!=0)||(!pay&&p.signum()!=0))throw new IllegalArgumentException("账单金额无效");
                payments=payments.add(p);refunds=refunds.add(r);
                settle=settle.add(money(get(h,v,"应结订单金额")));refundSettle=refundSettle.add(money(get(h,v,"退款金额")));
                coupons=coupons.add(money(get(h,v,"充值券退款金额")));fees=fees.add(money(get(h,v,"手续费")));
                result.add(new Entry(get(h,v,"公众账号ID"),get(h,v,"商户号"),get(h,v,"交易类型"),state,
                        identifier(get(h,v,"商户订单号")),identifier(get(h,v,"微信订单号")),
                        identifier(get(h,v,"商户退款单号")),identifier(get(h,v,"微信退款单号")),
                        pay?"SUCCESS":state.equals("REVOKED")?"REVOKED":get(h,v,"退款状态"),
                        get(h,v,"货币种类"),pay?p:r));
            }
            if(summary<0 || summary!=lines.size()-2)throw new IllegalArgumentException("账单汇总缺失");
            Map<String,Integer> sh=header(lines.get(summary));String[] sv=values(lines.get(summary+1));
            if(sv.length!=sh.size() || Integer.parseInt(get(sh,sv,"总交易单数"))!=result.size()
                    || payments.compareTo(money(get(sh,sv,"订单总金额")))!=0
                    || refunds.compareTo(money(get(sh,sv,"申请退款总金额")))!=0
                    || settle.compareTo(money(get(sh,sv,"应结订单总金额")))!=0
                    || refundSettle.compareTo(money(get(sh,sv,"退款总金额")))!=0
                    || coupons.compareTo(money(get(sh,sv,"充值券退款总金额")))!=0
                    || fees.compareTo(money(get(sh,sv,"手续费总金额")))!=0)
                throw new IllegalArgumentException("账单汇总不一致");
            return List.copyOf(result);
        }catch(Exception e){throw new IllegalArgumentException("微信账单格式或完整性校验失败",e);}
    }
    private static Map<String,Integer> header(String line){
        String[] a=line.split(",",-1);Map<String,Integer> h=new HashMap<>();
        for(int i=0;i<a.length;i++)if(h.put(a[i].trim(),i)!=null)throw new IllegalArgumentException("重复表头");
        return h;
    }
    private static String[] values(String line){
        String[] a=line.split(",",-1);
        for(int i=0;i<a.length;i++){if(!a[i].startsWith("`"))throw new IllegalArgumentException("账单字段前缀无效");a[i]=a[i].substring(1).trim();}
        return a;
    }
    private static String get(Map<String,Integer> h,String[] v,String key){
        Integer i=h.get(key);if(i==null)throw new IllegalArgumentException("账单字段缺失");return v[i];
    }
    private static String identifier(String s){if(s.length()>64)throw new IllegalArgumentException("账单编号过长");return s;}
    private static BigDecimal money(String s){
        if(!s.matches("-?[0-9]{1,16}(\\.[0-9]{1,2})?"))throw new IllegalArgumentException("账单金额格式无效");
        return new BigDecimal(s).setScale(2);
    }
}
