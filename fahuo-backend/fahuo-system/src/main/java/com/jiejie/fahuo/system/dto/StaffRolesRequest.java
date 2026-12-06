package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;
public record StaffRolesRequest(@NotEmpty @Size(max=20) List<Long> roleIds) {}
