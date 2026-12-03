package com.yaob.telegram.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yaob.config.CryptoUtil;
import com.yaob.telegram.client.TgPollingCursor;
import com.yaob.telegram.client.TgUpdate;
import com.yaob.telegram.client.TgWhitelist;
import com.yaob.telegram.client.TelegramApiClient;
import com.yaob.telegram.config.TgProperties;
import com.yaob.telegram.entity.TgSignalSource;
import com.yaob.telegram.entity.TgSnapshot;
import com.yaob.telegram.mapper.TgSignalSourceMapper;
import com.yaob.telegram.mapper.TgSnapshotMapper;
import com.yaob.telegram.parser.ParsedSnapshot;
import com.yaob.telegram.parser.SnapshotParserService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * D2 Telegram 单线程轮询编排。
 *
 * <p>仅在 tg.enabled=true 时启动。Token 从 DB 密文现场解密，不驻留为 Bean 状态；
 * 日志只输出 sourceId、状态与固定异常类名，绝不输出 token、请求 URL 或消息原文。
 */
@Component
public class TelegramPollingService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TelegramPollingService.class);
    private static final String STATUS_CONNECTED = "CONNECTED";
    private static final String STATUS_ERROR = "ERROR";
    private static final String MODE_MTPROTO = "mtproto";
    private static final long BASE_RETRY_MS = 1000L;
    private static final long MAX_RETRY_MS = 30000L;

    private final TgProperties properties;
    private final TelegramApiClient apiClient;
    private final SnapshotParserService parser;
    private final CryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper;
    private final TgSignalSourceMapper sourceMapper;
    private final TgSnapshotMapper snapshotMapper;
    private final ObjectProvider<SnapshotHandler> snapshotHandlerProvider;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<Long, TgPollingCursor> cursors = new ConcurrentHashMap<Long, TgPollingCursor>();
    private final Map<Long, Boolean> initialized = new ConcurrentHashMap<Long, Boolean>();
    private final Map<Long, Integer> failureCounts = new ConcurrentHashMap<Long, Integer>();
    private volatile ExecutorService executor;

    public TelegramPollingService(TgProperties properties,
                                  TelegramApiClient apiClient,
                                  SnapshotParserService parser,
                                  CryptoUtil cryptoUtil,
                                  ObjectMapper objectMapper,
                                  TgSignalSourceMapper sourceMapper,
                                  TgSnapshotMapper snapshotMapper,
                                  ObjectProvider<SnapshotHandler> snapshotHandlerProvider) {
        this.properties = properties;
        this.apiClient = apiClient;
        this.parser = parser;
        this.cryptoUtil = cryptoUtil;
        this.objectMapper = objectMapper;
        this.sourceMapper = sourceMapper;
        this.snapshotMapper = snapshotMapper;
        this.snapshotHandlerProvider = snapshotHandlerProvider;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isEnabled()) {
            // 把模式一并打进日志：否则 tg.enabled=false 时看不出当前配的是 bot 还是 mtproto，
            // 排查「为什么没收到消息」时容易误判。
            log.info("Telegram source disabled by tg.enabled=false (mode={})", properties.getMode());
            return;
        }
        if (MODE_MTPROTO.equalsIgnoreCase(properties.getMode())) {
            log.info("Telegram source mode=mtproto: Bot API polling skipped; "
                    + "messages are pushed by tg-ingest via /api/internal/tg/ingest");
            return;
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        running.set(true);
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tg-polling-loop");
            t.setDaemon(true);
            return t;
        });
        executor.execute(this::pollLoop);
        log.info("Telegram polling started");
    }

    /**
     * MTProto 采集器投递入口。
     *
     * <p>与 Bot 轮询共用同一套处理逻辑（关键词、白名单、解析、幂等落库、闸口、执行），
     * 区别只在于没有 getUpdates 游标：重复投递由 {@code tg_snapshot} 的
     * {@code uk_source_message(source_id, message_id)} 唯一键 + INSERT IGNORE 兜底，
     * 因此断线重连、采集器重试都不会重复下单。
     *
     * @param update 已归一成 Bot API 结构的更新（update_id 取 message_id）
     * @param source 命中的信号源配置
     */
    public void ingestExternal(TgUpdate update, TgSignalSource source) {
        if (update == null || source == null) {
            return;
        }
        processMessage(update, source);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        ExecutorService e = executor;
        if (e == null) {
            return;
        }
        e.shutdownNow();
        try {
            e.awaitTermination(2L, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void pollLoop() {
        int loopFailures = 0;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                List<TgSignalSource> sources = sourceMapper.findEnabledSources();
                if (sources == null || sources.isEmpty()) {
                    loopFailures = 0;
                    sleep(properties.getPollIdleMs());
                    continue;
                }
                for (TgSignalSource source : sources) {
                    if (!running.get() || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    pollSource(source);
                }
                loopFailures = 0;
            } catch (Exception e) {
                loopFailures++;
                long delay = TgPollingCursor.retryDelayMs(loopFailures, BASE_RETRY_MS, MAX_RETRY_MS);
                log.warn("Telegram polling cycle failed ({}), retry in {} ms",
                        e.getClass().getSimpleName(), delay);
                sleep(delay);
            }
            sleep(properties.getPollIdleMs());
        }
    }

    private void pollSource(TgSignalSource source) {
        Long sourceId = source.getId();
        if (sourceId == null) {
            return;
        }
        try {
            String token = cryptoUtil.decrypt(source.getBotTokenEnc());
            long persisted = source.getLastUpdateId() == null ? 0L : source.getLastUpdateId().longValue();
            TgPollingCursor cursor = cursors.computeIfAbsent(sourceId,
                    key -> new TgPollingCursor(persisted));

            if (!initialized.containsKey(sourceId)) {
                if (cursor.startupOffset() == 0L) {
                    long maxUpdateId = apiClient.fetchCurrentMaxUpdateId(token);
                    cursor.skipHistory(maxUpdateId);
                    updateSourceState(sourceId, null, cursor.getLastUpdateId());
                }
                initialized.put(sourceId, Boolean.TRUE);
            }

            List<TgUpdate> updates = apiClient.getUpdates(token, cursor.nextOffset());
            if (updates != null && !updates.isEmpty()) {
                for (TgUpdate update : updates) {
                    if (update == null || update.getUpdateId() <= cursor.getLastUpdateId()) {
                        continue;
                    }
                    processUpdate(update, source, cursor);
                    updateSourceState(sourceId, null, cursor.getLastUpdateId());
                }
            }
            updateSourceState(sourceId, STATUS_CONNECTED, cursor.getLastUpdateId());
            failureCounts.remove(sourceId);
        } catch (Exception e) {
            int failures = failureCounts.merge(sourceId, 1, Integer::sum);
            long delay = TgPollingCursor.retryDelayMs(failures, BASE_RETRY_MS, MAX_RETRY_MS);
            markSourceError(sourceId);
            log.warn("Telegram source {} polling failed ({}), retry in {} ms",
                    sourceId, e.getClass().getSimpleName(), delay);
            sleep(delay);
        }
    }

    private void processUpdate(TgUpdate update, TgSignalSource source, TgPollingCursor cursor) {
        processMessage(update, source);
        cursor.advance(update.getUpdateId());
    }

    /**
     * 单条消息的核心处理链：文本校验 → 关键词 → 白名单 → 解析 → 幂等落库 → 执行。
     *
     * <p>不含游标推进，供 Bot 轮询与 MTProto 投递两条入口共用。
     * 日志只输出 sourceId、消息 id 与固定异常类名，绝不输出消息原文与 Token。
     */
    private void processMessage(TgUpdate update, TgSignalSource source) {
        TgUpdate.TgMessage message = update.getMessage();
        if (message == null || !update.hasText()) {
            return;
        }

        String text = message.getText();
        String keyword = properties.getScanKeyword();
        if (keyword == null || keyword.trim().isEmpty() || !text.contains(keyword)) {
            return;
        }

        String sender = update.senderName();
        Long senderId = null;
        if (message.getFrom() != null) {
            senderId = message.getFrom().getId();
        }
        Collection<String> whitelist = parseWhitelist(source.getId(), source.getSenderWhitelist());
        if (!TgWhitelist.isAllowed(sender, senderId, whitelist)) {
            return;
        }

        ParsedSnapshot parsed = parseSnapshot(text);
        Long snapshotId = storeSnapshot(update, source, text, sender, parsed);

        if (parsed.isExecutable()) {
            SnapshotHandler handler = snapshotHandlerProvider.getIfAvailable();
            if (handler == null) {
                log.warn("Telegram parsed snapshot has no SnapshotHandler bean; execution skipped");
            } else if (snapshotId == null) {
                log.warn("Telegram snapshot id missing; execution skipped");
            } else {
                handler.handle(parsed, source, snapshotId);
            }
        }
    }

    private ParsedSnapshot parseSnapshot(String text) {
        int configuredMaxAge = properties.getMaxAgeSec();
        if (configuredMaxAge == SnapshotParserService.DEFAULT_MAX_AGE_SEC) {
            return parser.parse(text);
        }
        return parser.parse(text, LocalDateTime.now(), configuredMaxAge);
    }

    private Collection<String> parseWhitelist(Long sourceId, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            List<String> values = objectMapper.readValue(raw, new TypeReference<List<String>>() {
            });
            return values == null ? Collections.emptyList() : values;
        } catch (JsonProcessingException e) {
            log.warn("Telegram source {} whitelist format invalid", sourceId);
            throw new IllegalStateException("whitelist format invalid");
        }
    }

    private Long storeSnapshot(TgUpdate update, TgSignalSource source, String text,
                               String sender, ParsedSnapshot parsed) {
        TgSnapshot snapshot = new TgSnapshot();
        snapshot.setSourceId(source.getId());
        snapshot.setMessageId(update.getMessage().getMessageId());
        snapshot.setSender(sender);
        snapshot.setAccountName(parsed.getAccount());
        snapshot.setRawText(text);
        snapshot.setParsedJson(writeJson(parsed));
        snapshot.setPositionsJson(writeJson(parsed.getPositions()));
        snapshot.setExpectedCount(parsed.getExpectedCount());
        snapshot.setParseStatus(parsed.getStatus().name());
        snapshot.setMessageTime(parsed.getMessageTime());
        // received_at 由 DB 默认值生成；唯一键冲突由 INSERT IGNORE 静默丢弃。
        snapshotMapper.insertIgnore(snapshot);
        if (snapshot.getId() == null) {
            TgSnapshot existing = snapshotMapper.findBySourceAndMessage(
                    source.getId(), update.getMessage().getMessageId());
            return existing == null ? null : existing.getId();
        }
        return snapshot.getId();
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("json serialization failed");
        }
    }

    private void updateSourceState(Long sourceId, String status, Long lastUpdateId) {
        LambdaUpdateWrapper<TgSignalSource> wrapper = new LambdaUpdateWrapper<TgSignalSource>();
        wrapper.eq(TgSignalSource::getId, sourceId);
        if (status != null) {
            wrapper.set(TgSignalSource::getStatus, status);
        }
        if (lastUpdateId != null) {
            wrapper.set(TgSignalSource::getLastUpdateId, lastUpdateId);
        }
        sourceMapper.update(null, wrapper);
    }

    private void markSourceError(Long sourceId) {
        try {
            updateSourceState(sourceId, STATUS_ERROR, null);
        } catch (Exception e) {
            log.warn("Telegram source {} status update failed ({})",
                    sourceId, e.getClass().getSimpleName());
        }
    }

    private static void sleep(long millis) {
        if (millis <= 0L) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
