package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.wechat.pay.java.service.payments.model.Transaction;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class WechatPayNotifyControllerTest {

    @Test
    void forwardsOriginalHeadersAndRawBodyToOfficialGatewayParserBeforeSettlement() {
        WechatPayGateway gateway = mock(WechatPayGateway.class);
        ConsumerPaymentService payments = mock(ConsumerPaymentService.class);
        Transaction verified = new Transaction();
        when(gateway.parseNotification("serial-1", "nonce-1", "signature-1",
                "1730000000", "WECHATPAY2-SHA256-RSA2048", "{ \"resource\" : \"ciphertext\" }"))
                .thenReturn(verified);

        var controller = new WechatPayNotifyController(gateway, payments);
        var response = controller.notify("serial-1", "nonce-1", "signature-1",
                "1730000000", "WECHATPAY2-SHA256-RSA2048", "{ \"resource\" : \"ciphertext\" }");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(gateway).parseNotification("serial-1", "nonce-1", "signature-1",
                "1730000000", "WECHATPAY2-SHA256-RSA2048", "{ \"resource\" : \"ciphertext\" }");
        verify(payments).handleVerifiedNotification(verified);
        verifyNoMoreInteractions(payments);
    }

    @Test
    void parserFailureNeverSettlesPayment() {
        WechatPayGateway gateway = mock(WechatPayGateway.class);
        ConsumerPaymentService payments = mock(ConsumerPaymentService.class);
        when(gateway.parseNotification(anyString(), anyString(), anyString(), anyString(),
                nullable(String.class), anyString())).thenThrow(new IllegalStateException("invalid signature"));

        var response = new WechatPayNotifyController(gateway, payments)
                .notify("serial", "nonce", "signature", "1730000000", null, "{\"resource\":\"bad\"}");

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        verifyNoInteractions(payments);
    }
}
