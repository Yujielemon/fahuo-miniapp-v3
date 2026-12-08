package com.jiejie.fahuo.app.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class LocalImageStorageServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void storesPngUnderMerchantAndUsageDirectory() throws Exception {
        LocalImageStorageService storage =
                new LocalImageStorageService(temporaryDirectory.toString(), "https://files.example.test");
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII="
        );
        MockMultipartFile file = new MockMultipartFile(
                "file", "cover.png", "image/png", png
        );

        ImageStorageService.StoredImage stored = storage.store(7, "cover", file);

        assertTrue(stored.url().startsWith(
                "https://files.example.test/uploads/products/7/cover/"
        ));
        assertEquals("image/png", stored.contentType());
        assertEquals(png.length, stored.sizeBytes());
        Path storedFile = temporaryDirectory.resolve(
                stored.url().substring("https://files.example.test/uploads/".length())
        );
        assertTrue(Files.isRegularFile(storedFile));
        assertArrayEquals(png, Files.readAllBytes(storedFile));
    }


    @Test
    void storesAvatarUnderCustomerDirectory() throws Exception {
        LocalImageStorageService storage =
                new LocalImageStorageService(temporaryDirectory.toString(), "https://files.example.test");
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII="
        );
        MockMultipartFile file = new MockMultipartFile("file", "avatar.png", "image/png", png);

        ImageStorageService.StoredImage stored = storage.store(7, "avatar", file);

        assertTrue(stored.url().startsWith(
                "https://files.example.test/uploads/customers/7/avatar/"
        ));
        assertEquals("image/png", stored.contentType());
        Path storedFile = temporaryDirectory.resolve(
                stored.url().substring("https://files.example.test/uploads/".length())
        );
        assertTrue(Files.isRegularFile(storedFile));
        assertArrayEquals(png, Files.readAllBytes(storedFile));
    }

    @Test
    void rejectsNonImageContentEvenWhenFilenameLooksLikePng() {
        LocalImageStorageService storage =
                new LocalImageStorageService(temporaryDirectory.toString(), "");
        MockMultipartFile file = new MockMultipartFile(
                "file", "fake.png", "image/png", "<script>alert(1)</script>".getBytes()
        );

        assertThrows(RuntimeException.class, () -> storage.store(1, "detail", file));
    }

    @Test
    void rejectsUnknownUsage() {
        LocalImageStorageService storage =
                new LocalImageStorageService(temporaryDirectory.toString(), "");
        MockMultipartFile file = new MockMultipartFile(
                "file", "cover.png", "image/png", new byte[]{1, 2, 3}
        );

        assertThrows(RuntimeException.class, () -> storage.store(1, "../cover", file));
    }
}
