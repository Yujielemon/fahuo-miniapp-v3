package com.jiejie.fahuo.app.wechat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class WechatCodeSessionHttpClientTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesWechatSessionJsonFromRawBytesWithoutDependingOnContentType() throws Exception {
        String body = """
                {"openid":"wx-open-id","session_key":"session-key-value","unionid":"union-id"}
                """;

        var response = WechatCodeSessionHttpClient.parseWechatResponse(
                mapper, body.getBytes(StandardCharsets.UTF_8));

        assertEquals("wx-open-id", response.openId());
        assertEquals("session-key-value", response.sessionKey());
        assertEquals("union-id", response.unionId());
        assertNull(response.errCode());
    }

    @Test
    void parsesWechatBusinessErrorFromRawBytes() throws Exception {
        String body = """
                {"errcode":40125,"errmsg":"invalid appsecret"}
                """;

        var response = WechatCodeSessionHttpClient.parseWechatResponse(
                mapper, body.getBytes(StandardCharsets.UTF_8));

        assertEquals(40125, response.errCode());
        assertEquals("invalid appsecret", response.errmsg());
    }

    @Test
    void rejectsNonJsonSuccessfulResponseBody() {
        assertThrows(
                com.fasterxml.jackson.core.JsonProcessingException.class,
                () -> WechatCodeSessionHttpClient.parseWechatResponse(
                        mapper, "<html>gateway error</html>".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void extractsOnlyWechatErrorFieldsFromHttpErrorBody() {
        String body = """
                {"errcode":40125,"errmsg":"invalid appsecret"}
                """;

        var details = WechatCodeSessionHttpClient.parseErrorDetails(
                mapper, body.getBytes(StandardCharsets.UTF_8));

        assertEquals(40125, details.errCode());
        assertEquals("invalid appsecret", details.errMsg());
    }

    @Test
    void ignoresMalformedOrUnexpectedErrorBodies() {
        var malformed = WechatCodeSessionHttpClient.parseErrorDetails(
                mapper, "not-json".getBytes(StandardCharsets.UTF_8));
        var empty = WechatCodeSessionHttpClient.parseErrorDetails(mapper, new byte[0]);

        assertNull(malformed.errCode());
        assertNull(malformed.errMsg());
        assertNull(empty.errCode());
        assertNull(empty.errMsg());
    }

    @Test
    void sanitizesSecretCodeUrlAndControlCharactersFromWechatMessage() {
        String safe = WechatCodeSessionHttpClient.sanitizeErrorMessage(
                "invalid appsecret=my-secret js_code=one-time-code\nsee https://example.test/path",
                "my-secret",
                "one-time-code");

        assertFalse(safe.contains("my-secret"));
        assertFalse(safe.contains("one-time-code"));
        assertFalse(safe.contains("https://"));
        assertFalse(safe.contains("\n"));
        assertTrue(safe.contains("[REDACTED]"));
        assertTrue(safe.contains("[URL]"));
    }
}
