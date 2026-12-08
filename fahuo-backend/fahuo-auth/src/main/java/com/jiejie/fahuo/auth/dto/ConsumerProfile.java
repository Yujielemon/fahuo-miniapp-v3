package com.jiejie.fahuo.auth.dto;

import java.time.LocalDateTime;

public record ConsumerProfile(
        long customerId,
        String customerNo,
        long merchantId,
        String displayName,
        String avatarUrl,
        String phone,
        LocalDateTime createdAt
) {
}
