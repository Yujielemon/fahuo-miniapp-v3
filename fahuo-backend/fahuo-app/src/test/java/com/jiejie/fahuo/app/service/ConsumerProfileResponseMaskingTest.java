package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.auth.dto.ConsumerProfile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ConsumerProfileResponseMaskingTest {
    @Test
    void masksMainlandPhoneNumbersAtResponseBoundary() {
        var profile = new ConsumerProfile(1L, "C0001", 9L, "微信用户", null,
                "+8613800138000", null);
        assertEquals("138****8000", profile.phone());
    }

    @Test
    void preservesNullWhenPhoneIsNotBound() {
        var profile = new ConsumerProfile(1L, "C0001", 9L, "微信用户", null, null, null);
        assertNull(profile.phone());
    }

    @Test
    void doesNotExposeShortPhoneLikeValues() {
        var profile = new ConsumerProfile(1L, "C0001", 9L, "微信用户", null, "12345", null);
        assertEquals("已绑定", profile.phone());
    }
}
