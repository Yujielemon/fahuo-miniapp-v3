package com.jiejie.fahuo.system.dto;
import jakarta.validation.constraints.Size;
import java.util.List;
public record RolePermissionsRequest(@Size(max=300) List<Long> permissionIds) {}
