package com.jiejie.fahuo.app.web;
import com.jiejie.fahuo.app.service.AdminAnalyticsService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
@RestController
@RequestMapping("/api/v1/admin/analytics")
@PreAuthorize("hasAuthority('ANALYTICS_READ')")
public class AdminAnalyticsController{
    private final AdminAnalyticsService s;
    public AdminAnalyticsController(AdminAnalyticsService s){this.s=s;}
    @GetMapping("/dashboard") public ApiResponse<AdminAnalyticsService.Dashboard> dashboard(@AuthenticationPrincipal StaffPrincipal p,@RequestParam LocalDate from,@RequestParam LocalDate to){return ApiResponse.success(s.dashboard(p.merchantId(),from,to));}
    @GetMapping("/rankings") public ApiResponse<AdminAnalyticsService.Rankings> rankings(@AuthenticationPrincipal StaffPrincipal p,@RequestParam LocalDate from,@RequestParam LocalDate to){return ApiResponse.success(s.rankings(p.merchantId(),from,to));}
    @GetMapping("/export") @PreAuthorize("hasAuthority('ANALYTICS_READ') and hasAuthority('ANALYTICS_EXPORT')")
    public ResponseEntity<byte[]> export(@AuthenticationPrincipal StaffPrincipal p,@RequestParam LocalDate from,@RequestParam LocalDate to){
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=analytics-"+from+"-"+to+".xlsx")
            .header(HttpHeaders.CACHE_CONTROL,"no-store").body(s.export(p.merchantId(),p.staffId(),from,to));
    }
}
