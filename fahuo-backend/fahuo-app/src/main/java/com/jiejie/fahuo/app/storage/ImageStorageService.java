package com.jiejie.fahuo.app.storage;

import org.springframework.web.multipart.MultipartFile;

public interface ImageStorageService {
    StoredImage store(long merchantId, String usage, MultipartFile file);

    record StoredImage(String url, String contentType, long sizeBytes) {}
}
