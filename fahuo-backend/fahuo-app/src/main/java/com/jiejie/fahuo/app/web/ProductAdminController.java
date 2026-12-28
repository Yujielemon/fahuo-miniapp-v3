package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.product.ProductManagementService;
import com.jiejie.fahuo.product.ProductBasePriceService;
import com.jiejie.fahuo.product.ProductManagementService.CategorySaveCommand;
import com.jiejie.fahuo.product.ProductManagementService.CategoryView;
import com.jiejie.fahuo.product.ProductManagementService.ImageCommand;
import com.jiejie.fahuo.product.ProductManagementService.ProductDetail;
import com.jiejie.fahuo.product.ProductManagementService.ProductPage;
import com.jiejie.fahuo.product.ProductManagementService.ProductSaveCommand;
import com.jiejie.fahuo.product.ProductManagementService.ProductListItem;
import com.jiejie.fahuo.product.ProductManagementService.ProductSkuView;
import com.jiejie.fahuo.product.ProductManagementService.SkuSaveCommand;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/admin")
public class ProductAdminController {
    private final ProductManagementService products;
    private final ProductBasePriceService basePrices;
    private final com.jiejie.fahuo.system.service.OperationLogService logs;

    public ProductAdminController(
            ProductManagementService products,
            ProductBasePriceService basePrices,
            com.jiejie.fahuo.system.service.OperationLogService logs
    ) {
        this.products = products;
        this.basePrices = basePrices;
        this.logs = logs;
    }

