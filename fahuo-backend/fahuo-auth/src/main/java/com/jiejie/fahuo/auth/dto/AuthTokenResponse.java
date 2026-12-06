package com.jiejie.fahuo.auth.dto;

public record AuthTokenResponse(
        String tokenType,
        String accessToken,
        long expiresIn,
        String refreshToken,
        long refreshExpiresIn,
        UserProfile user
) {
}
