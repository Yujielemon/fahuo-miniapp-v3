package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.product.ProductCatalogService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class ProductController {
    private final ProductCatalogService productCatalogService;

    public ProductController(ProductCatalogService productCatalogService) {
        this.productCatalogService = productCatalogService;
    }

    @GetMapping("/products/search")
    public ApiResponse<List<ProductCatalogService.ProductSearchItem>> search(
            @RequestParam("q") String keyword
    ) {
        return ApiResponse.success(productCatalogService.search(keyword));
    }

    @GetMapping("/products/catalog")
    public ApiResponse<ProductCatalogService.CatalogPage> catalog(
            @RequestParam(required=false) Integer afterSort,
            @RequestParam(required=false) Long afterId,
            @RequestParam(defaultValue="12") int size) {
        return ApiResponse.success(productCatalogService.catalog(afterSort,afterId,size));
    }

    @GetMapping("/products/{productId}")
    public ApiResponse<ProductCatalogService.ProductDetail> getProduct(
            @PathVariable long productId
    ) {
        return ApiResponse.success(productCatalogService.getProduct(productId));
    }

    @GetMapping("/skus/{skuId}")
    public ApiResponse<ProductCatalogService.SkuDetail> getSku(
            @PathVariable long skuId,
            @RequestParam(required = false) Integer quantity
    ) {
        return ApiResponse.success(productCatalogService.getSku(
                skuId, quantity == null ? 1 : quantity));
    }
}
