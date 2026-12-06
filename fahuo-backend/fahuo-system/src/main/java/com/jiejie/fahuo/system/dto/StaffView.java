package com.jiejie.fahuo.system.dto;

import java.time.LocalDateTime;

public record StaffView(long id, String username, String displayName, String phone,
                        int status, LocalDateTime lastLoginAt, String roles) {
}
