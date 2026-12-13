package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerPhoneBindingService;
import com.jiejie.fahuo.app.service.WechatConsumerAuthService;
import com.jiejie.fahuo.app.storage.ImageStorageService;
import com.jiejie.fahuo.auth.dto.ConsumerAuthTokenResponse;
import com.jiejie.fahuo.auth.dto.ConsumerProfile;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.common.exception.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@Validated
public class ConsumerAuthController {
    private final WechatConsumerAuthService auth;
    private final ConsumerPhoneBindingService phoneBinding;
    private final ImageStorageService imageStorage;

    public ConsumerAuthController(
            WechatConsumerAuthService auth,
            ConsumerPhoneBindingService phoneBinding,
            ImageStorageService imageStorage) {
        this.auth = auth;
        this.phoneBinding = phoneBinding;
        this.imageStorage = imageStorage;
    }

    @PostMapping("/api/v1/auth/wechat/login")
    public ApiResponse<ConsumerAuthTokenResponse> login(
            @Valid @RequestBody WechatLoginRequest request,
            HttpServletRequest servletRequest) {
        return ApiResponse.success(auth.login(
                request.code(), clientIp(servletRequest), servletRequest.getHeader("User-Agent")));
    }

    @PostMapping("/api/v1/auth/wechat/refresh")
    public ApiResponse<ConsumerAuthTokenResponse> refresh(
            @Valid @RequestBody WechatRefreshRequest request,
            HttpServletRequest servletRequest) {
        return ApiResponse.success(auth.refresh(
                request.refreshToken(), clientIp(servletRequest), servletRequest.getHeader("User-Agent")));
    }

    @PostMapping("/api/v1/auth/wechat/logout")
    public ApiResponse<Void> logout(
            @Valid @RequestBody WechatLogoutRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        auth.logout(request.refreshToken(), principal);
        return ApiResponse.success();
    }

    @GetMapping("/api/v1/consumer/me")
    public ApiResponse<ConsumerProfile> me(
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(auth.profile(principal));
    }

    @PutMapping("/api/v1/consumer/me")
    public ApiResponse<ConsumerProfile> updateProfile(
            @Valid @RequestBody ConsumerProfileUpdateRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(auth.updateProfile(principal, request.displayName()));
    }

    @PostMapping(value = "/api/v1/consumer/me/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ConsumerProfile> uploadAvatar(
            @AuthenticationPrincipal ConsumerPrincipal principal,
            @RequestParam("file") MultipartFile file) {
        if (principal == null) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        ImageStorageService.StoredImage stored = imageStorage.store(principal.merchantId(), "avatar", file);
        return ApiResponse.success(auth.updateAvatar(principal, stored.url()));
    }

    @PostMapping("/api/v1/consumer/me/phone")
    public ApiResponse<ConsumerPhoneBindingService.PhoneBindingResult> bindPhone(
            @Valid @RequestBody WechatPhoneRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(phoneBinding.bindWechatPhone(principal, request.code()));
    }

    private String clientIp(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        return realIp == null || realIp.isBlank() ? request.getRemoteAddr() : realIp;
    }

    public record WechatLoginRequest(@NotBlank @Size(max = 128) String code) {}
    public record WechatRefreshRequest(@NotBlank @Size(max = 256) String refreshToken) {}
    public record WechatLogoutRequest(@NotBlank @Size(max = 256) String refreshToken) {}
    public record ConsumerProfileUpdateRequest(@NotBlank @Size(max = 32) String displayName) {}
    public record WechatPhoneRequest(@NotBlank @Size(max = 512) String code) {}
}
