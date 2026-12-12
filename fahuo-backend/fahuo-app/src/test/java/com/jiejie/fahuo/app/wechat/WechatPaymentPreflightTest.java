package com.jiejie.fahuo.app.wechat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class WechatPaymentPreflightTest {
    @TempDir Path directory;
    @Test void checksCallbacksAndRejectsCredentialsInUrl(){
        String p="/api/v1/payments/wechat/notify";
        assertTrue(WechatPaymentPreflight.validCallback("https://example.com"+p,p));
        assertFalse(WechatPaymentPreflight.validCallback("http://example.com"+p,p));
        assertFalse(WechatPaymentPreflight.validCallback("https://example.com:30001"+p,p));
        assertFalse(WechatPaymentPreflight.validCallback("https://user@example.com"+p,p));
        assertFalse(WechatPaymentPreflight.validCallback("https://example.com"+p+"?token=abc",p));
        assertFalse(WechatPaymentPreflight.validCallback("https://example.com/wrong",p));
    }
    @Test void blankConfigurationFailsWithoutNetwork(){
        var report=new WechatPaymentPreflight(new MockEnvironment()).report();
        assertFalse(report.localChecksPassed());
        assertFalse(report.paymentEnabled());
        assertFalse(report.newPaymentsEnabled());
    }
    @Test void publicKeyConfigurationAndPrivateKeyPermissions()throws Exception{
        var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);
        var keys=generator.generateKeyPair();
        Path privateFile=directory.resolve("private.pem"),publicFile=directory.resolve("public.pem");
        Files.writeString(privateFile,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----");
        Files.writeString(publicFile,"-----BEGIN PUBLIC KEY-----\n"+Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())+"\n-----END PUBLIC KEY-----");
        if(Files.getFileStore(privateFile).supportsFileAttributeView("posix"))Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("rw-------"));
        String p="fahuo.payment.wechat.";
        var env=new MockEnvironment().withProperty(p+"app-id","wx0123456789abcdef")
            .withProperty("fahuo.consumer.wechat.app-id","wx0123456789abcdef")
            .withProperty("fahuo.consumer.wechat.app-secret","a".repeat(32))
            .withProperty(p+"merchant-id","1900000001").withProperty(p+"merchant-serial-number","A".repeat(40))
            .withProperty(p+"api-v3-key","b".repeat(32)).withProperty(p+"private-key-path",privateFile.toString())
            .withProperty(p+"notify-url","https://example.com/api/v1/payments/wechat/notify")
            .withProperty(p+"verification-mode","PUBLIC_KEY").withProperty(p+"public-key-id","PUB_KEY_ID_123")
            .withProperty(p+"public-key-path",publicFile.toString());
        assertTrue(new WechatPaymentPreflight(env).report().localChecksPassed());
        env.setProperty(p+"new-payments-enabled","true");
        assertFalse(new WechatPaymentPreflight(env).report().localChecksPassed());
        env.setProperty(p+"enabled","true");
        assertTrue(new WechatPaymentPreflight(env).report().newPaymentsEnabled());
        env.setProperty(p+"enabled","false");
        env.setProperty(p+"new-payments-enabled","false");
        env.setProperty(p+"refund-enabled","true");
        assertFalse(new WechatPaymentPreflight(env).report().localChecksPassed());
        env.setProperty(p+"refund-enabled","false");
        env.setProperty(p+"api-v3-key","中".repeat(32));
        assertFalse(new WechatPaymentPreflight(env).report().localChecksPassed());
        env.setProperty(p+"api-v3-key","b".repeat(32));
        if(Files.getFileStore(privateFile).supportsFileAttributeView("posix")){
            Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("r--------"));
            assertTrue(new WechatPaymentPreflight(env).report().localChecksPassed(),
                    "Owner-read-only 0400 private key must be accepted");
            assertTrue(WechatPaymentPreflight.validMerchantPrivateKeyFile(privateFile.toString()));
            Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("rw-------"));
            assertTrue(new WechatPaymentPreflight(env).report().localChecksPassed(),
                    "Owner read/write 0600 private key must be accepted");
            assertTrue(WechatPaymentPreflight.validMerchantPrivateKeyFile(privateFile.toString()));
            Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("rw-r-----"));
            assertFalse(new WechatPaymentPreflight(env).report().localChecksPassed(),
                    "A private key readable by its group must be rejected");
            assertFalse(WechatPaymentPreflight.validMerchantPrivateKeyFile(privateFile.toString()));
            Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("rw-r--r--"));
            assertFalse(new WechatPaymentPreflight(env).report().localChecksPassed(),
                    "A private key readable by other users must be rejected");
            assertFalse(WechatPaymentPreflight.validMerchantPrivateKeyFile(privateFile.toString()));
        }
    }

    @Test void liveGatewayRejectsGroupReadableMerchantKeyBeforeCallingWeChat() throws Exception {
        var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);
        var keys=generator.generateKeyPair();
        Path privateFile=directory.resolve("runtime-private.pem");
        Files.writeString(privateFile,"-----BEGIN PRIVATE KEY-----\\n"
                +Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())
                +"\\n-----END PRIVATE KEY-----");
        if(!Files.getFileStore(privateFile).supportsFileAttributeView("posix")) return;
        Files.setPosixFilePermissions(privateFile,PosixFilePermissions.fromString("rw-r-----"));
        var client=new WechatPayClient(true,"wx0123456789abcdef","1900000001","A".repeat(40),
                privateFile.toString(),"b".repeat(32),
                "https://example.com/api/v1/payments/wechat/notify");
        IllegalStateException error=assertThrows(IllegalStateException.class,
                ()->client.query("12345678901234567890123456789012"));
        assertTrue(error.getMessage().contains("权限过宽"));
    }

}
