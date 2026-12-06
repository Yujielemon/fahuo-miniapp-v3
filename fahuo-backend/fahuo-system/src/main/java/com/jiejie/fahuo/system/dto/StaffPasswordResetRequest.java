package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
public record StaffPasswordResetRequest(@NotBlank @Size(min=12,max=64) String newPassword) {}
