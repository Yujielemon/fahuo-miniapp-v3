package com.jiejie.fahuo.common.api;

import java.time.Instant;

/**
 * 统一 API 响应结构。
 * 业务接口统一返回 code、message、data、timestamp。
 */
public record ApiResponse<T>(
        String code,
        String message,
        T data,
        Instant timestamp
) {
    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>("SUCCESS", "操作成功", data, Instant.now());
    }

    public static ApiResponse<Void> success() {
        return new ApiResponse<>("SUCCESS", "操作成功", null, Instant.now());
    }

    public static ApiResponse<Void> failure(String code, String message) {
        return new ApiResponse<>(code, message, null, Instant.now());
    }
}
