package com.jiejie.fahuo.system.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

public record StaffCreateRequest(
        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9._-]{3,32}$", message = "账号只能使用字母、数字、点、下划线和短横线")
        String username,
        @NotBlank @Size(min = 12, max = 64, message = "初始密码长度必须为12至64个字符")
        String password,
        @NotBlank @Size(max = 64)
        String displayName,
        @Size(max = 20)
        String phone,
        List<Long> roleIds
) {
}
