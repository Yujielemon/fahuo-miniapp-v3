package com.jiejie.fahuo.app.logistics;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class Kuaidi100CredentialCipherTest {
    @Test
    void encryptsAndDecryptsWithRandomNonce() {
        String key=Base64.getEncoder().encodeToString(new byte[32]);
        Kuaidi100CredentialCipher cipher=new Kuaidi100CredentialCipher(key);
        String plain="{\"partnerId\":\"网点编号\",\"partnerSecret\":\"not-a-real-secret\"}";
        String first=cipher.encrypt(plain);
        String second=cipher.encrypt(plain);
        assertTrue(cipher.configured());
        assertNotEquals(plain,first);
        assertNotEquals(first,second);
        assertEquals(plain,cipher.decrypt(first));
        assertEquals(plain,cipher.decrypt(second));
    }

    @Test
    void refusesMissingOrInvalidEncryptionKey() {
        Kuaidi100CredentialCipher missing=new Kuaidi100CredentialCipher("");
        assertFalse(missing.configured());
        assertThrows(IllegalStateException.class,()->missing.encrypt("secret"));
        assertThrows(IllegalStateException.class,()->new Kuaidi100CredentialCipher("not-base64"));
        assertThrows(IllegalStateException.class,()->new Kuaidi100CredentialCipher(
                Base64.getEncoder().encodeToString(new byte[16])));
    }

    @Test
    void rejectsTamperedCiphertext() {
        Kuaidi100CredentialCipher cipher=new Kuaidi100CredentialCipher(
                Base64.getEncoder().encodeToString(new byte[32]));
        String encrypted=cipher.encrypt("sensitive");
        byte[] bytes=Base64.getDecoder().decode(encrypted);
        bytes[bytes.length-1]^=1;
        String tampered=Base64.getEncoder().encodeToString(bytes);
        assertThrows(IllegalStateException.class,()->cipher.decrypt(tampered));
    }
}
