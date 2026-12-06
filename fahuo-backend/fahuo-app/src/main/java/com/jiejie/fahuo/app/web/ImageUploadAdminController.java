package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.storage.LocalImageStorageService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/admin/uploads")
public class ImageUploadAdminController {
    private final LocalImageStorageService storage;

    public ImageUploadAdminController(LocalImageStorageService storage) {
        this.storage = storage;
    }

    @PostMapping(value = "/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAnyAuthority('PRODUCT_CREATE', 'PRODUCT_UPDATE', 'PRODUCT_SKU_MANAGE')")
    public ApiResponse<ImageUploadView> uploadImage(
            @AuthenticationPrincipal StaffPrincipal principal,
            @RequestParam("usage") String usage,
            @RequestParam("file") MultipartFile file
    ) {
        LocalImageStorageService.StoredImage stored =
                storage.store(principal.merchantId(), usage, file);
        return ApiResponse.success(new ImageUploadView(
                stored.url(), stored.contentType(), stored.sizeBytes()
        ));
    }

    public record ImageUploadView(String url, String contentType, long sizeBytes) {}
}
