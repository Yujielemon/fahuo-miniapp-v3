package com.jiejie.fahuo.system.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

public record StaffStatusRequest(@Min(0) @Max(1) int status) {
}
