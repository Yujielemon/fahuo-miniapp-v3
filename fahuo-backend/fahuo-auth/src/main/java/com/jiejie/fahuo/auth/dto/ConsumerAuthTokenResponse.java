package com.jiejie.fahuo.auth.dto;

public record ConsumerAuthTokenResponse(
        String tokenType,
        String accessToken,
        long expiresIn,
        String refreshToken,
        long refreshExpiresIn,
        ConsumerProfile user
) {
}
