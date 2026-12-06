package com.jiejie.fahuo.auth.model;

import java.util.List;

public record StaffPrincipal(
        long staffId,
        long merchantId,
        String username,
        String displayName,
        List<String> roles,
        List<String> permissions,
        long authVersion
) {
    public StaffPrincipal(long staffId,long merchantId,String username,String displayName,List<String> roles,List<String> permissions){this(staffId,merchantId,username,displayName,roles,permissions,0L);}
    public StaffPrincipal {
        roles = roles == null ? List.of() : List.copyOf(roles);
        permissions = permissions == null ? List.of() : List.copyOf(permissions);
    }
}
