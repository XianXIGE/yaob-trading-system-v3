package com.yaob.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CryptoUtil 凭据加密单元测试：覆盖 AES-GCM 格式、随机 IV、明文识别与兼容分支。
 */
class CryptoUtilTest {

    private static final String KEY = "unit-test-encryption-key";

    private CryptoUtil util() {
        return new CryptoUtil(KEY);
    }

    @Test
    @DisplayName("AES-GCM 加解密往返，密文不再是明文")
    void encryptDecryptRoundTrip() {
        CryptoUtil util = util();
        String plain = "binance-api-key-示例";
        String encrypted = util.encrypt(plain);

        assertTrue(util.isEncrypted(encrypted));
        assertFalse(util.isPlaintext(encrypted));
        assertNotEquals(plain, encrypted);
        assertEquals(plain, util.decrypt(encrypted));
    }

    @Test
    @DisplayName("密文格式为 Base64(12字节IV):Base64(密文+128bit tag)")
    void cipherFormat() {
        String plain = "secret";
        String encrypted = util().encrypt(plain);
        String[] parts = encrypted.split(":", 2);

        assertEquals(2, parts.length);
        assertEquals(12, Base64.getDecoder().decode(parts[0]).length);
        // 第二段为密文 + 16 字节 GCM tag（IV 单独放在第一段）
        assertEquals(plain.getBytes(StandardCharsets.UTF_8).length + 16,
                Base64.getDecoder().decode(parts[1]).length);
    }

    @Test
    @DisplayName("每次加密使用新的随机 IV，相同明文得到不同密文")
    void randomIv() {
        CryptoUtil util = util();
        assertNotEquals(util.encrypt("same-secret"), util.encrypt("same-secret"));
    }

    @Test
    @DisplayName("isPlaintext 只标记非空且无冒号分隔符的历史明文")
    void isPlaintextDetection() {
        CryptoUtil util = util();
        assertTrue(util.isPlaintext("legacy-plaintext-key"));
        assertFalse(util.isPlaintext("iv:ciphertext"));
        assertFalse(util.isPlaintext(""));
        assertFalse(util.isPlaintext(null));
    }

    @Test
    @DisplayName("历史明文兼容分支仍可解密，但被标记为明文")
    void plaintextCompatibility() {
        CryptoUtil util = util();
        String legacy = "legacy-plaintext-secret";
        assertTrue(util.isPlaintext(legacy));
        assertEquals(legacy, util.decrypt(legacy));
    }

    @Test
    @DisplayName("密钥不一致时解密失败，绝不把密文当明文返回")
    void wrongKeyNeverFallsBackToPlaintext() {
        String encrypted = util().encrypt("top-secret");
        assertThrows(IllegalStateException.class,
                () -> new CryptoUtil("different-encryption-key").decrypt(encrypted));
    }

    @Test
    @DisplayName("空值加解密原样返回")
    void emptyValues() {
        CryptoUtil util = util();
        assertNull(util.encrypt(null));
        assertEquals("", util.encrypt(""));
        assertNull(util.decrypt(null));
        assertEquals("", util.decrypt(""));
    }
}
