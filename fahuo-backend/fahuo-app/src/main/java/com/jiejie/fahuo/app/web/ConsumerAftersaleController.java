package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/v1/consumer/orders/{no}/aftersale")
public class ConsumerAftersaleController{
    private final AdminAftersaleService s;
    public ConsumerAftersaleController(AdminAftersaleService s){this.s=s;}
    @GetMapping public ApiResponse<AdminAftersaleService.ConsumerView> get(@AuthenticationPrincipal ConsumerPrincipal p,@PathVariable String no){return ApiResponse.success(s.consumerGet(p,no));}
    @PostMapping public ApiResponse<AdminAftersaleService.ConsumerView> submit(@AuthenticationPrincipal ConsumerPrincipal p,@PathVariable String no,@RequestBody Reason c){return ApiResponse.success(s.submit(p,no,c.reason()));}
    @PostMapping("/{id}/cancel") public ApiResponse<AdminAftersaleService.ConsumerView> cancel(@AuthenticationPrincipal ConsumerPrincipal p,@PathVariable String no,@PathVariable long id){return ApiResponse.success(s.cancel(p,no,id));}
    @PostMapping("/{id}/return") public ApiResponse<AdminAftersaleService.ConsumerView> send(@AuthenticationPrincipal ConsumerPrincipal p,@PathVariable String no,@PathVariable long id,@RequestBody Tracking c){return ApiResponse.success(s.sendReturn(p,no,id,c.carrier(),c.tracking()));}
    public record Reason(String reason){}
    public record Tracking(String carrier,String tracking){}
}
