package com.yaob.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1 配套：管理员口令引导的判定逻辑。
 * 核心安全语义——只在占位符时注入，绝不覆盖已设置的口令。
 */
class AdminBootstrapTest {

    private static final String STRONG = "Str0ng-Passw0rd-2026";

    @Test
    @DisplayName("占位符 + 强口令 → 需要注入")
    void placeholderWithStrongPassword() {
        assertTrue(AdminBootstrap.needsBootstrap(AdminBootstrap.PLACEHOLDER, STRONG));
    }

    @Test
    @DisplayName("已存在真实哈希 → 绝不覆盖")
    void existingHashIsNeverOverwritten() {
        String realHash = "$2a$10$JbKD/z7GMPguEuKx8GsNROKyg5OdQ8NN.oMzlB6osvTT/oLNkmR6y";
        assertFalse(AdminBootstrap.needsBootstrap(realHash, STRONG));
    }

    @Test
    @DisplayName("未提供 ADMIN_PASSWORD → 不注入，避免生成空口令")
    void noPasswordMeansNoBootstrap() {
        assertFalse(AdminBootstrap.needsBootstrap(AdminBootstrap.PLACEHOLDER, null));
        assertFalse(AdminBootstrap.needsBootstrap(AdminBootstrap.PLACEHOLDER, ""));
    }

    @Test
    @DisplayName("弱口令（<12 位）→ 拒绝注入")
    void weakPasswordRejected() {
        assertFalse(AdminBootstrap.needsBootstrap(AdminBootstrap.PLACEHOLDER, "admin123"));
        assertFalse(AdminBootstrap.needsBootstrap(AdminBootstrap.PLACEHOLDER, "short"));
    }

    @Test
    @DisplayName("空哈希视为未初始化，可注入")
    void blankHashTreatedAsUninitialized() {
        assertTrue(AdminBootstrap.needsBootstrap(null, STRONG));
        assertTrue(AdminBootstrap.needsBootstrap("  ", STRONG));
    }
}
