package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/consumer/orders/{no}/aftersale")
public class ConsumerAftersaleController {
    private final AdminAftersaleService service;

    public ConsumerAftersaleController(AdminAftersaleService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<AdminAftersaleService.ConsumerView> get(
            @AuthenticationPrincipal ConsumerPrincipal principal, @PathVariable String no) {
        return ApiResponse.success(service.consumerGet(principal, no));
    }

    @GetMapping("/{id}/events")
    public ApiResponse<List<AdminAftersaleService.ConsumerEvent>> events(
            @AuthenticationPrincipal ConsumerPrincipal principal, @PathVariable String no,
            @PathVariable @Min(1) long id) {
        return ApiResponse.success(service.consumerEvents(principal, no, id));
    }

    @PostMapping
    public ApiResponse<AdminAftersaleService.ConsumerView> submit(
            @AuthenticationPrincipal ConsumerPrincipal principal, @PathVariable String no,
            @RequestBody Reason command) {
        return ApiResponse.success(service.submit(principal, no, command.reason()));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<AdminAftersaleService.ConsumerView> cancel(
            @AuthenticationPrincipal ConsumerPrincipal principal, @PathVariable String no,
            @PathVariable @Min(1) long id) {
        return ApiResponse.success(service.cancel(principal, no, id));
    }

    @PostMapping("/{id}/return")
    public ApiResponse<AdminAftersaleService.ConsumerView> sendReturn(
            @AuthenticationPrincipal ConsumerPrincipal principal, @PathVariable String no,
            @PathVariable @Min(1) long id, @RequestBody Tracking command) {
        return ApiResponse.success(service.sendReturn(principal, no, id, command.carrier(), command.tracking()));
    }

    public record Reason(String reason) {}
    public record Tracking(String carrier, String tracking) {}
}
