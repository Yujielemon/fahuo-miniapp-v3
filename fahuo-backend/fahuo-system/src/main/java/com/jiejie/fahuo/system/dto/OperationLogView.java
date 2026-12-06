package com.jiejie.fahuo.system.dto;
import java.time.LocalDateTime;
public record OperationLogView(long id,long operatorId,String operatorUsername,String module,String action,
 String targetType,Long targetId,String description,String ipAddress,LocalDateTime createdAt) {}
