package com.jiejie.fahuo.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record LoginRequest(
        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9_-]{2,32}$", message = "商家编码格式不正确")
        String merchantCode,
        @NotBlank @Size(min = 3, max = 32)
        String username,
        @NotBlank @Size(min = 1, max = 72)
        String password
) {
}
