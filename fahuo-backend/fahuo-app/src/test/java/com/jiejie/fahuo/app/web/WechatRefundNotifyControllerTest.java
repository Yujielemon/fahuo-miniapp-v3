package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class WechatRefundNotifyControllerTest {

    @Test
    void parsesSignedRefundNotificationThenRequeriesLocalRefund() {
        WechatRefundGateway gateway = mock(WechatRefundGateway.class);
        AdminRefundService refunds = mock(AdminRefundService.class);
        when(gateway.parseRefundNotification("serial-1", "nonce-1", "signature-1",
                "1730000000", "WECHATPAY2-SHA256-RSA2048", "{ \"resource\" : \"encrypted\" }"))
                .thenReturn("refund-0001");

        var response = new WechatRefundNotifyController(gateway, refunds)
                .notify("serial-1", "nonce-1", "signature-1", "1730000000",
                        "WECHATPAY2-SHA256-RSA2048", "{ \"resource\" : \"encrypted\" }");

        assertEquals(200, response.getStatusCode().value());
        verify(gateway).parseRefundNotification("serial-1", "nonce-1", "signature-1",
                "1730000000", "WECHATPAY2-SHA256-RSA2048", "{ \"resource\" : \"encrypted\" }");
        verify(refunds).verifiedNotification("refund-0001");
    }

    @Test
    void parserFailureDoesNotApplyRefund() {
        WechatRefundGateway gateway = mock(WechatRefundGateway.class);
        AdminRefundService refunds = mock(AdminRefundService.class);
        when(gateway.parseRefundNotification(anyString(), anyString(), anyString(), anyString(),
                nullable(String.class), anyString())).thenThrow(new IllegalStateException("invalid signature"));

        var response = new WechatRefundNotifyController(gateway, refunds)
                .notify("serial", "nonce", "signature", "1730000000", null, "{\"resource\":\"bad\"}");

        assertEquals(500, response.getStatusCode().value());
        verifyNoInteractions(refunds);
    }
}
