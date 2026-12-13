package com.jiejie.fahuo.auth.dto;

import java.util.List;

public record UserProfile(
        long staffId,
        long merchantId,
        String merchantCode,
        String username,
        String displayName,
        List<String> roles,
        List<String> permissions
) {
}
