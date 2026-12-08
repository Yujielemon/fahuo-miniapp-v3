package com.jiejie.fahuo.app.logistics;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * AES-256-GCM envelope for courier-network account credentials.
 * The encryption key is supplied only through server environment/secret management.
 */
@Component
public class Kuaidi100CredentialCipher {
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    public Kuaidi100CredentialCipher(
            @Value("${KUAIDI100_ACCOUNT_ENCRYPTION_KEY_BASE64:}") String encodedKey) {
        byte[] decoded = new byte[0];
        if (StringUtils.hasText(encodedKey)) {
            try {
                decoded = Base64.getDecoder().decode(encodedKey.trim());
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("KUAIDI100_ACCOUNT_ENCRYPTION_KEY_BASE64 必须是有效 Base64", ex);
            }
            if (decoded.length != 32) {
                throw new IllegalStateException("KUAIDI100_ACCOUNT_ENCRYPTION_KEY_BASE64 解码后必须为32字节");
            }
        }
        this.key = decoded;
    }

    public boolean configured() {
        return key.length == 32;
    }

    public String encrypt(String plaintext) {
        requireConfigured();
        if (plaintext == null) {
            throw new IllegalArgumentException("待加密内容不能为空");
        }
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length)
                    .put(nonce).put(encrypted).array());
        } catch (Exception ex) {
            throw new IllegalStateException("快递账号凭证加密失败", ex);
        }
    }

    public String decrypt(String ciphertext) {
        requireConfigured();
        if (!StringUtils.hasText(ciphertext)) {
            throw new IllegalArgumentException("密文不能为空");
        }
        try {
            byte[] packed = Base64.getDecoder().decode(ciphertext);
            if (packed.length <= NONCE_BYTES + 16) {
                throw new IllegalArgumentException("密文格式无效");
            }
            ByteBuffer buffer = ByteBuffer.wrap(packed);
            byte[] nonce = new byte[NONCE_BYTES];
            buffer.get(nonce);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            return new String(cipher.doFinal(encrypted), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("快递账号凭证解密失败，请检查服务端加密密钥是否与保存时一致", ex);
        }
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new IllegalStateException("尚未配置 KUAIDI100_ACCOUNT_ENCRYPTION_KEY_BASE64，不能保存或读取快递账号密钥");
        }
    }
}
