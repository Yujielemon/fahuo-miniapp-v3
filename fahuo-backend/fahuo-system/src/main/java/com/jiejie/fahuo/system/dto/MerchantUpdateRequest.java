package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
public record MerchantUpdateRequest(@NotBlank @Size(max=128) String merchantName) {}
