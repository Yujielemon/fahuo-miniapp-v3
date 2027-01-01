package com.jiejie.fahuo.auth.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDateTime;

public record ConsumerProfile(
        @JsonIgnore long customerId,
        String customerNo,
        @JsonIgnore long merchantId,
        String displayName,
        String avatarUrl,
        String phone,
        LocalDateTime createdAt
) {
    public ConsumerProfile {
        phone = maskPhone(phone);
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) return phone;
        String digits = phone.replaceAll("\\D", "");
        if (digits.startsWith("86") && digits.length() == 13) {
            digits = digits.substring(2);
        }
        if (digits.length() < 7) return "已绑定";
        return digits.substring(0, 3) + "****" + digits.substring(digits.length() - 4);
    }
}
