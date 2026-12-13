package com.jiejie.fahuo.app.logistics;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Kuaidi100ElectronicWaybillClientTest {
    @Test
    void signsElectronicWaybillRequestsUsingParamTimestampKeyAndSecret() throws Exception {
        String param="{\"partnerId\":\"partner-demo\",\"kuaidicom\":\"shunfeng\"}";
        String timestamp="1786000000000";
        String key="api-key";
        String secret="api-secret";
        assertEquals(md5(param+timestamp+key+secret).toUpperCase(Locale.ROOT),
                Kuaidi100ElectronicWaybillClient.sign(param,timestamp,key,secret));
    }

    private static String md5(String value)throws Exception {
        byte[] digest=MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder out=new StringBuilder(32);
        for(byte b:digest)out.append(String.format("%02x",b));
        return out.toString();
    }
}
