package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
public record StaffUpdateRequest(@NotBlank @Size(max=64) String displayName, @Size(max=20) String phone) {}
