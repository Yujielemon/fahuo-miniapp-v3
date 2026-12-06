package com.jiejie.fahuo.app.wechat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class WechatLogisticsHttpClientTest {
    @Test void validatesIdentityAndSuppressesRawMessages()throws Exception{
        var r=new ObjectMapper().readTree("""
            {"openid":"open","delivery_id":"SF","waybill_id":"SF12345","path_item_num":1,
            "path_item_list":[{"action_time":1700000000,"action_type":100001,"action_msg":"private-phone-13800138000"}]}
            """);
        var result=WechatLogisticsHttpClient.parsePath(r,"open","SF","SF12345");
        assertEquals(1,result.size());assertEquals("已揽收",result.get(0).description());
        assertFalse(result.toString().contains("13800138000"));
        assertThrows(IllegalStateException.class,()->WechatLogisticsHttpClient.parsePath(r,"other","SF","SF12345"));
    }
}
