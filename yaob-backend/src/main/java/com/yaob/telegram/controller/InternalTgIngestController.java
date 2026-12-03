package com.yaob.telegram.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.telegram.client.TgUpdate;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.mapper.TgSignalSourceMapper;
import com.yaob.telegram.service.TelegramPollingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MTProto 采集器（tg-ingest）的内部投递入口。
 *
 * <p>用途：当信号群不是自己创建的、无法把 Bot 拉进群时，改用用户账号（Telethon）
 * 以普通成员身份被动读取消息，归一成 Bot API 的 update 结构后投递到这里，
 * 复用后端既有的解析 / 白名单 / 幂等落库 / 差异 / 闸口 / 执行链路。
 *
 * <p><b>安全边界（三重）</b>
 * <ol>
 *   <li>{@code tg.ingest-token} 未配置时整个接口返回 503，不存在无鉴权可用状态；</li>
 *   <li>仅接受携带正确 {@code X-Ingest-Token} 的请求，比较用常量时间算法避免时序侧信道；</li>
 *   <li>路径 {@code /api/internal/**} 在 nginx 侧显式拒绝外部访问，只允许容器网络内调用。
 *       WebConfig 中的 CSRF / Auth 拦截器对该前缀放行，鉴权完全由此处的令牌承担。</li>
 * </ol>
 *
 * <p><b>幂等</b>：重复投递不会重复执行——落库走 {@code INSERT IGNORE}，
 * {@code tg_snapshot} 上的 {@code uk_source_message(source_id, message_id)} 唯一键负责去重。
 *
 * <p>日志不输出消息原文、令牌与完整 chat id。
 */
@RestController
@RequestMapping("/api/internal/tg")
public class InternalTgIngestController {

    private static final Logger log = LoggerFactory.getLogger(InternalTgIngestController.class);
    private static final String TOKEN_HEADER = "X-Ingest-Token";

    private final TgProperties properties;
    private final TgSignalSourceMapper sourceMapper;
    private final TelegramPollingService pollingService;
    private final ObjectMapper objectMapper;

    public InternalTgIngestController(TgProperties properties,
                                      TgSignalSourceMapper sourceMapper,
                                      TelegramPollingService pollingService,
                                      ObjectMapper objectMapper) {
        this.properties = properties;
        this.sourceMapper = sourceMapper;
        this.pollingService = pollingService;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/ingest")
    public ResponseEntity<Map<String, Object>> ingest(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @RequestBody(required = false) String body) {

        String expected = properties.getIngestToken();
        if (expected == null || expected.trim().isEmpty()) {
            log.warn("ingest rejected: tg.ingest-token is not configured");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(reply(false, "ingest_disabled"));
        }
        if (!tokenMatches(token, expected)) {
            log.warn("ingest rejected: bad token");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(reply(false, "unauthorized"));
        }
        // tg.enabled 仍是总开关：关闭时 mtproto 模式也不接收，
        // 否则「关掉模块」在采集器模式下就形同虚设。
        if (!properties.isEnabled()) {
            log.warn("ingest rejected: tg.enabled=false");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(reply(false, "module_disabled"));
        }
        if (body == null || body.isBlank()) {
            return ResponseEntity.badRequest().body(reply(false, "empty_body"));
        }

        TgUpdate update;
        try {
            update = objectMapper.readValue(body, TgUpdate.class);
        } catch (Exception e) {
            log.warn("ingest rejected: payload unparseable ({})", e.getClass().getSimpleName());
            return ResponseEntity.badRequest().body(reply(false, "bad_payload"));
        }
        if (update.getMessage() == null) {
            return ResponseEntity.badRequest().body(reply(false, "missing_message"));
        }

        TgUpdate.TgMessage message = update.getMessage();
        String chatId = message.getChat() == null ? null : String.valueOf(message.getChat().getId());
        TgSignalSource source = resolveSource(chatId);
        if (source == null) {
            log.warn("ingest ignored: chat {} matches no enabled source", mask(chatId));
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(reply(false, "unknown_chat"));
        }

        try {
            pollingService.ingestExternal(update, source);
        } catch (Exception e) {
            // 交给采集器重试：它会把消息落盘并在下次投递，避免静默丢单
            log.warn("ingest failed for source {} message {} ({})",
                    source.getId(), message.getMessageId(), e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(reply(false, "process_failed"));
        }
        log.info("ingest ok: source={} message={}", source.getId(), message.getMessageId());
        return ResponseEntity.ok(reply(true, null));
    }

    /**
     * 按 chat_id 匹配启用的信号源。
     *
     * <p>只保留数字与负号再比较，容忍用户在后台手填时带入空格、全角空格或加号。
     */
    private TgSignalSource resolveSource(String chatId) {
        if (chatId == null || chatId.isBlank()) {
            return null;
        }
        List<TgSignalSource> sources = sourceMapper.findEnabledSources();
        if (sources == null || sources.isEmpty()) {
            return null;
        }
        String want = digitsOnly(chatId);
        for (TgSignalSource source : sources) {
            if (want.equals(digitsOnly(source.getChatId()))) {
                return source;
            }
        }
        return null;
    }

    private static String digitsOnly(String raw) {
        return raw == null ? "" : raw.replaceAll("[^0-9-]", "");
    }

    private static boolean tokenMatches(String provided, String expected) {
        if (provided == null || expected == null || expected.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    /** 只保留末 4 位，便于排查又不把群标识写进日志 */
    private static String mask(String value) {
        if (value == null || value.length() <= 4) {
            return "***";
        }
        return "***" + value.substring(value.length() - 4);
    }

    private static Map<String, Object> reply(boolean ok, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        if (error != null) {
            body.put("error", error);
        }
        return body;
    }
}
