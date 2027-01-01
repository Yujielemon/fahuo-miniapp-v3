package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatBillGateway.VerifiedBill;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

public final class WechatTradeBillParser {
    private WechatTradeBillParser(){}

    /**
     * One bill row. {@code amount} is 订单金额 for payments and 申请退款金额
     * (requested) for refunds. The settlement-side fields are carried
     * separately and never merged into {@code amount}: 应结订单金额
     * ({@code settleAmount}), 退款金额 ({@code refundSettledAmount}),
     * 充值券退款金额 ({@code couponRefundAmount}) and 手续费 ({@code feeAmount}).
     * Which of 申请/到账 is the cash truth is a business decision (V6-10);
     * the parser only refuses to silently drop either side.
     */
    public record Entry(String appId,String merchantId,String type,String rowType,String tradeNo,String transactionId,
                        String refundNo,String refundId,String status,String currency,BigDecimal amount,
                        BigDecimal settleAmount,BigDecimal refundSettledAmount,BigDecimal couponRefundAmount,
                        BigDecimal feeAmount,LocalDateTime tradeTime,int lineNumber){}

    /** Bill-level summary totals exactly as printed on the bill. */
    public record Summary(int count,BigDecimal paymentAmount,BigDecimal refundRequestedAmount,
                          BigDecimal settleAmount,BigDecimal refundSettledAmount,
                          BigDecimal couponRefundAmount,BigDecimal feeAmount){}
    public record ParsedBill(List<Entry> entries,Summary summary){}

    /**
     * A bad bill row (or summary) fails the whole bill (V6-06 protection is
     * kept: nothing is silently skipped), but the failure now locates the
     * row: 1-based file line, field name and reason code only. Raw values
     * (trade numbers, amounts, ids) are never copied into the message.
     */
    public static final class BillParseException extends IllegalArgumentException {
        private final int line;
        private final String field;
        private final String reason;
        BillParseException(int line,String field,String reason){
            super("微信账单校验失败 line="+line+" field="+field+" reason="+reason);
            this.line=line;this.field=field;this.reason=reason;
        }
        public int line(){return line;}
        public String field(){return field;}
        public String reason(){return reason;}
        /** Desensitized locator safe to persist and show in the admin UI. */
        public String locator(){return "line="+line+" field="+field+" reason="+reason;}
    }

    private static final DateTimeFormatter TRADE_TIME=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static List<Entry> parse(VerifiedBill bill,LocalDate date){
        return parseBill(bill,date).entries();
    }