    @GetMapping("/products")
    @PreAuthorize("hasAuthority('PRODUCT_READ')")
    public ApiResponse<ProductPage> listProducts(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) @Min(0) @Max(1) Integer status,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize
    ) {
        ProductPage result = products.listProducts(
                principal.merchantId(), q, status, categoryId, page, pageSize
        );
        if (principal.permissions().contains("PRICE_READ")) {
            return ApiResponse.success(result);
        }
        List<ProductListItem> maskedItems = result.items().stream()
                .map(item -> new ProductListItem(
                        item.id(), item.productName(), item.styleCode(), item.categoryId(),
                        item.categoryName(), item.status(), item.sortOrder(), item.coverImageUrl(),
                        null, item.skuCount(), item.activeSkuCount(), item.updatedAt()))
                .toList();
        return ApiResponse.success(new ProductPage(
                maskedItems, result.total(), result.page(), result.pageSize()));
    }

    @GetMapping("/products/{id}")
    @PreAuthorize("hasAuthority('PRODUCT_READ')")
    public ApiResponse<ProductDetail> getProduct(
            @AuthenticationPrincipal StaffPrincipal principal,
            @PathVariable long id
    ) {
        ProductDetail detail = products.getProduct(principal.merchantId(), id);
        if (principal.permissions().contains("PRICE_READ")) {
            return ApiResponse.success(detail);
        }
        List<ProductSkuView> maskedSkus = detail.skus().stream()
                .map(sku -> new ProductSkuView(
                        sku.id(), sku.skuCode(), sku.colorName(), sku.sizeName(),
                        sku.specificationJson(), sku.imageUrl(), null, sku.status(), sku.sortOrder()))
                .toList();
        return ApiResponse.success(new ProductDetail(
                detail.id(), detail.categoryId(), detail.categoryName(), detail.productName(),
                detail.styleCode(), detail.subtitle(), detail.description(), detail.detailContent(),
                detail.coverImageUrl(), null, detail.status(), detail.sortOrder(),
                detail.updatedAt(), maskedSkus, detail.images()));
    }

    @PostMapping("/products")
    @PreAuthorize("hasAuthority('PRODUCT_CREATE')")
    public ApiResponse<Long> createProduct(
            @Valid @RequestBody ProductRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        long id = products.createProduct(principal.merchantId(), request.toCommand());
        record(principal, servletRequest, "CREATE", "PRODUCT", id,
                "新增商品：" + request.productName());
        return ApiResponse.success(id);
    }

    @PutMapping("/products/{id}")
    @PreAuthorize("hasAuthority('PRODUCT_UPDATE')")
    public ApiResponse<Void> updateProduct(
            @PathVariable long id,
            @Valid @RequestBody ProductRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        products.updateProduct(principal.merchantId(), id, request.toCommand());
        record(principal, servletRequest, "UPDATE", "PRODUCT", id,
                "编辑商品：" + request.productName());
        return ApiResponse.success();
    }

    @PutMapping("/products/{id}/base-price")
    @PreAuthorize("hasAuthority('PRICE_ADJUST') and hasAuthority('PRICE_READ')")
    public ApiResponse<Void> updateProductBasePrice(
            @PathVariable long id,
            @Valid @RequestBody BasePriceRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        basePrices.setProductBasePrice(principal.merchantId(), id, request.basePrice());
        record(principal, servletRequest, "UPDATE_BASE_PRICE", "PRODUCT", id,
                "调整商品基础价格");
        return ApiResponse.success();
    }

    @PutMapping("/skus/{skuId}/base-price")
    @PreAuthorize("hasAuthority('PRICE_ADJUST')")
    public ApiResponse<Void> updateSkuBasePrice(
            @PathVariable long skuId,
            @Valid @RequestBody BasePriceRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        basePrices.setSkuBasePrice(principal.merchantId(), skuId, request.basePrice());
        record(principal, servletRequest, "UPDATE_BASE_PRICE", "PRODUCT_SKU", skuId,
                "调整规格基础价格");
        return ApiResponse.success();
    }

    @PostMapping("/products/{id}/publish")
    @PreAuthorize("hasAuthority('PRODUCT_PUBLISH')")
    public ApiResponse<Void> publish(
            @PathVariable long id,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        products.setProductStatus(principal.merchantId(), id, true);
        record(principal, servletRequest, "PUBLISH", "PRODUCT", id, "商品上架");
        return ApiResponse.success();
    }

    @PostMapping("/products/{id}/unpublish")
    @PreAuthorize("hasAuthority('PRODUCT_PUBLISH')")
    public ApiResponse<Void> unpublish(
            @PathVariable long id,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        products.setProductStatus(principal.merchantId(), id, false);
        record(principal, servletRequest, "UNPUBLISH", "PRODUCT", id, "商品下架");
        return ApiResponse.success();
    }

    @PostMapping("/products/{id}/skus")
    @PreAuthorize("hasAuthority('PRODUCT_SKU_MANAGE')")
    public ApiResponse<Long> createSku(
            @PathVariable long id,
            @Valid @RequestBody SkuRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        var result = products.createSku(principal.merchantId(), id, request.toCommand());
        recordRenamedDeletedSku(principal, servletRequest, result.renamedDeletedSku());
        record(principal, servletRequest, "CREATE_SKU", "PRODUCT_SKU", result.skuId(),
                "新增商品规格：" + request.skuCode());
        return ApiResponse.success(result.skuId());
    }

    @PutMapping("/skus/{skuId}")
    @PreAuthorize("hasAuthority('PRODUCT_SKU_MANAGE')")
    public ApiResponse<Void> updateSku(
            @PathVariable long skuId,
            @Valid @RequestBody SkuRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        var result = products.updateSku(principal.merchantId(), skuId, request.toCommand());
        recordRenamedDeletedSku(principal, servletRequest, result.renamedDeletedSku());
        record(principal, servletRequest, "UPDATE_SKU", "PRODUCT_SKU", skuId,
                "编辑商品规格：" + request.skuCode());
        return ApiResponse.success();
    }

    @DeleteMapping("/skus/{skuId}")
    @PreAuthorize("hasAuthority('PRODUCT_SKU_MANAGE')")
    public ApiResponse<Void> deleteSku(
            @PathVariable long skuId,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        String skuCode = products.deleteSku(principal.merchantId(), skuId);
        record(principal, servletRequest, "DELETE_SKU", "PRODUCT_SKU", skuId,
                "删除商品规格（逻辑删除）：" + skuCode);
        return ApiResponse.success();
    }

    @PutMapping("/products/{id}/images")
    @PreAuthorize("hasAuthority('PRODUCT_UPDATE')")
    public ApiResponse<Void> replaceImages(
            @PathVariable long id,
            @Valid @RequestBody ImageListRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        List<ImageCommand> commands = request.images().stream()
                .map(item -> new ImageCommand(item.imageUrl(), item.sortOrder()))
                .toList();
        products.replaceImages(principal.merchantId(), id, commands);
        record(principal, servletRequest, "UPDATE_IMAGES", "PRODUCT", id, "更新商品图片");
        return ApiResponse.success();
    }

    @GetMapping("/categories")
    @PreAuthorize("hasAuthority('PRODUCT_READ')")
    public ApiResponse<List<CategoryView>> listCategories(
            @AuthenticationPrincipal StaffPrincipal principal
    ) {
        return ApiResponse.success(products.listCategories(principal.merchantId()));
    }

    @PostMapping("/categories")
    @PreAuthorize("hasAuthority('PRODUCT_CATEGORY_MANAGE')")
    public ApiResponse<Long> createCategory(
            @Valid @RequestBody CategoryRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        long id = products.createCategory(principal.merchantId(), request.toCommand());
        record(principal, servletRequest, "CREATE", "PRODUCT_CATEGORY", id,
                "新增商品分类：" + request.categoryName());
        return ApiResponse.success(id);
    }

    @PutMapping("/categories/{id}")
    @PreAuthorize("hasAuthority('PRODUCT_CATEGORY_MANAGE')")
    public ApiResponse<Void> updateCategory(
            @PathVariable long id,
            @Valid @RequestBody CategoryRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        products.updateCategory(principal.merchantId(), id, request.toCommand());
        record(principal, servletRequest, "UPDATE", "PRODUCT_CATEGORY", id,
                "编辑商品分类：" + request.categoryName());
        return ApiResponse.success();
    }

    @PatchMapping("/categories/{id}/status")
    @PreAuthorize("hasAuthority('PRODUCT_CATEGORY_MANAGE')")
    public ApiResponse<Void> updateCategoryStatus(
            @PathVariable long id,
            @Valid @RequestBody CategoryStatusRequest request,
            @AuthenticationPrincipal StaffPrincipal principal,
            HttpServletRequest servletRequest
    ) {
        products.setCategoryStatus(principal.merchantId(), id, request.status());
        record(principal, servletRequest, "UPDATE_STATUS", "PRODUCT_CATEGORY", id, "修改商品分类状态");
        return ApiResponse.success();
    }

    private void recordRenamedDeletedSku(StaffPrincipal principal, HttpServletRequest request,
                                         com.jiejie.fahuo.product.ProductManagementService.RenamedDeletedSku renamed) {
        if (renamed == null) return;
        record(principal, request, "RENAME_DELETED_SKU", "PRODUCT_SKU", renamed.skuId(),
                "已删除规格改名保留以释放编号：" + renamed.originalCode()
                        + " -> " + renamed.reservedCode());
    }

    private void record(StaffPrincipal principal, HttpServletRequest request,
                        String action, String targetType, Long targetId, String description) {
        String ip = request.getHeader("X-Real-IP");
        if (ip == null || ip.isBlank()) ip = request.getRemoteAddr();
        logs.record(principal.merchantId(), principal.staffId(), "PRODUCT", action,
                targetType, targetId, description, ip, request.getHeader("User-Agent"));
    }

    public record ProductRequest(
            @NotBlank @Size(max = 128) String productName,
            @NotBlank @Size(max = 64) String styleCode,
            Long categoryId,
            @Size(max = 255) String subtitle,
            String description,
            String detailContent,
            @Size(max = 512) String coverImageUrl,
            @Min(0) Integer sortOrder
    ) {
        ProductSaveCommand toCommand() {
            return new ProductSaveCommand(productName, styleCode, categoryId, subtitle,
                    description, detailContent, coverImageUrl, sortOrder);
        }
    }

    public record SkuRequest(
            @NotBlank @Size(max = 64) String skuCode,
            @Size(max = 64) String colorName,
            @Size(max = 64) String sizeName,
            @Size(max = 4000) String specificationJson,
            @Size(max = 512) String imageUrl,
            @Min(0) @Max(1) Integer status,
            @Min(0) Integer sortOrder
    ) {
        SkuSaveCommand toCommand() {
            return new SkuSaveCommand(skuCode, colorName, sizeName, specificationJson,
                    imageUrl, status, sortOrder);
        }
    }

    public record BasePriceRequest(
            @Digits(integer = 10, fraction = 2)
            @DecimalMin(value = "0.00", inclusive = true)
            BigDecimal basePrice
    ) {}

    public record CategoryRequest(
            @NotBlank @Size(max = 64) String categoryName,
            Long parentId,
            @Min(0) Integer sortOrder,
            @Min(0) @Max(1) Integer status
    ) {
        CategorySaveCommand toCommand() {
            return new CategorySaveCommand(categoryName, parentId, sortOrder, status);
        }
    }

    public record CategoryStatusRequest(
            @NotNull @Min(0) @Max(1) Integer status
    ) {}

    public record ImageListRequest(
            @NotNull @Size(max = 30) List<@Valid ImageRequest> images
    ) {}

    public record ImageRequest(
            @NotBlank @Size(max = 512) String imageUrl,
            @Min(0) Integer sortOrder
    ) {}
}
