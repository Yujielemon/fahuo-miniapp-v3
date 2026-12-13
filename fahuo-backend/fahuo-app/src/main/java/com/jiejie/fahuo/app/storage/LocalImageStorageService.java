package com.jiejie.fahuo.app.storage;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix = "fahuo.storage", name = "provider", havingValue = "local", matchIfMissing = true)
public class LocalImageStorageService implements ImageStorageService {
    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    private static final Set<String> ALLOWED_USAGES = Set.of("cover", "detail", "sku", "avatar", "logo");

    private final Path root;
    private final String publicBaseUrl;

    public LocalImageStorageService(
            @Value("${fahuo.storage.local-root:/var/lib/fahuo/uploads}") String localRoot,
            @Value("${fahuo.storage.public-base-url:}") String publicBaseUrl
    ) {
        this.root = Path.of(localRoot).toAbsolutePath().normalize();
        this.publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.replaceAll("/+$", "");
    }

    @Override
    public ImageStorageService.StoredImage store(long merchantId, String usage, MultipartFile file) {
        if (merchantId <= 0) {
            throw BusinessException.badRequest("IMAGE_MERCHANT_INVALID", "商家信息无效");
        }
        if (!ALLOWED_USAGES.contains(usage == null ? "" : usage.toLowerCase(Locale.ROOT))) {
            throw BusinessException.badRequest("IMAGE_USAGE_INVALID", "图片用途仅支持 cover、detail、sku");
        }
        if (file == null || file.isEmpty()) {
            throw BusinessException.badRequest("IMAGE_FILE_EMPTY", "请选择要上传的图片");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw BusinessException.badRequest("IMAGE_FILE_TOO_LARGE", "单张图片不能超过10MB");
        }

        final byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("读取上传图片失败", ex);
        }
        ImageFormat format = detectFormat(bytes);
        if (format == null) {
            throw BusinessException.badRequest("IMAGE_TYPE_NOT_ALLOWED", "仅支持真实的 JPEG、PNG、WebP 图片文件");
        }

        String safeUsage = usage.toLowerCase(Locale.ROOT);
        String fileName = UUID.randomUUID() + format.extension();
        boolean customerAvatar = "avatar".equals(safeUsage);
        Path directory = (customerAvatar ? root.resolve("customers") : root.resolve("products"))
                .resolve(Long.toString(merchantId))
                .resolve(customerAvatar ? "avatar" : safeUsage)
                .normalize();
        Path destination = directory.resolve(fileName).normalize();

        if (!directory.startsWith(root) || !destination.startsWith(root)) {
            throw BusinessException.badRequest("IMAGE_PATH_INVALID", "图片存储路径无效");
        }

        Path temporaryFile = null;
        try {
            Files.createDirectories(directory);
            temporaryFile = Files.createTempFile(directory, ".upload-", ".tmp");
            try {
                Files.setPosixFilePermissions(
                        temporaryFile,
                        PosixFilePermissions.fromString("rw-r-----")
                );
            } catch (UnsupportedOperationException ignored) {
                // The production host is Linux; retain the platform default elsewhere.
            }
            Files.write(temporaryFile, bytes, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temporaryFile, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporaryFile, destination);
            }
            temporaryFile = null;
        } catch (IOException ex) {
            throw new IllegalStateException("保存商品图片失败", ex);
        } finally {
            if (temporaryFile != null) {
                try {
                    Files.deleteIfExists(temporaryFile);
                } catch (IOException ignored) {
                    // A leftover temporary file is cleaned by the storage maintenance task.
                }
            }
        }

        String relativeUrl = customerAvatar
                ? "/uploads/customers/" + merchantId + "/avatar/" + fileName
                : "/uploads/products/" + merchantId + "/" + safeUsage + "/" + fileName;
        String url = publicBaseUrl.isBlank() ? relativeUrl : publicBaseUrl + relativeUrl;
        return new ImageStorageService.StoredImage(url, format.contentType(), bytes.length);
    }

    private ImageFormat detectFormat(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xff) == 0xff
                && (bytes[1] & 0xff) == 0xd8
                && (bytes[2] & 0xff) == 0xff) {
            return new ImageFormat(".jpg", "image/jpeg");
        }
        if (bytes.length >= 8
                && (bytes[0] & 0xff) == 0x89
                && bytes[1] == 0x50
                && bytes[2] == 0x4e
                && bytes[3] == 0x47
                && bytes[4] == 0x0d
                && bytes[5] == 0x0a
                && bytes[6] == 0x1a
                && bytes[7] == 0x0a) {
            return new ImageFormat(".png", "image/png");
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return new ImageFormat(".webp", "image/webp");
        }
        return null;
    }

    private record ImageFormat(String extension, String contentType) {}

}
