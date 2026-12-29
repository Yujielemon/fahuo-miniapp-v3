package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.service.SharePaymentService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Back-office share links and share-order review. Reviewers see the real
 * product/SKU/customer/address/amount; consumers never do.
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminShareController {
    private final ShareOrderService share;
    private final SharePaymentService sharePayments;

    public AdminShareController(ShareOrderService share, SharePaymentService sharePayments) {
        this.share = share;
        this.sharePayments = sharePayments;
    }

    @PostMapping("/share-links")
    @PreAuthorize("hasAuthority('SHARE_LINK_MANAGE')")
    public ApiResponse<ShareOrderService.LinkView> createLink(
            @AuthenticationPrincipal StaffPrincipal p, @RequestBody LinkRequest body) {
        return ApiResponse.success(share.createLink(p.merchantId(), p.staffId(), body.toCommand()));
    }

    @GetMapping("/share-links")
    @PreAuthorize("hasAuthority('SHARE_LINK_MANAGE') or hasAuthority('SHARE_ORDER_REVIEW')")
    public ApiResponse<ShareOrderService.Page<ShareOrderService.LinkView>> listLinks(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestParam(required = false) Long productId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(share.listLinks(p.merchantId(), productId, status, page, pageSize));
    }

    @PutMapping("/share-links/{id}")
    @PreAuthorize("hasAuthority('SHARE_LINK_MANAGE')")
    public ApiResponse<ShareOrderService.LinkView> updateLink(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id,
            @RequestBody LinkRequest body) {
        return ApiResponse.success(share.updateLink(p.merchantId(), p.staffId(), id, body.toCommand()));
    }

    @PutMapping("/share-links/product-visibility")
    @PreAuthorize("hasAuthority('SHARE_LINK_MANAGE')")
    public ApiResponse<Void> productVisibility(
            @AuthenticationPrincipal StaffPrincipal p, @RequestBody VisibilityRequest body) {
        share.setProductVisibility(p.merchantId(), p.staffId(),
                body.productId() == null ? 0 : body.productId(), body.visibility());
        return ApiResponse.success();
    }

    @GetMapping("/share-orders")
    @PreAuthorize("hasAuthority('SHARE_ORDER_REVIEW')")
    public ApiResponse<ShareOrderService.Page<ShareOrderService.AdminShareOrderView>> listOrders(
            @AuthenticationPrincipal StaffPrincipal p,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(share.listForReview(p.merchantId(), status, page, pageSize));
    }

    @GetMapping("/share-orders/{id}")
    @PreAuthorize("hasAuthority('SHARE_ORDER_REVIEW')")
    public ApiResponse<ShareOrderService.AdminShareOrderView> detail(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(share.detail(p.merchantId(), id));
    }

    @GetMapping("/share-orders/{id}/sku-options")
    @PreAuthorize("hasAuthority('SHARE_ORDER_REVIEW')")
    public ApiResponse<List<ShareOrderService.SkuOption>> skuOptions(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id) {
        return ApiResponse.success(share.skuOptions(p.merchantId(), id));
    }

    @PostMapping("/share-orders/{id}/review")
    @PreAuthorize("hasAuthority('SHARE_ORDER_REVIEW')")
    public ApiResponse<ShareOrderService.AdminShareOrderView> review(
            @AuthenticationPrincipal StaffPrincipal p, @PathVariable long id,
            @RequestBody ReviewRequest body) {
        var result = share.review(p.merchantId(), p.staffId(), id,
                new ShareOrderService.ReviewCommand(body.action(), body.skuId(),
                        body.amountApproved(), body.freight(), body.reviewRemark()));
        // Reject / lowered total queued a refund inside the review
        // transaction; execute just this order's refunds off-thread
        // (the scheduled sweep retries anything dropped).
        sharePayments.triggerPendingRefunds(p.merchantId(), id);
        return ApiResponse.success(result);
    }

    public record LinkRequest(Long productId, String title, String imageUrl, String status,
                              LocalDateTime expireAt, Boolean markShareOnly) {
        ShareOrderService.LinkCommand toCommand() {
            return new ShareOrderService.LinkCommand(productId, title, imageUrl, status,
                    expireAt, markShareOnly);
        }
    }

    public record VisibilityRequest(Long productId, String visibility) {}

    public record ReviewRequest(String action, Long skuId, BigDecimal amountApproved,
                                BigDecimal freight, String reviewRemark) {}
}
