package com.jiejie.fahuo.auth.dto;

import java.time.LocalDateTime;

public record ConsumerProfile(
        long customerId,
        long merchantId,
        String displayName,
        String phone,
        LocalDateTime createdAt
) {
}
