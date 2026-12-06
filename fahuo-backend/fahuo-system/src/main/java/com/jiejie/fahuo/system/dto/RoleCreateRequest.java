package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
public record RoleCreateRequest(@NotBlank @Pattern(regexp="^[A-Z][A-Z0-9_]{1,47}$") String roleCode,
 @NotBlank @Size(max=64) String roleName) {}
