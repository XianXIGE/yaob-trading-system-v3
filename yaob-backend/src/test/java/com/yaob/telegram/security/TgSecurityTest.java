package com.yaob.telegram.security;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.yaob.common.BusinessException;
import com.yaob.config.CryptoUtil;
import com.yaob.entity.User;
import com.yaob.service.UserService;
import com.yaob.telegram.client.TelegramApiClient;
import com.yaob.telegram.client.TgPollingCursor;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.dto.TgSourceRequest;
import com.yaob.telegram.dto.TgSourceVO;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.mapper.TgFollowConfigMapper;
import com.yaob.telegram.mapper.TgSignalSourceMapper;
import com.yaob.telegram.service.TgApiGuard;
import com.yaob.telegram.service.TgConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * D11 安全测试：配置加载、Token 掩码、掩码哨兵、LIVE 二次确认。
 */
class TgSecurityTest {

    @Test
    void configImportAddedAndTgDisabledByDefault() throws Exception {
        String main = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        assertTrue(main.contains("import: optional:classpath:application-tg.yml"),
                "主配置必须可选导入 application-tg.yml");

        String tg = Files.readString(Path.of("src/main/resources/application-tg.yml"), StandardCharsets.UTF_8);
        assertTrue(tg.contains("enabled: ${TG_ENABLED:false}"), "tg.enabled 默认必须关闭");
        assertFalse(tg.matches("(?s).*bot[_-]?token\\s*:\\s*\\d{6,}:[A-Za-z0-9_-]{20,}.*"),
                "配置文件禁止出现明文 Bot Token");
    }

    @Test
    void maskTokenNeverReturnsPlaintext() {
        String real = "7123456789:AAExampleTokenValue0123456789";
        String masked = TgPollingCursor.maskToken(real);
        assertEquals("****6789", masked);
        assertFalse(masked.contains(real));
        assertEquals("", TgPollingCursor.maskToken(null));
        assertEquals("", TgPollingCursor.maskToken(""));
        assertEquals("****", TgPollingCursor.maskToken("short"));
    }

    @Test
    void sourceVOMasksTokenWithoutPlaintext() {
        TgSignalSourceMapper sourceMapper = mock(TgSignalSourceMapper.class);
        TgFollowConfigMapper followMapper = mock(TgFollowConfigMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        TelegramApiClient api = mock(TelegramApiClient.class);
        UserService userService = mock(UserService.class);
        TgApiGuard guard = mock(TgApiGuard.class);
        when(crypto.decrypt(anyString())).thenReturn("7123456789:AAExampleTokenValue0123456789");

        TgConfigService svc = new TgConfigService(sourceMapper, followMapper, crypto,
                new ObjectMapper(), api, userService, new TgProperties(), guard);
        TgSignalSource source = new TgSignalSource();
        source.setId(1L);
        source.setBotTokenEnc("enc");
        source.setSenderWhitelist("[]");
        when(sourceMapper.selectList(null)).thenReturn(Arrays.asList(source));

        TgSourceVO vo = svc.listSources().get(0);
        assertEquals("****6789", vo.getTokenMasked());
        assertFalse(vo.toString().contains("AAExampleTokenValue"));
    }

    @Test
    void maskedSentinelKeepsStoredCiphertextOnUpdate() {
        TgSignalSourceMapper sourceMapper = mock(TgSignalSourceMapper.class);
        TgFollowConfigMapper followMapper = mock(TgFollowConfigMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        when(crypto.decrypt(anyString())).thenReturn("7123456789:AAExampleTokenValue0123456789");

        TgSignalSource existing = new TgSignalSource();
        existing.setId(7L);
        existing.setBotTokenEnc("KEEP_CIPHERTEXT");
        existing.setSenderWhitelist("[]");
        when(sourceMapper.selectOne(any(Wrapper.class))).thenReturn(existing);

        TgConfigService svc = new TgConfigService(sourceMapper, followMapper, crypto,
                new ObjectMapper(), mock(TelegramApiClient.class), mock(UserService.class),
                new TgProperties(), mock(TgApiGuard.class));

        TgSourceRequest req = new TgSourceRequest();
        req.setToken("****6789");
        req.setChatId("-100123");
        req.setAccountName("熬鹰");
        req.setEnabled(true);
        svc.saveSource(req);

        assertEquals("KEEP_CIPHERTEXT", existing.getBotTokenEnc(), "掩码哨兵不得覆盖已加密 Token");
        verify(crypto, never()).encrypt(anyString());
        verify(sourceMapper).updateById(existing);
    }

    @Test
    void maskedSentinelRejectedOnFirstConfig() {
        TgSignalSourceMapper sourceMapper = mock(TgSignalSourceMapper.class);
        when(sourceMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        TgConfigService svc = new TgConfigService(sourceMapper, mock(TgFollowConfigMapper.class),
                mock(CryptoUtil.class), new ObjectMapper(), mock(TelegramApiClient.class),
                mock(UserService.class), new TgProperties(), mock(TgApiGuard.class));

        TgSourceRequest req = new TgSourceRequest();
        req.setToken("****6789");
        req.setChatId("-100123");
        req.setAccountName("熬鹰");
        BusinessException ex = assertThrows(BusinessException.class, () -> svc.saveSource(req));
        assertEquals(400, ex.getCode());
        verify(sourceMapper, never()).insert(any(TgSignalSource.class));
    }

    @Test
    void liveRequiresExplicitSecondConfirmation() {
        TgApiGuard guard = new TgApiGuard(new TgProperties(), mock(UserService.class));
        assertEquals("DRY", guard.resolveExecutionMode("DRY", Boolean.TRUE));
        assertEquals("DRY", guard.resolveExecutionMode(null, null));
        assertEquals("LIVE", guard.resolveExecutionMode("LIVE", Boolean.TRUE));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> guard.resolveExecutionMode("LIVE", Boolean.FALSE));
        assertTrue(ex.getMessage().contains("二次确认"));
        assertThrows(BusinessException.class, () -> guard.resolveExecutionMode("live", null));
    }

    @Test
    void moduleSwitchBlocksAllApiWhenDisabled() {
        TgApiGuard guard = new TgApiGuard(new TgProperties(), mock(UserService.class));
        BusinessException ex = assertThrows(BusinessException.class, guard::requireEnabled);
        assertEquals(403, ex.getCode());
    }
}
