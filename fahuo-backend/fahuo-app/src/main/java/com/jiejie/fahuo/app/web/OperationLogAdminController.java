package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.system.dto.OperationLogView;
import com.jiejie.fahuo.system.service.OperationLogService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController @Validated @RequestMapping("/api/v1/system/operation-logs")
public class OperationLogAdminController {
 private final OperationLogService logs;
 public OperationLogAdminController(OperationLogService l){logs=l;}
 @GetMapping @PreAuthorize("hasAuthority('SYS_OPERATION_LOG_READ')")
 public ApiResponse<List<OperationLogView>> list(@AuthenticationPrincipal StaffPrincipal p,@RequestParam(defaultValue="50") @Min(1) @Max(200) int limit){
  return ApiResponse.success(logs.list(p.merchantId(),limit));
 }
}
