package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.product.PriceRuleService;
import com.jiejie.fahuo.product.PriceRuleService.PriceRuleCommand;
import com.jiejie.fahuo.product.PriceRuleService.PriceRuleHistoryView;
import com.jiejie.fahuo.product.PriceRuleService.PriceRulePage;
import com.jiejie.fahuo.product.PriceRuleService.PriceRuleView;
import com.jiejie.fahuo.system.service.OperationLogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/admin/price-rules")
public class PriceRuleAdminController {
    private final PriceRuleService rules;
    private final OperationLogService logs;

    public PriceRuleAdminController(PriceRuleService rules, OperationLogService logs) {
        this.rules = rules;
        this.logs = logs;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('PRICE_READ')")
    public ApiResponse<PriceRulePage> list(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String ruleType,
            @RequestParam(required = false) @Min(0) @Max(1) Integer status,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize
    ) {
        return ApiResponse.success(rules.list(
                principal.merchantId(), q, ruleType, status, page, pageSize));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('PRICE_READ')")
    public ApiResponse<PriceRuleView> get(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable long id
    ) {
        return ApiResponse.success(rules.get(principal.merchantId(), id));
    }

    @GetMapping("/{id}/history")
    @PreAuthorize("hasAuthority('PRICE_READ')")
    public ApiResponse<List<PriceRuleHistoryView>> history(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable long id
    ) {
        return ApiResponse.success(rules.history(principal.merchantId(), id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('PRICE_RULE_MANAGE') and hasAuthority('PRICE_READ')")
    public ApiResponse<Long> create(
            @Valid @RequestBody PriceRuleRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        long id = rules.create(principal.merchantId(), principal.staffId(), request.toCommand());
        record(principal, servletRequest, "CREATE", id, "新增价格规则：" + request.ruleName());
        return ApiResponse.success(id);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('PRICE_RULE_MANAGE')")
    public ApiResponse<Void> update(
            @PathVariable long id,
            @Valid @RequestBody PriceRuleRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        rules.update(principal.merchantId(), principal.staffId(), id, request.toCommand());
        record(principal, servletRequest, "UPDATE", id, "修改价格规则：" + request.ruleName());
        return ApiResponse.success();
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAuthority('PRICE_RULE_MANAGE')")
    public ApiResponse<Void> updateStatus(
            @PathVariable long id,
            @Valid @RequestBody RuleStatusRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        rules.setStatus(principal.merchantId(), principal.staffId(), id, request.status());
        record(principal, servletRequest, request.status() == 1 ? "ENABLE" : "DISABLE",
                id, request.status() == 1 ? "启用价格规则" : "停用价格规则");
        return ApiResponse.success();
    }

    private void record(StaffPrincipal principal, HttpServletRequest request,
                        String action, Long targetId, String description) {
        String ip = request.getHeader("X-Real-IP");
        if (ip == null || ip.isBlank()) ip = request.getRemoteAddr();
        logs.record(principal.merchantId(), principal.staffId(), "PRICE", action,
                "PRICE_RULE", targetId, description, ip, request.getHeader("User-Agent"));
    }

    public record PriceRuleRequest(
            @NotBlank @Size(max = 64) String ruleCode,
            @NotBlank @Size(max = 128) String ruleName,
            @NotBlank @Size(max = 32) String ruleType,
            @NotBlank @Size(max = 32) String scopeType,
            @Size(max = 20000) String scopeJson,
            @Size(max = 20000) String conditionJson,
            @Size(max = 20000) String actionJson,
            @Min(-100000) @Max(100000) Integer priority,
            @Size(max = 24) String stackingPolicy,
            LocalDateTime effectiveFrom,
            LocalDateTime effectiveTo
    ) {
        PriceRuleCommand toCommand() {
            return new PriceRuleCommand(ruleCode, ruleName, ruleType, scopeType,
                    scopeJson, conditionJson, actionJson, priority, stackingPolicy,
                    effectiveFrom, effectiveTo);
        }
    }

    public record RuleStatusRequest(
            @NotNull @Min(0) @Max(1) Integer status
    ) {}
}
