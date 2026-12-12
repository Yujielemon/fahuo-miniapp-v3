package com.jiejie.fahuo.app.wechat;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;

@Component
public class WechatPaymentPreflight {
    private final Environment env;
    public WechatPaymentPreflight(Environment env){this.env=env;}

    public Report report(){
        List<Check> checks=new ArrayList<>();
        String p="fahuo.payment.wechat.";
        String mode=env.getProperty(p+"verification-mode","AUTO_CERTIFICATE");
        boolean pay=flag(p+"enabled"),newPay=flag(p+"new-payments-enabled"),refund=flag(p+"refund-enabled"),bill=flag(p+"bill-enabled");
        String app=val(p+"app-id");
        add(checks,"MINIAPP_APP_ID",app.matches("wx[0-9a-fA-F]{16}"),true);
        add(checks,"MINIAPP_LOGIN_APP_ID",app.equals(val("fahuo.consumer.wechat.app-id"))&&!app.isBlank(),true);
        add(checks,"MINIAPP_APP_SECRET",val("fahuo.consumer.wechat.app-secret").matches("[0-9a-fA-F]{32}"),true);
        add(checks,"MCH_ID",val(p+"merchant-id").matches("[0-9]{6,32}"),true);
        add(checks,"MCH_SERIAL_NO",val(p+"merchant-serial-number").matches("[0-9a-fA-F]{8,128}"),true);
        add(checks,"API_V3_KEY",val(p+"api-v3-key").getBytes(StandardCharsets.UTF_8).length==32,true);
        add(checks,"MERCHANT_PRIVATE_KEY",validMerchantPrivateKeyFile(val(p+"private-key-path")),true);
        add(checks,"PAY_NOTIFY_URL",validCallback(val(p+"notify-url"),"/api/v1/payments/wechat/notify"),true);
        add(checks,"VERIFICATION_MODE",Set.of("AUTO_CERTIFICATE","PUBLIC_KEY").contains(mode),true);
        if("PUBLIC_KEY".equals(mode)){
            add(checks,"WECHAT_PUBLIC_KEY_ID",val(p+"public-key-id").matches("PUB_KEY_ID_[0-9]+"),true);
            add(checks,"WECHAT_PUBLIC_KEY_FILE",rsaFile(val(p+"public-key-path"),false),true);
        }
        add(checks,"REFUND_NOTIFY_URL",validCallback(val(p+"refund-notify-url"),"/api/v1/payments/wechat/refund-notify"),refund);
        add(checks,"FEATURE_SWITCH_DEPENDENCIES",pay||(!newPay&&!refund&&!bill),true);
        return new Report(checks.stream().noneMatch(x->x.required()&&!x.passed()),pay,newPay,refund,bill,
                Set.of("AUTO_CERTIFICATE","PUBLIC_KEY").contains(mode)?mode:"INVALID",List.copyOf(checks));
    }
    private String val(String k){return env.getProperty(k,"");}
    private boolean flag(String k){return env.getProperty(k,Boolean.class,false);}
    private static void add(List<Check> c,String code,boolean pass,boolean required){c.add(new Check(code,pass,required));}
    // Validate structure only; no DNS, remote request, merchant binding check or key disclosure.
    public static boolean validCallback(String value,String path){
        try{
            URI u=URI.create(value);
            return "https".equals(u.getScheme())&&u.getHost()!=null&&u.getHost().contains(".")
                    &&u.getUserInfo()==null&&u.getRawQuery()==null&&u.getRawFragment()==null
                    &&(u.getPort()==-1||u.getPort()==443)&&path.equals(u.getRawPath());
        }catch(RuntimeException e){return false;}
    }
    /** Shared by readiness reporting and the live payment adapter fail-closed gate. */
    public static boolean validMerchantPrivateKeyFile(String path) {
        return rsaFile(path, true);
    }

    private static boolean rsaFile(String path,boolean privateKey){
        try{
            if(path.isBlank())return false;
            Path p=Path.of(path);
            if(!p.isAbsolute()||!Files.isRegularFile(p)||Files.size(p)>65536)return false;
            // Merchant private keys must not be accessible to any group or other user.
            if(privateKey && Files.getFileStore(p).supportsFileAttributeView("posix")){
                var permissions=Files.getPosixFilePermissions(p);
                if(permissions.stream().anyMatch(x->x.name().startsWith("GROUP_")||x.name().startsWith("OTHERS_")))return false;
            }
            String label=privateKey?"PRIVATE KEY":"PUBLIC KEY";
            String pem=Files.readString(p,StandardCharsets.US_ASCII).trim();
            if(!pem.startsWith("-----BEGIN "+label+"-----")||!pem.endsWith("-----END "+label+"-----"))return false;
            byte[] der=Base64.getMimeDecoder().decode(pem.replace("-----BEGIN "+label+"-----","").replace("-----END "+label+"-----",""));
            try{
                KeyFactory factory=KeyFactory.getInstance("RSA");
                RSAKey key=(RSAKey)(privateKey?factory.generatePrivate(new PKCS8EncodedKeySpec(der)):factory.generatePublic(new X509EncodedKeySpec(der)));
                return key.getModulus().bitLength()>=2048;
            }finally{Arrays.fill(der,(byte)0);}
        }catch(Exception e){return false;}
    }
    public record Check(String code,boolean passed,boolean required){}
    public record Report(boolean localChecksPassed,boolean paymentEnabled,boolean newPaymentsEnabled,boolean refundEnabled,boolean billEnabled,String verificationMode,List<Check> checks){}
}
