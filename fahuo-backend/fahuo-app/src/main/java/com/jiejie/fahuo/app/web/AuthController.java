package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.auth.dto.AuthTokenResponse;
import com.jiejie.fahuo.auth.dto.LoginRequest;
import com.jiejie.fahuo.auth.dto.LogoutRequest;
import com.jiejie.fahuo.auth.dto.RefreshRequest;
import com.jiejie.fahuo.auth.dto.UserProfile;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.auth.service.AuthService;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ApiResponse<AuthTokenResponse> login(@Valid @RequestBody LoginRequest request,
                                                HttpServletRequest servletRequest) {
        return ApiResponse.success(authService.login(request, clientIp(servletRequest),
                servletRequest.getHeader("User-Agent")));
    }

    @PostMapping("/refresh")
    public ApiResponse<AuthTokenResponse> refresh(@Valid @RequestBody RefreshRequest request,
                                                  HttpServletRequest servletRequest) {
        return ApiResponse.success(authService.refresh(request.refreshToken(), clientIp(servletRequest),
                servletRequest.getHeader("User-Agent")));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@Valid @RequestBody LogoutRequest request,
                                     @AuthenticationPrincipal StaffPrincipal principal) {
        // accessToken 过期时 principal 为空，仍凭 refreshToken 注销整个会话族，
        // 避免前端为退出先刷新、把后继令牌留在服务端
        authService.logout(request.refreshToken(), principal == null ? null : principal.staffId());
        return ApiResponse.success();
    }

    @GetMapping("/me")
    public ApiResponse<UserProfile> me(@AuthenticationPrincipal StaffPrincipal principal) {
        return ApiResponse.success(authService.profile(principal));
    }

    private String clientIp(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        return realIp == null || realIp.isBlank() ? request.getRemoteAddr() : realIp;
    }
}
