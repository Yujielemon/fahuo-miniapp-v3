package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerCartService.CartView;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/v1/consumer/cart")
public class ConsumerCartController {
    private final ConsumerCartService carts;

    public ConsumerCartController(ConsumerCartService carts) {
        this.carts = carts;
    }

    @GetMapping
    public ApiResponse<CartView> getCart(
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(carts.getCart(principal));
    }

    @PostMapping("/items")
    public ApiResponse<CartView> addItem(
            @Valid @RequestBody AddCartItemRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(request.requestKey()==null
                ?carts.addItem(principal,request.skuId(),request.quantity(),request.livestreamActivityId())
                :carts.addItemOnce(principal,request.skuId(),request.quantity(),request.livestreamActivityId(),request.requestKey()));
    }

    @PostMapping("/buy-now")
    public ApiResponse<CartView> buyNow(@Valid @RequestBody AddCartItemRequest request,
                                        @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(carts.prepareBuyNow(principal,request.skuId(),request.quantity(),request.livestreamActivityId()));
    }

    @PutMapping("/items/{itemId}/sku")
    public ApiResponse<CartView> replace(@PathVariable @Min(1) long itemId,@Valid @RequestBody ReplaceRequest r,@AuthenticationPrincipal ConsumerPrincipal p){
        return ApiResponse.success(carts.replaceSku(p,itemId,r.expectedSkuId(),r.expectedQuantity(),r.expectedActivityId(),r.skuId(),r.removeActivity()));
    }
    @PostMapping("/items/batch-remove")
    public ApiResponse<CartView> remove(@RequestBody RemoveRequest r,@AuthenticationPrincipal ConsumerPrincipal p){
        return ApiResponse.success(carts.removeItems(p,r.itemIds()));
    }
    public record ReplaceRequest(@NotNull @Min(1) Long expectedSkuId,@NotNull @Min(1) @Max(999) Integer expectedQuantity,@Min(1) Long expectedActivityId,@NotNull @Min(1) Long skuId,@NotNull Boolean removeActivity){}
    public record RemoveRequest(java.util.List<Long> itemIds){}
    @PutMapping("/items/{itemId}/quantity")
    public ApiResponse<CartView> setQuantity(
            @PathVariable @Min(1) long itemId,
            @Valid @RequestBody SetQuantityRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(carts.setQuantity(principal, itemId, request.quantity()));
    }

    @PutMapping("/items/{itemId}/selection")
    public ApiResponse<CartView> setItemSelected(
            @PathVariable @Min(1) long itemId,
            @Valid @RequestBody SetSelectionRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(carts.setItemSelected(principal, itemId, request.selected()));
    }

    @PutMapping("/selection")
    public ApiResponse<CartView> setAllSelected(
            @Valid @RequestBody SetSelectionRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(carts.setAllSelected(principal, request.selected()));
    }

    @DeleteMapping("/items/{itemId}")
    public ApiResponse<CartView> removeItem(
            @PathVariable @Min(1) long itemId,
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(carts.removeItem(principal, itemId));
    }

    @DeleteMapping("/items")
    public ApiResponse<CartView> clear(
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        return ApiResponse.success(carts.clear(principal));
    }

    public record AddCartItemRequest(
            @NotNull @Min(1) Long skuId,
            @NotNull @Min(1) @Max(999) Integer quantity,
            @Min(1) Long livestreamActivityId,
            String requestKey
    ) {}

    public record SetQuantityRequest(
            @NotNull @Min(1) @Max(999) Integer quantity
    ) {}

    public record SetSelectionRequest(
            @NotNull Boolean selected
    ) {}
}