    public static ParsedBill parseBill(VerifiedBill bill,LocalDate date){
        if(bill==null || bill.bytes()==null || bill.bytes().length>20*1024*1024
                || bill.sha1()==null || !sha1Matches(bill))
            throw new BillParseException(0,"账单摘要","DIGEST_MISMATCH");
        String raw;
        try{raw=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bill.bytes())).toString();}
        catch(Exception e){throw new BillParseException(0,"账单编码","NOT_UTF8");}
        if(raw.startsWith("\uFEFF"))raw=raw.substring(1);
        List<String> lines=raw.lines().toList();
        if(lines.size()<3 || lines.size()>100003)throw new BillParseException(0,"账单行数","LINE_COUNT_INVALID");
        Map<String,Integer> h=header(lines.get(0),1);
        for(String key:List.of("交易时间","公众账号ID","商户号","微信订单号","商户订单号","交易类型","交易状态","货币种类","微信退款单号","商户退款单号","退款状态","订单金额","申请退款金额","应结订单金额","退款金额","充值券退款金额","手续费"))
            if(!h.containsKey(key))throw new BillParseException(1,key,"HEADER_MISSING");
        List<Entry> result=new ArrayList<>();
        BigDecimal payments=BigDecimal.ZERO,refunds=BigDecimal.ZERO,settle=BigDecimal.ZERO,refundSettle=BigDecimal.ZERO,coupons=BigDecimal.ZERO,fees=BigDecimal.ZERO;
        int summary=-1;
        for(int i=1;i<lines.size();i++){
            int line=i+1;
            String text=lines.get(i);
            if(text.startsWith("总交易单数,")){summary=i;break;}
            String[] v=values(text,line);
            if(v.length!=h.size())throw new BillParseException(line,"字段数","FIELD_COUNT_MISMATCH");
            LocalDateTime tradeTime=tradeTime(get(h,v,"交易时间",line),line);
            // Bill dates are Asia/Shanghai calendar days: 23:59:59 belongs to
            // the bill date, next-day 00:00:00 belongs to the next bill and
            // must fail here rather than be silently re-attributed (V6-09).
            if(!date.equals(tradeTime.toLocalDate()))throw new BillParseException(line,"交易时间","DATE_MISMATCH");
            String state=get(h,v,"交易状态",line);
            if(!Set.of("SUCCESS","REFUND","REVOKED").contains(state))throw new BillParseException(line,"交易状态","UNKNOWN_STATE");
            boolean pay=state.equals("SUCCESS");
            if(get(h,v,"商户订单号",line).isBlank() || get(h,v,"微信订单号",line).isBlank()
                    || (!pay && (get(h,v,"商户退款单号",line).isBlank() || "0".equals(get(h,v,"商户退款单号",line)))))
                throw new BillParseException(line,pay?"商户订单号":"商户退款单号","IDENTIFIER_MISSING");
            BigDecimal p=money(get(h,v,"订单金额",line),line,"订单金额");
            BigDecimal r=money(get(h,v,"申请退款金额",line),line,"申请退款金额");
            BigDecimal settleAmount=money(get(h,v,"应结订单金额",line),line,"应结订单金额");
            BigDecimal refundSettled=money(get(h,v,"退款金额",line),line,"退款金额");
            BigDecimal coupon=money(get(h,v,"充值券退款金额",line),line,"充值券退款金额");
            BigDecimal fee=money(get(h,v,"手续费",line),line,"手续费");
            if(p.signum()<0)throw new BillParseException(line,"订单金额","NEGATIVE_AMOUNT");
            if(r.signum()<0)throw new BillParseException(line,"申请退款金额","NEGATIVE_AMOUNT");
            if(pay&&r.signum()!=0)throw new BillParseException(line,"申请退款金额","PAYMENT_ROW_WITH_REFUND_AMOUNT");
            if(!pay&&p.signum()!=0)throw new BillParseException(line,"订单金额","REFUND_ROW_WITH_PAYMENT_AMOUNT");
            if(settleAmount.signum()<0)throw new BillParseException(line,"应结订单金额","NEGATIVE_AMOUNT");
            if(refundSettled.signum()<0)throw new BillParseException(line,"退款金额","NEGATIVE_AMOUNT");
            if(coupon.signum()<0)throw new BillParseException(line,"充值券退款金额","NEGATIVE_AMOUNT");
            payments=payments.add(p);refunds=refunds.add(r);
            settle=settle.add(settleAmount);refundSettle=refundSettle.add(refundSettled);
            coupons=coupons.add(coupon);fees=fees.add(fee);
            result.add(new Entry(get(h,v,"公众账号ID",line),get(h,v,"商户号",line),get(h,v,"交易类型",line),state,
                    identifier(get(h,v,"商户订单号",line),line,"商户订单号"),
                    identifier(get(h,v,"微信订单号",line),line,"微信订单号"),
                    identifier(get(h,v,"商户退款单号",line),line,"商户退款单号"),
                    identifier(get(h,v,"微信退款单号",line),line,"微信退款单号"),
                    pay?"SUCCESS":state.equals("REVOKED")?"REVOKED":get(h,v,"退款状态",line),
                    get(h,v,"货币种类",line),pay?p:r,
                    settleAmount,refundSettled,coupon,fee,tradeTime,line));
        }
        if(summary<0 || summary!=lines.size()-2)
            throw new BillParseException(lines.size(),"账单汇总","SUMMARY_MISSING");
        int summaryLine=summary+2;
        Map<String,Integer> sh=header(lines.get(summary),summary+1);
        String[] sv=values(lines.get(summary+1),summaryLine);
        if(sv.length!=sh.size())throw new BillParseException(summaryLine,"字段数","FIELD_COUNT_MISMATCH");
        // Each summary field is checked on its own so a one-cent tail
        // difference names the field instead of failing anonymously (V6-28).
        int count;
        try{count=Integer.parseInt(get(sh,sv,"总交易单数",summaryLine));}
        catch(NumberFormatException e){throw new BillParseException(summaryLine,"总交易单数","COUNT_INVALID");}
        if(count!=result.size())throw new BillParseException(summaryLine,"总交易单数","SUMMARY_MISMATCH");
        checkSummary(summaryLine,"订单总金额",payments,get(sh,sv,"订单总金额",summaryLine));
        checkSummary(summaryLine,"申请退款总金额",refunds,get(sh,sv,"申请退款总金额",summaryLine));
        checkSummary(summaryLine,"应结订单总金额",settle,get(sh,sv,"应结订单总金额",summaryLine));
        checkSummary(summaryLine,"退款总金额",refundSettle,get(sh,sv,"退款总金额",summaryLine));
        checkSummary(summaryLine,"充值券退款总金额",coupons,get(sh,sv,"充值券退款总金额",summaryLine));
        checkSummary(summaryLine,"手续费总金额",fees,get(sh,sv,"手续费总金额",summaryLine));
        return new ParsedBill(List.copyOf(result),
                new Summary(count,payments,refunds,settle,refundSettle,coupons,fees));
    }
    private static boolean sha1Matches(VerifiedBill bill){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bill.bytes())).equalsIgnoreCase(bill.sha1());}
        catch(Exception e){return false;}
    }
    private static void checkSummary(int line,String field,BigDecimal computed,String printed){
        if(computed.compareTo(money(printed,line,field,20))!=0)
            throw new BillParseException(line,field,"SUMMARY_MISMATCH");
    }
    private static LocalDateTime tradeTime(String s,int line){
        try{return LocalDateTime.parse(s,TRADE_TIME);}
        catch(DateTimeParseException e){throw new BillParseException(line,"交易时间","TIME_FORMAT_INVALID");}
    }
    private static Map<String,Integer> header(String line,int lineNo){
        String[] a=line.split(",",-1);Map<String,Integer> h=new HashMap<>();
        for(int i=0;i<a.length;i++)if(h.put(a[i].trim(),i)!=null)throw new BillParseException(lineNo,a[i].trim(),"DUPLICATE_HEADER");
        return h;
    }
    private static String[] values(String line,int lineNo){
        String[] a=line.split(",",-1);
        for(int i=0;i<a.length;i++){
            if(!a[i].startsWith("`"))throw new BillParseException(lineNo,"字段前缀","FIELD_PREFIX_INVALID");
            a[i]=a[i].substring(1).trim();
        }
        return a;
    }
    private static String get(Map<String,Integer> h,String[] v,String key,int line){
        Integer i=h.get(key);if(i==null)throw new BillParseException(line,key,"FIELD_MISSING");return v[i];
    }
    private static String identifier(String s,int line,String field){
        if(s.length()>64)throw new BillParseException(line,field,"IDENTIFIER_TOO_LONG");return s;
    }
    private static BigDecimal money(String s,int line,String field){return money(s,line,field,16);}
    private static BigDecimal money(String s,int line,String field,int maxIntegerDigits){
        // At most two decimals (fen precision); three decimals are a bad row,
        // never silently rounded (V6-28). Summary totals may be wider than
        // any single row.
        if(!s.matches("-?[0-9]{1,"+maxIntegerDigits+"}(\\.[0-9]{1,2})?"))
            throw new BillParseException(line,field,"AMOUNT_FORMAT_INVALID");
        return new BigDecimal(s).setScale(2);
    }
}
