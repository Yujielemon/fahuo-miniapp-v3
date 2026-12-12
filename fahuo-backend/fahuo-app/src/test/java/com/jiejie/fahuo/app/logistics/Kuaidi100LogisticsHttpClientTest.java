package com.jiejie.fahuo.app.logistics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
import com.jiejie.fahuo.app.web.Kuaidi100CallbackController;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class Kuaidi100LogisticsHttpClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void mapsCarrierCodesAndRejectsUnsupported() {
        assertEquals("shunfeng", Kuaidi100LogisticsHttpClient.toKuaidi100Code("sf"));
        assertEquals("jtexpress", Kuaidi100LogisticsHttpClient.toKuaidi100Code("JT"));
        assertEquals("debangwuliu", Kuaidi100LogisticsHttpClient.toKuaidi100Code("debangwuliu"));
        assertEquals("debangwuliu", Kuaidi100LogisticsHttpClient.fromKuaidi100Code("debangwuliu"));
        assertEquals("annengwuliu", Kuaidi100LogisticsHttpClient.toKuaidi100Code("annengwuliu"));
        assertEquals("drxb", Kuaidi100LogisticsHttpClient.toKuaidi100Code("drxb"));
        assertEquals("feisu", Kuaidi100LogisticsHttpClient.toKuaidi100Code("feisu"));
        assertEquals("kaiyuan", Kuaidi100LogisticsHttpClient.toKuaidi100Code("kaiyuan"));
        assertEquals("futurecarrier", Kuaidi100LogisticsHttpClient.toKuaidi100Code("futurecarrier"));
        assertEquals("futurecarrier", Kuaidi100LogisticsHttpClient.fromKuaidi100Code("futurecarrier"));
        assertEquals("SF", Kuaidi100LogisticsHttpClient.fromKuaidi100Code("shunfeng"));
        assertEquals("YUNDA", Kuaidi100LogisticsHttpClient.fromKuaidi100Code("YUNDA"));
        assertThrows(IllegalArgumentException.class, () -> Kuaidi100LogisticsHttpClient.toKuaidi100Code("UNKNOWN_CARRIER"));
        assertThrows(IllegalArgumentException.class, () -> Kuaidi100LogisticsHttpClient.fromKuaidi100Code("unknown_carrier"));
    }

    @Test
    void normalizesVirtualAndFormattedPhonesWithoutTruncatingNormalNumbers() {
        assertEquals("1234",Kuaidi100LogisticsHttpClient.sanitizePhone("13800138000-1234"));
        assertEquals("1234",Kuaidi100LogisticsHttpClient.sanitizePhone("138****0000-1234"));
        assertEquals("13800138000",Kuaidi100LogisticsHttpClient.sanitizePhone("138-0013-8000"));
    }

    @Test
    void requiresPhoneForShunfengAndZhongtongBeforeCallingProvider() {
        Kuaidi100LogisticsHttpClient client=new Kuaidi100LogisticsHttpClient(
                true,true,"customer","key","https://example.com/callback","salt",
                "https://poll.kuaidi100.com/poll/query.do","https://poll.kuaidi100.com/poll",JSON);
        assertThrows(IllegalArgumentException.class,()->client.query("shunfeng","SF123456789",""));
        assertThrows(IllegalArgumentException.class,()->client.query("zhongtong","ZT123456789",""));
    }

    @Test
    void signsQueryWithUppercaseMd5() throws Exception {
        String param = "{\"com\":\"shunfeng\",\"num\":\"SF123\"}";
        String sign = Kuaidi100LogisticsHttpClient.signQuery(param, "secretKey", "cust001");
        assertEquals(32, sign.length());
        assertEquals(sign.toUpperCase(Locale.ROOT), sign);
        assertEquals(md5(param + "secretKey" + "cust001").toUpperCase(Locale.ROOT), sign);
    }

    @Test
    void parsesQueryResponseMasksPhonesAndChecksWaybillIdentity() throws Exception {
        var root = JSON.readTree("""
                {
                  "message": "ok",
                  "status": "200",
                  "state": "5",
                  "com": "shunfeng",
                  "nu": "SF123456789",
                  "data": [
                    {
                      "time": "2026-04-01 10:30:00",
                      "ftime": "2026-04-01 10:30:00",
                      "context": "【杭州市】快递员13812345678正在派件\\n请保持电话畅通",
                      "status": "派件"
                    },
                    {
                      "time": "2026-04-01 08:00:00",
                      "ftime": "2026-04-01 08:00:00",
                      "context": "顺丰速运 已收取快件",
                      "status": "揽收"
                    }
                  ]
                }
                """);

        List<Track> tracks = Kuaidi100LogisticsHttpClient.parseQueryResponse(root, "shunfeng", "SF123456789");
        assertEquals(2, tracks.size());
        assertEquals(300002, tracks.get(0).type());
        assertTrue(tracks.get(0).description().contains("138****5678"));
        assertFalse(tracks.get(0).description().contains("13812345678"));
        assertFalse(tracks.get(0).description().contains("\n"));
        assertEquals(100001, tracks.get(1).type());

        assertThrows(IllegalStateException.class,
                () -> Kuaidi100LogisticsHttpClient.parseQueryResponse(root, "zhongtong", "SF123456789"));
        assertThrows(IllegalStateException.class,
                () -> Kuaidi100LogisticsHttpClient.parseQueryResponse(root, "shunfeng", "SF000000000"));

        var failed = JSON.readTree("{\"status\":\"500\",\"message\":\"no result\"}");
        assertThrows(IllegalStateException.class,
                () -> Kuaidi100LogisticsHttpClient.parseQueryResponse(failed, "shunfeng", "SF123456789"));
    }

    @Test
    void signedMappingTrustsStateCodeAndRejectsNegatedText() throws Exception {
        // Negated / pending phrasing must never map to signed (300003):
        // downstream signing is irreversible and also triggers the signed SMS.
        for (String context : List.of("等待签收", "快件未签收，请联系快递员", "签收异常，正在核实",
                "包裹已到达驿站，请凭取件码签收", "签收中")) {
            var tracks = Kuaidi100LogisticsHttpClient.parseTracksNode(JSON.readTree(
                    "{\"state\":\"5\",\"data\":[{\"ftime\":\"2026-04-01 12:00:00\",\"context\":\""
                            + context + "\",\"status\":\"派件\"}]}"));
            assertNotEquals(300003, tracks.get(0).type(), context);
        }
        for (String context : List.of("签收失败，收件人不在", "收件人拒收", "快件退签")) {
            var tracks = Kuaidi100LogisticsHttpClient.parseTracksNode(JSON.readTree(
                    "{\"state\":\"5\",\"data\":[{\"ftime\":\"2026-04-01 12:00:00\",\"context\":\""
                            + context + "\",\"status\":\"派件\"}]}"));
            assertEquals(300004, tracks.get(0).type(), context);
        }
        // Completed-signing phrasing and the provider state code do sign.
        for (String context : List.of("已签收，签收人：本人", "签收成功", "家人代签收")) {
            var tracks = Kuaidi100LogisticsHttpClient.parseTracksNode(JSON.readTree(
                    "{\"state\":\"5\",\"data\":[{\"ftime\":\"2026-04-01 12:00:00\",\"context\":\""
                            + context + "\",\"status\":\"派件\"}]}"));
            assertEquals(300003, tracks.get(0).type(), context);
        }
        var byState = Kuaidi100LogisticsHttpClient.parseTracksNode(JSON.readTree(
                "{\"state\":\"3\",\"data\":[{\"ftime\":\"2026-04-01 12:00:00\","
                        + "\"context\":\"快件已送达\",\"status\":\"签收\"}]}"));
        assertEquals(300003, byState.get(0).type());
    }

    @Test
    void verifiesCallbackSignatureAndParsesPayload() throws Exception {
        String salt = "callback-salt-123";
        Kuaidi100LogisticsHttpClient client = new Kuaidi100LogisticsHttpClient(
                true, true, "cust", "key", "https://example.com/cb", salt,
                "https://poll.kuaidi100.com/poll/query.do", "https://poll.kuaidi100.com/poll", JSON);
        assertTrue(client.enabled());
        assertTrue(client.subscriptionEnabled());
        assertTrue(client.callbackEnabled());

        String rawParam = """
                {"status":"polling","lastResult":{"com":"zhongtong","nu":"zto99887766","state":"3","data":[{"ftime":"2026-04-01 12:00:00","context":"已签收，签收人：本人","status":"签收"}]}}
                """.trim();
        String validSign = md5(rawParam + salt);
        assertTrue(client.verifyCallbackSign(rawParam, validSign));
        assertTrue(client.verifyCallbackSign(rawParam, validSign.toUpperCase(Locale.ROOT)));
        assertFalse(client.verifyCallbackSign(rawParam, "bad-sign"));
        assertFalse(client.verifyCallbackSign("", validSign));

        Kuaidi100LogisticsHttpClient noSalt = new Kuaidi100LogisticsHttpClient(
                true, true, "cust", "key", "https://example.com/cb", "",
                "https://poll.kuaidi100.com/poll/query.do", "https://poll.kuaidi100.com/poll", JSON);
        assertFalse(noSalt.callbackEnabled());
        assertFalse(noSalt.verifyCallbackSign(rawParam, validSign));

        var payload = client.parseCallback(rawParam);
        assertEquals("ZTO", payload.carrierCode());
        assertEquals("ZTO99887766", payload.trackingNo());
        assertEquals(1, payload.tracks().size());
        assertEquals(300003, payload.tracks().get(0).type());

        assertNull(client.parseCallback("{\"status\":\"abort\"}"));
        assertNull(client.parseCallback("{\"status\":\"shutdown\"}"));
        assertNull(client.parseCallback("{\"status\":\"polling\",\"lastResult\":{\"com\":\"shunfeng\",\"nu\":\"SF123456\",\"data\":[]}}"));
    }

    @Test
    void callbackControllerEnforcesSignatureAndDelegates() throws Exception {
        String salt = "ctrl-salt";
        Kuaidi100LogisticsHttpClient client = new Kuaidi100LogisticsHttpClient(
                true, true, "cust", "key", "https://example.com/cb", salt,
                "https://poll.kuaidi100.com/poll/query.do", "https://poll.kuaidi100.com/poll", JSON);

        final Kuaidi100LogisticsGateway.CallbackPayload[] captured = new Kuaidi100LogisticsGateway.CallbackPayload[1];
        AdminLogisticsService stubLogistics = new AdminLogisticsService(null, null, null, null) {
            @Override
            public boolean applyKuaidi100Callback(String merchantCode, Kuaidi100LogisticsGateway.CallbackPayload payload) {
                assertEquals("fahuo", merchantCode);
                captured[0] = payload;
                return true;
            }
        };

        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new Kuaidi100CallbackController(client, stubLogistics, "fahuo")).build();

        String rawParam = "{\"status\":\"polling\",\"lastResult\":{\"com\":\"shunfeng\",\"nu\":\"SF123456\",\"state\":\"3\",\"data\":[{\"ftime\":\"2026-04-01 15:00:00\",\"context\":\"已签收\",\"status\":\"签收\"}]}}";
        mvc.perform(post("/api/v1/logistics/kuaidi100/callback")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("param", rawParam)
                        .param("sign", "invalid"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.result").value(false))
                .andExpect(jsonPath("$.returnCode").value("401"));
        assertNull(captured[0]);

        String validSign = md5(rawParam + salt);
        mvc.perform(post("/api/v1/logistics/kuaidi100/callback")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("param", rawParam)
                        .param("sign", validSign))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value(true))
                .andExpect(jsonPath("$.returnCode").value("200"));
        assertNotNull(captured[0]);
        assertEquals("SF", captured[0].carrierCode());
        assertEquals("SF123456", captured[0].trackingNo());
    }

    @Test
    void rejectsInsecureProviderAndCallbackUrls() {
        Kuaidi100LogisticsHttpClient disabledSubscription = new Kuaidi100LogisticsHttpClient(
                true, false, "cust", "key", "https://example.com/callback", "salt",
                "https://poll.kuaidi100.com/poll/query.do", "https://poll.kuaidi100.com/poll", JSON);
        assertTrue(disabledSubscription.enabled());
        assertTrue(disabledSubscription.callbackEnabled());
        assertFalse(disabledSubscription.subscriptionEnabled());

        Kuaidi100LogisticsHttpClient insecureCallback = new Kuaidi100LogisticsHttpClient(
                true, true, "cust", "key", "http://example.com/callback", "salt",
                "https://poll.kuaidi100.com/poll/query.do", "https://poll.kuaidi100.com/poll", JSON);
        assertTrue(insecureCallback.enabled());
        assertFalse(insecureCallback.subscriptionEnabled());

        Kuaidi100LogisticsHttpClient insecureQuery = new Kuaidi100LogisticsHttpClient(
                true, true, "cust", "key", "https://example.com/callback", "salt",
                "http://poll.kuaidi100.com/poll/query.do", "https://poll.kuaidi100.com/poll", JSON);
        assertFalse(insecureQuery.enabled());
        assertFalse(insecureQuery.subscriptionEnabled());
    }

    private static String md5(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
