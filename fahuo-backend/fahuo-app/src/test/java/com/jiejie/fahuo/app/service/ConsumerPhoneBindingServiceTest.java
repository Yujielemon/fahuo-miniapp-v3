package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatPhoneNumberClient;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConsumerPhoneBindingServiceTest {
    private JdbcTemplate jdbc;
    private WechatPhoneNumberClient wechat;
    private ConsumerPhoneBindingService service;
    private final ConsumerPrincipal principal = new ConsumerPrincipal(42L, 9L, "Test", 3L);

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        wechat = mock(WechatPhoneNumberClient.class);
        service = new ConsumerPhoneBindingService(jdbc, wechat);
    }

    @Test
    void bindsWechatPhoneToAuthenticatedCustomerAndReturnsMaskedNumber() {
        when(wechat.exchange("one-time-code")).thenReturn("+8613800138000");
        when(jdbc.update(anyString(), any(), any(), any(), any())).thenReturn(1);

        var result = service.bindWechatPhone(principal, "one-time-code");

        assertTrue(result.phoneBound());
        assertEquals("138****8000", result.phoneMasked());
        verify(jdbc).update(anyString(), eq("+8613800138000"), eq(9L), eq(42L), eq(3L));
    }

    @Test
    void rejectsMissingPrincipalBeforeCallingWechat() {
        assertThrows(BusinessException.class, () -> service.bindWechatPhone(null, "one-time-code"));
        verifyNoInteractions(wechat, jdbc);
    }

    @Test
    void rejectsMissingCodeBeforeCallingWechat() {
        assertThrows(BusinessException.class, () -> service.bindWechatPhone(principal, " "));
        verifyNoInteractions(wechat, jdbc);
    }

    @Test
    void rejectsPhoneBindingWhenCustomerIsNoLongerActive() {
        when(wechat.exchange("one-time-code")).thenReturn("13800138000");
        when(jdbc.update(anyString(), any(), any(), any(), any())).thenReturn(0);

        assertThrows(BusinessException.class, () -> service.bindWechatPhone(principal, "one-time-code"));
    }

    @Test
    void doesNotWriteWhenWechatReturnsInvalidPhone() {
        when(wechat.exchange("one-time-code")).thenReturn("not-a-phone");

        assertThrows(BusinessException.class, () -> service.bindWechatPhone(principal, "one-time-code"));
        verifyNoInteractions(jdbc);
    }
}
