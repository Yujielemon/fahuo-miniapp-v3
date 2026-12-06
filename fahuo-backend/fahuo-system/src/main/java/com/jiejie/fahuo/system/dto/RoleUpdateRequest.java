package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
public record RoleUpdateRequest(@NotBlank @Size(max=64) String roleName,@Min(0) @Max(1) int status) {}
